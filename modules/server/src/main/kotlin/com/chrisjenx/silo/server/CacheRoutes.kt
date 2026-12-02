/*
 * Copyright 2026 Silo contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.chrisjenx.silo.server

import com.chrisjenx.silo.protocol.CacheKey
import com.chrisjenx.silo.protocol.ContentTypes
import com.chrisjenx.silo.server.auth.AuthSettings
import com.chrisjenx.silo.server.auth.Role
import com.chrisjenx.silo.server.auth.SiloPrincipal
import com.chrisjenx.silo.server.auth.authenticateSilo
import com.chrisjenx.silo.storage.CacheReadHandle
import com.chrisjenx.silo.storage.CacheStore
import com.chrisjenx.silo.storage.PutOutcome
import com.chrisjenx.silo.storage.fs.ReservedSpaceGuard
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.principal
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.writeBuffer
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.io.readTo
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

private const val GET_CHUNK_BYTES = 64L * 1024

/** Entries up to this size are sent from one array; larger ones stream. Matches Ktor's CHANNEL_MAX_SIZE. */
private const val SMALL_BODY_BYTES = 1024L * 1024
private val log = LoggerFactory.getLogger("com.chrisjenx.silo.server.CacheRoutes")

/**
 * Mounts the Gradle build-cache protocol routes under `/cache/{key}`.
 *
 * Auth posture:
 * - PUT always requires a WRITE-role principal.
 * - GET/HEAD require a READ-role principal unless [AuthSettings.anonymousRead]
 *   is true, in which case anonymous requests are served.
 */
fun Route.cacheRoutes(
    store: CacheStore,
    auth: AuthSettings,
    maxEntryBytes: Long,
    spaceGuard: ReservedSpaceGuard,
) {
    authenticateSilo(auth, optional = true) {
        route("/cache/{key}") {
            get { call.handleGet(store, auth) }
            head { call.handleHead(store, auth) }
            put { call.handlePut(store, maxEntryBytes, spaceGuard) }
        }
    }
}

private suspend fun ApplicationCall.handleGet(
    store: CacheStore,
    auth: AuthSettings,
) {
    if (!authorize(Role.READ, allowAnonymous = auth.anonymousRead)) return
    val key = parsedKey() ?: return respond(HttpStatusCode.BadRequest)
    val handle = store.get(key) ?: return respond(HttpStatusCode.NotFound)
    if (handle.sizeBytes <= SMALL_BODY_BYTES) return respondSmall(handle)
    // Not respondSource: with a contentLength it copies the whole source into the
    // channel's write buffer before flushing. Bounded writeBuffer calls suspend once the
    // channel holds ~1 MiB (CHANNEL_MAX_SIZE), so heap per GET stays bounded.
    // The producer owns the handle because some engines (the test host) run it after the
    // handler's coroutine has completed, so call-completion hooks would close it too early.
    // The finally covers respond failing before the producer ran; closeOnce stops the
    // producer and the finally from both closing when the producer itself failed.
    val closed = AtomicBoolean(false)
    val closeOnce = { if (closed.compareAndSet(false, true)) handle.close() }
    var responded = false
    try {
        respondBytesWriter(
            contentType = ContentType.parse(ContentTypes.CACHE_BODY),
            status = HttpStatusCode.OK,
            contentLength = handle.sizeBytes,
        ) {
            try {
                streamEntry(store, key, handle)
            } finally {
                closeOnce()
            }
        }
        responded = true
    } finally {
        if (!responded) closeOnce()
    }
}

/**
 * Small-entry fast path (most Gradle cache entries). Streaming costs a writer channel and a
 * dispatcher hop per GET, which showed up as +24% p95 on the 1 MiB bench; one exact-size array
 * sent as a single response is cheaper and uses no more heap than the ~1 MiB the streaming
 * channel buffers anyway. Read errors surface before headers, so they stay a plain 500.
 */
private suspend fun ApplicationCall.respondSmall(handle: CacheReadHandle) {
    val bytes = handle.use { ByteArray(it.sizeBytes.toInt()).also { array -> it.body.buffered().readTo(array) } }
    respond(ByteArrayContent(bytes, ContentType.parse(ContentTypes.CACHE_BODY), HttpStatusCode.OK))
}

/**
 * Copies [handle]'s body into this response channel in bounded chunks. Headers (200 +
 * Content-Length) are already committed, so failures can't become a status code:
 * - client hang-up (cancelled build, killed agent) is routine: DEBUG, nothing else;
 * - a storage read failure (truncated blob, EIO) aborts the connection so the client sees a
 *   broken transfer, and purges the entry so the next GET is a clean miss (like ENOENT drift).
 */
private suspend fun ByteWriteChannel.streamEntry(
    store: CacheStore,
    key: CacheKey,
    handle: CacheReadHandle,
) {
    try {
        // A short source throws EOFException rather than sending a truncated body.
        var remaining = handle.sizeBytes
        while (remaining > 0) {
            val n = minOf(remaining, GET_CHUNK_BYTES)
            writeBuffer(handle.body, n)
            remaining -= n
        }
    } catch (_: ClosedByteChannelException) {
        log.debug("GET aborted by client: key={} outcome=client_abort", key.short)
    } catch (e: IOException) {
        log.warn("GET storage read failed mid-stream, purging: key={} outcome=read_error", key.short, e)
        store.delete(key)
        cancel(e)
    }
}

private suspend fun ApplicationCall.handleHead(
    store: CacheStore,
    auth: AuthSettings,
) {
    if (!authorize(Role.READ, allowAnonymous = auth.anonymousRead)) return
    val key = parsedKey() ?: return respond(HttpStatusCode.BadRequest)
    val handle = store.get(key) ?: return respond(HttpStatusCode.NotFound)
    try {
        response.headers.append(HttpHeaders.ContentLength, handle.sizeBytes.toString())
        response.headers.append(HttpHeaders.ContentType, ContentTypes.CACHE_BODY)
        respond(HttpStatusCode.OK)
    } finally {
        handle.close()
    }
}

private suspend fun ApplicationCall.handlePut(
    store: CacheStore,
    maxEntryBytes: Long,
    spaceGuard: ReservedSpaceGuard,
) {
    if (!authorize(Role.WRITE, allowAnonymous = false)) return
    val key = parsedKey() ?: return respond(HttpStatusCode.BadRequest)
    val declaredSize = validatedSize(maxEntryBytes, spaceGuard) ?: return
    val source = receiveChannel().toInputStream().asSource().buffered()
    when (store.put(key, declaredSize, source)) {
        is PutOutcome.Stored, is PutOutcome.AlreadyPresent ->
            respond(HttpStatusCode.OK)
        is PutOutcome.RejectedTooLarge ->
            respond(HttpStatusCode.PayloadTooLarge)
        is PutOutcome.NoSpace ->
            respond(HttpStatusCode.ServiceUnavailable)
    }
}

/**
 * Validates the declared Content-Length against the per-entry cap and the
 * free-space reserve. Returns the validated size, or null after writing an
 * appropriate error response so the caller can return immediately.
 */
private suspend fun ApplicationCall.validatedSize(
    maxEntryBytes: Long,
    spaceGuard: ReservedSpaceGuard,
): Long? {
    val declaredSize = request.contentLength()
    if (declaredSize == null || declaredSize < 0) {
        respond(HttpStatusCode.LengthRequired)
        return null
    }
    // Reject oversize before reading the body — short-circuits Ktor's
    // Expect: 100-continue handshake so the client does not upload.
    if (declaredSize > maxEntryBytes) {
        respond(HttpStatusCode.PayloadTooLarge)
        return null
    }
    // Reject before reading the body when accepting it would breach the
    // free-space/inode reserve — short-circuits Expect: 100-continue.
    if (!spaceGuard.hasRoomFor(declaredSize)) {
        respond(HttpStatusCode.ServiceUnavailable)
        return null
    }
    return declaredSize
}

private suspend fun ApplicationCall.authorize(
    role: Role,
    allowAnonymous: Boolean,
): Boolean {
    val principal = principal<SiloPrincipal>()
    return when {
        principal != null && role in principal.roles -> true
        principal == null && allowAnonymous -> true
        principal == null -> {
            response.headers.append(HttpHeaders.WWWAuthenticate, "Basic realm=\"silo\", charset=\"UTF-8\"")
            respond(HttpStatusCode.Unauthorized)
            false
        }
        else -> {
            respond(HttpStatusCode.Forbidden)
            false
        }
    }
}

private fun ApplicationCall.parsedKey(): CacheKey? = CacheKey.parse(parameters["key"].orEmpty())
