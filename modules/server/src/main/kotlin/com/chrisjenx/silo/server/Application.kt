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

import com.chrisjenx.silo.metadata.sqlite.SqliteMaintenanceScheduler
import com.chrisjenx.silo.metadata.sqlite.SqliteMetadataIndex
import com.chrisjenx.silo.metrics.PrometheusFactory
import com.chrisjenx.silo.metrics.bindSilo
import com.chrisjenx.silo.server.audit.JsonlAuditLog
import com.chrisjenx.silo.server.audit.NoopAuditLog
import com.chrisjenx.silo.server.auth.AuthSettings
import com.chrisjenx.silo.server.auth.NimbusTokenVerifier
import com.chrisjenx.silo.server.auth.PasswordVerifier
import com.chrisjenx.silo.server.auth.UserStore
import com.chrisjenx.silo.server.auth.installSiloAuth
import com.chrisjenx.silo.storage.CacheStore
import com.chrisjenx.silo.storage.EvictionCaps
import com.chrisjenx.silo.storage.EvictionEngine
import com.chrisjenx.silo.storage.EvictionScheduler
import com.chrisjenx.silo.storage.MetadataIndex
import com.chrisjenx.silo.storage.fs.FileStoreFreeSpace
import com.chrisjenx.silo.storage.fs.FileSystemCacheStore
import com.chrisjenx.silo.storage.fs.FilesystemSupport
import com.chrisjenx.silo.storage.fs.ReconciliationEngine
import com.chrisjenx.silo.storage.fs.StartupRecovery
import com.chrisjenx.silo.storage.fs.StorageRootLock
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.http.content.staticResources
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.ClosedByteChannelException
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.nio.file.Files
import java.nio.file.Path

private const val MILLIS_PER_DAY: Long = 86_400_000L

/**
 * Default Ktor entry point. Pulled in by application.conf via
 * `ktor.application.modules = [ com.chrisjenx.silo.server.ApplicationKt.module ]`.
 */
@Suppress("unused")
fun Application.module() {
    val log = LoggerFactory.getLogger("com.chrisjenx.silo.server.Boot")
    log.info(SiloVersion.banner())

    val config = SiloConfig.load(com.typesafe.config.ConfigFactory.load())
    log.info(
        "starting silo: port={} storageRoot={} maxEntryBytes={}",
        config.port,
        config.storageRoot,
        config.maxEntryBytes,
    )

    FilesystemSupport.requireSupportedFilesystem(
        rootDir = config.storageRoot,
        allowUnsupportedFs = config.allowUnsupportedFs,
    )
    Files.createDirectories(config.storageRoot)
    val lock = StorageRootLock.acquire(config.storageRoot)
    log.info("acquired storage root lock pid={}", lock.pid)

    val metadataIndex = SqliteMetadataIndex.open(config.storageRoot.resolve("silo.db"))
    val cacheStore =
        FileSystemCacheStore(
            root = config.storageRoot,
            maxEntryBytes = config.maxEntryBytes,
            metadataIndex = metadataIndex,
            // Defense in depth: the route-level ReservedSpaceGuard rejects pre-body
            // off a ~1s-cached reading; the store re-checks live usable space at
            // write time so a burst that drains the reserve between the two is
            // still caught.
            reservedFreeBytes = config.reservedFreeBytes,
            verifySha256OnRead = config.verifySha256OnRead,
        )
    startSqliteMaintenance(this, metadataIndex, config)
    val evictionEngine = buildEvictionEngine(cacheStore, metadataIndex, config)
    startEvictionSweeper(this, evictionEngine, config)
    val freeSpace = FileStoreFreeSpace(config.storageRoot)
    val readinessProbe = ReadinessProbe(config.storageRoot, metadataIndex)
    val startupRecovery = runStartupRecovery(config.storageRoot, log)
    val reconciliationEngine = ReconciliationEngine(root = config.storageRoot, index = metadataIndex)
    val meterRegistry = PrometheusFactory.create(env = "production", instance = "silo")
    val auth = buildAuthSettings(config, log)
    val auditLog = buildAuditLog(config)
    installSiloModule(
        SiloServices(
            config = config,
            cacheStore = cacheStore,
            metadataIndex = metadataIndex,
            readinessProbe = readinessProbe,
            storageRootLock = lock,
            auth = auth,
            reconciliationEngine = reconciliationEngine,
            meterRegistry = meterRegistry,
            auditLog = auditLog,
            startupRecovery = startupRecovery,
            freeSpace = freeSpace,
            evictionEngine = evictionEngine,
        ),
    )
}

private fun startSqliteMaintenance(
    scope: kotlinx.coroutines.CoroutineScope,
    index: SqliteMetadataIndex,
    config: SiloConfig,
) {
    SqliteMaintenanceScheduler(
        index = index,
        checkpointInterval = java.time.Duration.ofSeconds(config.sqliteCheckpointIntervalSeconds),
        vacuumInterval = java.time.Duration.ofSeconds(config.sqliteVacuumIntervalSeconds),
    ).launchIn(scope)
}

private fun buildEvictionEngine(
    cacheStore: CacheStore,
    metadataIndex: MetadataIndex,
    config: SiloConfig,
): EvictionEngine =
    EvictionEngine(
        store = cacheStore,
        index = metadataIndex,
        caps =
            EvictionCaps(
                maxBytes = config.maxBytes,
                maxEntries = config.maxEntries,
                maxDeletesPerCycle = config.maxDeletesPerCycle,
                maxAgeMs = config.maxAgeDays.toLong() * MILLIS_PER_DAY,
            ),
    )

private fun startEvictionSweeper(
    scope: kotlinx.coroutines.CoroutineScope,
    engine: EvictionEngine,
    config: SiloConfig,
) {
    EvictionScheduler(
        sweep = engine::sweep,
        interval = java.time.Duration.ofSeconds(config.evictionSweepIntervalSeconds),
    ).launchIn(scope)
}

private fun runStartupRecovery(
    root: java.nio.file.Path,
    log: org.slf4j.Logger,
): StartupRecovery {
    val recovery = StartupRecovery(root = root)
    val cleaned = recovery.cleanOrphanTmp()
    log.info("startup recovery scan complete: orphanTmpCleaned={}", cleaned)
    return recovery
}

private fun buildAuthSettings(
    config: SiloConfig,
    log: org.slf4j.Logger,
): AuthSettings {
    val users = config.usersConfPath?.let { UserStore.loadFromFile(it) } ?: UserStore(emptyList())
    val tokenVerifier =
        config.oidc?.let {
            log.info("OIDC bearer auth enabled: issuer={} jwks={}", it.issuer, it.jwksUrl)
            NimbusTokenVerifier.fromJwksUrl(it)
        }
    return AuthSettings(
        anonymousRead = config.anonymousRead,
        users = users,
        verifier = PasswordVerifier(),
        tokenVerifier = tokenVerifier,
    )
}

private fun buildAuditLog(config: SiloConfig): com.chrisjenx.silo.server.audit.AuditLog =
    config.auditDir?.let {
        LoggerFactory.getLogger("com.chrisjenx.silo.server.Boot").info("admin audit log enabled: dir={}", it)
        JsonlAuditLog(it)
    } ?: NoopAuditLog

/**
 * Wires Silo routes onto [Application] using [services]. Extracted so
 * tests can hand-build a [SiloServices] (with a tmp root + isolated DB)
 * without going through the production boot path.
 */
private fun Application.installSiloPlugins(services: SiloServices) {
    installSiloAuth(services.auth)
    install(CallId) {
        header(HttpHeaders.XRequestId)
        generate { java.util.UUID.randomUUID().toString() }
        verify { it.isNotBlank() }
        replyToHeader(HttpHeaders.XRequestId)
    }
    install(MicrometerMetrics) {
        registry = services.meterRegistry
    }
    // Bind the silo_* meters (drift, cross-fs renames, JVM) here rather than
    // in module() so the test harness gets them too.
    services.meterRegistry.bindSilo(
        cacheStore = services.cacheStore,
        evictionEngine = services.evictionEngine,
        reconciliationEngine = services.reconciliationEngine,
        startupRecovery = services.startupRecovery,
    )
    install(DefaultHeaders) {
        header("Server", "silo/${SiloVersion.version}")
    }
    install(CallLogging) {
        level = Level.INFO
        // Propagate the request id into MDC so every log line emitted within a
        // request — including across coroutine suspension points — carries it.
        // The logstash encoder serialises MDC into the JSON log automatically.
        callIdMdc("requestId")
        // Only emit prefix + duration + status — never the body.
        format { call -> "[${call.response.status()}] ${call.request.local.method.value} ${call.request.path()}" }
    }
    install(StatusPages) {
        siloExceptionHandling()
        status(HttpStatusCode.NotFound) { call, _ -> respondAdminNotFound(call) }
    }
}

const val ERRORS_LOGGER = "com.chrisjenx.silo.server.errors"
private val CACHE_KEY_IN_PATH = Regex("(/cache/[a-f0-9]{12})[a-f0-9]+")

/**
 * Catch-all for handler failures. A client hanging up mid-response (cancelled build, closed
 * dashboard tab) is routine, so it logs at DEBUG; anything else is ERROR + 500. Paths are logged
 * with cache keys cut to 12 chars (CLAUDE.md logging rule).
 */
fun StatusPagesConfig.siloExceptionHandling() {
    exception<Throwable> { call, cause ->
        val log = LoggerFactory.getLogger(ERRORS_LOGGER)
        val path = call.request.path().replace(CACHE_KEY_IN_PATH, "$1")
        // Mid-body hang-up surfaces as ClosedByteChannelException; a hang-up before the response
        // cancels the call (CancellationException). Both are routine, not server errors.
        if (cause is ClosedByteChannelException || cause is CancellationException) {
            log.debug("client closed connection on {} ({})", path, cause::class.simpleName)
            return@exception
        }
        log.error("unhandled error on $path", cause)
        if (!call.response.isCommitted) call.respond(HttpStatusCode.InternalServerError)
    }
}

fun Application.installSiloModule(services: SiloServices) {
    installSiloPlugins(services)

    routing {
        get("/health") {
            call.respondText(
                """{"status":"ok","version":"${SiloVersion.version}","commit":"${SiloVersion.commit}"}""",
                contentType = io.ktor.http.ContentType.Application.Json,
                status = HttpStatusCode.OK,
            )
        }
        get("/ready") {
            if (services.readinessProbe.isReady()) {
                call.respondText("ready", status = HttpStatusCode.OK)
            } else {
                call.respondText("not-ready", status = HttpStatusCode.ServiceUnavailable)
            }
        }
        get("/metrics") {
            call.respondText(
                services.meterRegistry.scrape(),
                contentType =
                    io.ktor.http.ContentType.parse(
                        com.chrisjenx.silo.protocol.ContentTypes.PROMETHEUS_TEXT,
                    ),
                status = HttpStatusCode.OK,
            )
        }
        staticResources(remotePath = "/admin", basePackage = "static/admin", index = "index.html")
        val spaceGuard =
            com.chrisjenx.silo.storage.fs.ReservedSpaceGuard(
                free = services.freeSpace,
                reservedFreeBytes = services.config.reservedFreeBytes,
                reservedFreeInodes = services.config.reservedFreeInodes,
            )
        cacheRoutes(services.cacheStore, services.auth, services.config.maxEntryBytes, spaceGuard)
        adminRoutes(
            reconciliationEngine = services.reconciliationEngine,
            cacheStore = services.cacheStore,
            metadataIndex = services.metadataIndex,
            auth = services.auth,
            storageRoot = services.config.storageRoot,
            config = services.config,
            auditLog = services.auditLog,
        )
    }
}

/** Convenience used by [Path]-typed helpers in this module. */
internal fun pathOf(value: String): Path = java.nio.file.Paths.get(value)

private suspend fun respondAdminNotFound(call: io.ktor.server.application.ApplicationCall) {
    if (!call.request.path().startsWith("/admin")) {
        call.respond(HttpStatusCode.NotFound)
        return
    }
    val body =
        {}.javaClass.classLoader
            .getResourceAsStream("static/admin/404.html")
            ?.bufferedReader()?.use { it.readText() }
    if (body != null) {
        call.respondText(
            body,
            contentType = io.ktor.http.ContentType.Text.Html,
            status = HttpStatusCode.NotFound,
        )
    } else {
        call.respond(HttpStatusCode.NotFound)
    }
}
