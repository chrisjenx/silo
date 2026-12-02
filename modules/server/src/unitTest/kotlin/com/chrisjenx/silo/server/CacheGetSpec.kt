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
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.write
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Path
import java.security.MessageDigest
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
            then("the full body arrives with matching Content-Length, byte count and SHA-256") {
                TmpCacheRoot.create("silo-get-large-").use { root ->
                    val services = buildServices(root)
                    val key = CacheKey.requireValid(TestKeys.valid(seed = 2))
                    val payload = ByteArray(16 * 1024 * 1024).also { Random(2).nextBytes(it) }
                    services.cacheStore.put(key, payload.size.toLong(), Buffer().apply { write(payload) })

                    testApplication {
                        application { installSiloModule(services) }
                        client.prepareGet("/cache/${key.value}").execute { response ->
                            response.status shouldBe HttpStatusCode.OK
                            response.headers[HttpHeaders.ContentLength] shouldBe payload.size.toString()
                            val digest = MessageDigest.getInstance("SHA-256")
                            val channel = response.bodyAsChannel()
                            val chunk = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = channel.readAvailable(chunk)
                                if (n == -1) break
                                digest.update(chunk, 0, n)
                                total += n
                            }
                            total shouldBe payload.size.toLong()
                            digest.digest().toList() shouldBe
                                MessageDigest.getInstance("SHA-256").digest(payload).toList()
                        }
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

    given("an entry smaller than Int.MAX_VALUE but far larger than the I/O buffers") {
        `when`("a client has read only the first MiB") {
            then("the server has not drained the source, so the body is streamed rather than buffered") {
                // Guards the bug fixed in #164 independently of the Int overflow: a route that
                // reads the whole entry before responding drains the source before any byte leaves.
                val size = 256L * 1024 * 1024
                fetchFirstMiBThenDisconnect(PatternReadHandle(size)) { handle ->
                    handle.source.bytesRead shouldBeLessThan size / 2
                }
            }
        }
    }

    given("an entry larger than Int.MAX_VALUE bytes") {
        `when`("a client reads the first MiB and disconnects") {
            then("the body streams without being buffered and the read handle is closed") {
                val size = 3L * 1024 * 1024 * 1024
                val handle = PatternReadHandle(size)
                fetchFirstMiBThenDisconnect(handle)
                handle.source.bytesRead shouldBeLessThan size
            }
        }
    }
})

/**
 * Serves [handle] from a real Netty server (the test engine does not model a client hanging up),
 * reads the first MiB over a socket, runs [whileConnected] before disconnecting, then waits for
 * the route to close the handle.
 */
private suspend fun fetchFirstMiBThenDisconnect(
    handle: PatternReadHandle,
    whileConnected: (PatternReadHandle) -> Unit = {},
) {
    val auth =
        AuthSettings(
            anonymousRead = true,
            users = UserStore(emptyList()),
            verifier = PasswordVerifier(),
        )
    val server =
        embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            installSiloAuth(auth)
            routing {
                cacheRoutes(
                    store = SingleEntryStore(handle),
                    auth = auth,
                    maxEntryBytes = Long.MAX_VALUE,
                    spaceGuard = ReservedSpaceGuard(UnlimitedFreeSpace, 0, 0),
                )
            }
        }.start(wait = false)
    try {
        val port = server.engine.resolvedConnectors().first().port
        val conn =
            URI("http://127.0.0.1:$port/cache/${TestKeys.valid(seed = 3)}").toURL().openConnection()
                as HttpURLConnection
        try {
            conn.responseCode shouldBe HttpStatusCode.OK.value
            conn.getHeaderField(HttpHeaders.ContentLength) shouldBe handle.sizeBytes.toString()
            val head = conn.inputStream.readNBytes(1024 * 1024)
            head.indices.all { head[it] == patternByte(it.toLong()) } shouldBe true
            whileConnected(handle)
        } finally {
            conn.disconnect()
        }
        withTimeout(30.seconds) { handle.closed.await() }
    } finally {
        server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
    }
}

private fun patternByte(offset: Long): Byte = (offset % 251).toByte()

/** Lazily generates [size] pattern bytes so tests can serve multi-GiB bodies without disk or heap. */
private class PatternSource(
    private val size: Long,
) : RawSource {
    @Volatile var bytesRead = 0L

    override fun readAtMostTo(
        sink: Buffer,
        byteCount: Long,
    ): Long {
        if (bytesRead >= size) return -1
        val n = minOf(byteCount, size - bytesRead, 8192L)
        for (i in 0 until n) sink.writeByte(patternByte(bytesRead + i))
        bytesRead += n
        return n
    }

    override fun close() = Unit
}

private class PatternReadHandle(
    override val sizeBytes: Long,
) : CacheReadHandle {
    val source = PatternSource(sizeBytes)
    val closed = CompletableDeferred<Unit>()
    override val body: RawSource = source
    override val contentSha256: ByteArray? = null

    override fun close() {
        closed.complete(Unit)
    }
}

private class SingleEntryStore(
    private val handle: CacheReadHandle,
) : CacheStore {
    override suspend fun get(key: CacheKey): CacheReadHandle = handle

    override suspend fun put(
        key: CacheKey,
        size: Long,
        body: RawSource,
    ): PutOutcome = error("read-only")

    override suspend fun has(key: CacheKey) = true

    override suspend fun delete(key: CacheKey) = false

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
