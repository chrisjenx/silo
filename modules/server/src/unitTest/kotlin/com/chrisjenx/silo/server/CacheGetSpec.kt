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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.chrisjenx.silo.metadata.sqlite.SqliteMetadataIndex
import com.chrisjenx.silo.protocol.CacheKey
import com.chrisjenx.silo.protocol.ContentTypes
import com.chrisjenx.silo.server.auth.AuthSettings
import com.chrisjenx.silo.server.auth.PasswordVerifier
import com.chrisjenx.silo.server.auth.UserStore
import com.chrisjenx.silo.server.auth.installSiloAuth
import com.chrisjenx.silo.storage.CacheReadHandle
import com.chrisjenx.silo.storage.CacheStats
import com.chrisjenx.silo.storage.CacheStore
import com.chrisjenx.silo.storage.PutOutcome
import com.chrisjenx.silo.storage.fs.FileSystemCacheStore
import com.chrisjenx.silo.storage.fs.ReservedSpaceGuard
import com.chrisjenx.silo.storage.fs.UnlimitedFreeSpace
import com.chrisjenx.silo.testing.TestKeys
import com.chrisjenx.silo.testing.TmpCacheRoot
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.write
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

class CacheGetSpec : BehaviorSpec({

    given("a cache with one stored blob") {
        `when`("the blob is fetched by its key") {
            then("the response is 200 with the exact bytes and content-type") {
                TmpCacheRoot.create("silo-get-").use { root ->
                    val services = buildServices(root)
                    val key = CacheKey.requireValid(TestKeys.valid(seed = 1))
                    val payload = ByteArray(4096).also { Random(1).nextBytes(it) }
                    services.cacheStore.put(key, payload.size.toLong(), Buffer().apply { write(payload) })

                    testApplication {
                        application { installSiloModule(services) }
                        val response = client.get("/cache/${key.value}")
                        response.status shouldBe HttpStatusCode.OK
                        response.headers[HttpHeaders.ContentLength] shouldBe payload.size.toString()
                        response.headers[HttpHeaders.ContentType] shouldBe
                            ContentType.parse(ContentTypes.CACHE_BODY).toString()
                        response.bodyAsBytes().toList() shouldBe payload.toList()
                    }
                    services.metadataIndex.close()
                }
            }
        }

        `when`("a blob larger than the server's I/O buffers is fetched") {
            then("the full body arrives intact with a matching Content-Length") {
                TmpCacheRoot.create("silo-get-large-").use { root ->
                    val services = buildServices(root)
                    val key = CacheKey.requireValid(TestKeys.valid(seed = 2))
                    val payload = ByteArray(16 * 1024 * 1024).also { Random(2).nextBytes(it) }
                    services.cacheStore.put(key, payload.size.toLong(), Buffer().apply { write(payload) })

                    testApplication {
                        application { installSiloModule(services) }
                        val response = client.get("/cache/${key.value}")
                        response.status shouldBe HttpStatusCode.OK
                        response.headers[HttpHeaders.ContentLength] shouldBe payload.size.toString()
                        response.bodyAsBytes().contentEquals(payload) shouldBe true
                    }
                    services.metadataIndex.close()
                }
            }
        }

        `when`("an absent key is requested") {
            then("the response is 404") {
                TmpCacheRoot.create("silo-get-miss-").use { root ->
                    val services = buildServices(root)
                    testApplication {
                        application { installSiloModule(services) }
                        val response = client.get("/cache/${TestKeys.valid(seed = 999)}")
                        response.status shouldBe HttpStatusCode.NotFound
                    }
                    services.metadataIndex.close()
                }
            }
        }

        `when`("a malformed key is requested") {
            then("the response is 400") {
                TmpCacheRoot.create("silo-get-bad-").use { root ->
                    val services = buildServices(root)
                    testApplication {
                        application { installSiloModule(services) }
                        val response = client.get("/cache/not-hex")
                        response.status shouldBe HttpStatusCode.BadRequest
                    }
                    services.metadataIndex.close()
                }
            }
        }
    }

    // Real Netty + real socket: the test engine does not model a client hanging up.
    given("an entry smaller than Int.MAX_VALUE but far larger than the I/O buffers") {
        `when`("a client reads the first MiB and disconnects") {
            then("the source is not drained, so the body was streamed rather than buffered") {
                // A route that reads the whole entry before responding drains the source before
                // any byte leaves, independently of the Int overflow the 3 GiB case below hits.
                val handle = PatternReadHandle(256L * 1024 * 1024)
                fetchFirstMiBThenDisconnect(handle)
                handle.bytesRead shouldBeLessThan MAX_READ_AHEAD_BYTES
            }
        }
    }

    given("an entry larger than Int.MAX_VALUE bytes") {
        `when`("a client reads the first MiB and disconnects") {
            then("the body streams with a 64-bit Content-Length and the read handle is closed") {
                val handle = PatternReadHandle(3L * 1024 * 1024 * 1024)
                fetchFirstMiBThenDisconnect(handle)
                handle.bytesRead shouldBeLessThan MAX_READ_AHEAD_BYTES
            }
        }
    }

    given("an entry whose storage read fails after the 200 headers were sent") {
        `when`("a client downloads it") {
            then("the transfer is aborted short of Content-Length and the entry is purged") {
                val handle = PatternReadHandle(64L * 1024 * 1024, failAfterBytes = 2L * 1024 * 1024)
                val store = SingleEntryStore(handle)
                serveOverSocket(store) { conn ->
                    conn.responseCode shouldBe HttpStatusCode.OK.value
                    val received = runCatching { conn.inputStream.use { it.readAllBytes().size.toLong() } }
                    // Either the read throws (premature EOF) or it ends early: never a full body.
                    (received.getOrNull() ?: 0L) shouldBeLessThan handle.sizeBytes
                }
                withTimeout(30.seconds) { handle.closed.await() }
                handle.closeCount.get() shouldBe 1
                store.deleted shouldBe listOf(TestKeys.valid(seed = 3))
            }
        }
    }

    given("a client that hangs up before the route starts responding") {
        `when`("the route then responds on the dead connection") {
            then("the read handle is still closed exactly once") {
                val handle = PatternReadHandle(64L * 1024 * 1024)
                val gate = CompletableDeferred<Unit>()
                val store = SingleEntryStore(handle, beforeGet = gate)
                withSocketServer(store) { port ->
                    Socket("127.0.0.1", port).use { socket ->
                        socket.getOutputStream().write(
                            "GET /cache/${TestKeys.valid(seed = 3)} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray(),
                        )
                        withTimeout(10.seconds) { store.getCalled.await() }
                    }
                    // The connection is gone before respondBytesWriter runs; the handle must not leak.
                    gate.complete(Unit)
                    withTimeout(10.seconds) { handle.closed.await() }
                }
                handle.closeCount.get() shouldBe 1
            }
        }
    }
})

/** Reads the first MiB of [handle] over a socket, disconnects, and waits for the route to close it. */
private suspend fun fetchFirstMiBThenDisconnect(handle: PatternReadHandle) {
    serveOverSocket(SingleEntryStore(handle)) { conn ->
        conn.responseCode shouldBe HttpStatusCode.OK.value
        conn.getHeaderField(HttpHeaders.ContentLength) shouldBe handle.sizeBytes.toString()
        val head = conn.inputStream.readNBytes(1024 * 1024)
        head.contentEquals(ByteArray(head.size) { PATTERN[it % PATTERN_PERIOD] }) shouldBe true
    }
    withTimeout(30.seconds) { handle.closed.await() }
    handle.closeCount.get() shouldBe 1
}

/**
 * Opens a GET to [store]'s entry on a real Netty server and hands the connection to [client],
 * then disconnects.
 */
private suspend fun serveOverSocket(
    store: SingleEntryStore,
    client: (HttpURLConnection) -> Unit,
) = withSocketServer(store) { port ->
    val conn =
        URI("http://127.0.0.1:$port/cache/${TestKeys.valid(seed = 3)}").toURL().openConnection()
            as HttpURLConnection
    conn.connectTimeout = 10_000
    conn.readTimeout = 10_000
    try {
        client(conn)
    } finally {
        conn.disconnect()
    }
}

/**
 * Runs the cache routes for [store] on a real Netty server with the production error handler and
 * hands [block] its port. Asserts the handler logged nothing at WARN or above: client hang-ups
 * (before or mid-response) are routine, and mid-stream storage failures are handled in the route.
 */
private suspend fun withSocketServer(
    store: SingleEntryStore,
    block: suspend (port: Int) -> Unit,
) {
    val errorsLogger = LoggerFactory.getLogger(ERRORS_LOGGER) as Logger
    val errors = ListAppender<ILoggingEvent>().apply { start() }
    errorsLogger.addAppender(errors)
    val auth =
        AuthSettings(
            anonymousRead = true,
            users = UserStore(emptyList()),
            verifier = PasswordVerifier(),
        )
    val server =
        embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            installSiloAuth(auth)
            install(StatusPages) { siloExceptionHandling() }
            routing {
                cacheRoutes(
                    store = store,
                    auth = auth,
                    maxEntryBytes = Long.MAX_VALUE,
                    spaceGuard = ReservedSpaceGuard(UnlimitedFreeSpace, 0, 0),
                )
            }
        }.start(wait = false)
    try {
        block(server.engine.resolvedConnectors().first().port)
    } finally {
        server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
        errorsLogger.detachAppender(errors)
    }
    errors.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage } shouldBe emptyList()
}

/** Observed read-ahead before a hang-up is 3-4 MiB (Netty + ~1 MiB channel buffer); 32 MiB is headroom, not slack for buffering. */
private const val MAX_READ_AHEAD_BYTES = 32L * 1024 * 1024

private const val PATTERN_PERIOD = 251
private val PATTERN = ByteArray(PATTERN_PERIOD * 64) { (it % PATTERN_PERIOD).toByte() }

/**
 * A [CacheReadHandle] whose body lazily generates [sizeBytes] repeating pattern bytes, so tests can
 * serve multi-GiB entries without disk or heap. Records how far the server read and when it closed;
 * [failAfterBytes] simulates a disk error partway through.
 */
private class PatternReadHandle(
    override val sizeBytes: Long,
    private val failAfterBytes: Long = Long.MAX_VALUE,
) : CacheReadHandle {
    @Volatile var bytesRead = 0L
    val closed = CompletableDeferred<Unit>()
    override val contentSha256: ByteArray? = null
    override val body: RawSource =
        object : RawSource {
            override fun readAtMostTo(
                sink: Buffer,
                byteCount: Long,
            ): Long {
                if (bytesRead >= sizeBytes) return -1
                if (bytesRead >= failAfterBytes) throw IOException("simulated disk read error")
                val offset = (bytesRead % PATTERN_PERIOD).toInt()
                val n = minOf(byteCount, sizeBytes - bytesRead, (PATTERN.size - offset).toLong()).toInt()
                sink.write(PATTERN, offset, offset + n)
                bytesRead += n
                return n.toLong()
            }

            override fun close() = Unit
        }

    val closeCount = AtomicInteger()

    override fun close() {
        closeCount.incrementAndGet()
        closed.complete(Unit)
    }
}

private class SingleEntryStore(
    private val handle: CacheReadHandle,
    private val beforeGet: CompletableDeferred<Unit>? = null,
) : CacheStore {
    val deleted = CopyOnWriteArrayList<String>()
    val getCalled = CompletableDeferred<Unit>()

    override suspend fun get(key: CacheKey): CacheReadHandle {
        getCalled.complete(Unit)
        beforeGet?.await()
        return handle
    }

    override suspend fun put(
        key: CacheKey,
        size: Long,
        body: RawSource,
    ): PutOutcome = error("read-only")

    override suspend fun has(key: CacheKey) = true

    override suspend fun delete(key: CacheKey): Boolean {
        deleted += key.value
        return true
    }

    override suspend fun stats(): CacheStats = CacheStats.EMPTY
}

private fun buildServices(root: Path): SiloServices {
    val config =
        SiloConfig(
            port = 0,
            host = "127.0.0.1",
            storageRoot = root,
            maxEntryBytes = 64L * 1024 * 1024,
            allowUnsupportedFs = false,
        )
    val metadataIndex = SqliteMetadataIndex.open(root.resolve("silo.db"))
    val cacheStore = FileSystemCacheStore(root = root, fsyncDirOnRename = false)
    return SiloServices(
        config = config,
        cacheStore = cacheStore,
        metadataIndex = metadataIndex,
        readinessProbe = ReadinessProbe(root, metadataIndex),
        storageRootLock = null,
        reconciliationEngine = com.chrisjenx.silo.storage.fs.ReconciliationEngine(root = root, index = metadataIndex),
        meterRegistry = com.chrisjenx.silo.metrics.PrometheusFactory.create("test", "test"),
        auth =
            com.chrisjenx.silo.server.auth.AuthSettings(
                anonymousRead = true,
                users = com.chrisjenx.silo.server.auth.UserStore(emptyList()),
                verifier = com.chrisjenx.silo.server.auth.PasswordVerifier(),
            ),
    )
}
