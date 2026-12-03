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

import at.favre.lib.crypto.bcrypt.BCrypt
import com.chrisjenx.silo.protocol.CacheKey
import com.chrisjenx.silo.server.auth.AuthSettings
import com.chrisjenx.silo.server.auth.PasswordVerifier
import com.chrisjenx.silo.server.auth.Role
import com.chrisjenx.silo.server.auth.User
import com.chrisjenx.silo.server.auth.UserStore
import com.chrisjenx.silo.server.auth.installSiloAuth
import com.chrisjenx.silo.storage.CacheReadHandle
import com.chrisjenx.silo.storage.CacheStats
import com.chrisjenx.silo.storage.CacheStore
import com.chrisjenx.silo.storage.PutOutcome
import com.chrisjenx.silo.storage.fs.ReservedSpaceGuard
import com.chrisjenx.silo.storage.fs.UnlimitedFreeSpace
import com.chrisjenx.silo.testing.TestKeys
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.ktor.http.HttpHeaders
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.util.encodeBase64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import java.net.HttpURLConnection
import java.net.URI
import java.util.Timer
import kotlin.concurrent.timerTask
import kotlin.time.Duration.Companion.seconds

private const val USER = "writer"
private const val PASSWORD = "letmein"
private const val BODY_BYTES = 256L * 1024 * 1024
private const val SENT_BEFORE_CHECK = 1024 * 1024
private const val WATCHDOG_MILLIS = 20_000L

/**
 * PUT bodies must reach the store as they arrive (CLAUDE.md: never receive<ByteArray>). A route
 * that buffers the request first would hand the store nothing until all 256 MiB had been sent.
 */
class CachePutStreamingSpec : BehaviorSpec({

    given("a PUT body far larger than the I/O buffers") {
        `when`("the client has sent only the first MiB") {
            then("the store is already reading the body") {
                val store = FirstBytesStore()
                val hash = BCrypt.withDefaults().hashToString(4, PASSWORD.toCharArray())
                val auth =
                    AuthSettings(
                        anonymousRead = false,
                        users = UserStore(listOf(User(USER, hash, setOf(Role.WRITE, Role.READ)))),
                        verifier = PasswordVerifier(),
                    )
                val server =
                    embeddedServer(Netty, port = 0, host = "127.0.0.1") {
                        installSiloAuth(auth)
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
                    val port = server.engine.resolvedConnectors().first().port
                    val conn =
                        URI("http://127.0.0.1:$port/cache/${TestKeys.valid(seed = 4)}").toURL().openConnection()
                            as HttpURLConnection
                    conn.requestMethod = "PUT"
                    conn.doOutput = true
                    conn.connectTimeout = 10_000
                    conn.readTimeout = 10_000
                    conn.setFixedLengthStreamingMode(BODY_BYTES)
                    val token = "$USER:$PASSWORD".toByteArray(Charsets.UTF_8).encodeBase64()
                    conn.setRequestProperty(HttpHeaders.Authorization, "Basic $token")
                    // A blocking socket write ignores coroutine timeouts; if the server stops reading,
                    // only closing the socket from another thread unblocks it. Fail, don't hang CI.
                    val watchdog = Timer(true).apply { schedule(timerTask { conn.disconnect() }, WATCHDOG_MILLIS) }
                    try {
                        conn.outputStream.apply {
                            write(ByteArray(SENT_BEFORE_CHECK))
                            flush()
                        }
                        withTimeout(10.seconds) { store.firstBytes.await() }
                    } finally {
                        watchdog.cancel()
                        conn.disconnect()
                    }
                    store.bytesRead shouldBeLessThan BODY_BYTES
                } finally {
                    server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
                }
            }
        }
    }
})

/** Signals as soon as the route hands it any body bytes, then drains until the client goes away. */
private class FirstBytesStore : CacheStore {
    val firstBytes = CompletableDeferred<Unit>()

    @Volatile var bytesRead = 0L

    @Suppress("TooGenericExceptionCaught") // the client disconnects mid-body by design
    override suspend fun put(
        key: CacheKey,
        size: Long,
        body: RawSource,
    ): PutOutcome {
        val sink = Buffer()
        try {
            while (true) {
                val n = body.readAtMostTo(sink, 64L * 1024)
                if (n == -1L) break
                bytesRead += n
                sink.clear()
                firstBytes.complete(Unit)
            }
        } catch (_: Exception) {
            // Client hung up; the bytes read so far are what the assertion is about.
        }
        return PutOutcome.Stored(bytesRead)
    }

    override suspend fun get(key: CacheKey): CacheReadHandle? = null

    override suspend fun has(key: CacheKey) = false

    override suspend fun delete(key: CacheKey) = false

    override suspend fun stats(): CacheStats = CacheStats.EMPTY
}
