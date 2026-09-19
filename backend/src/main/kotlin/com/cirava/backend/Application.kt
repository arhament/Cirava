package com.cirava.backend

import com.cirava.backend.accounts.AccountService
import com.cirava.backend.api.BodyLimitPlugin
import com.cirava.backend.auth.EmailCodeService
import com.cirava.backend.auth.PasskeyService
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.notifications.TransactionalEmailProvider
import com.cirava.backend.sessions.SessionService
import com.cirava.backend.api.IdempotencyStore
import com.cirava.backend.api.RateLimiter
import com.cirava.backend.api.clientAddress
import com.cirava.backend.api.installErrorContract
import com.cirava.backend.api.v1Routes
import com.cirava.backend.events.OutboxDispatcher
import com.cirava.backend.events.OutboxSink
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.infrastructure.Telemetry
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.RedisStore
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.netty.EngineMain
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.routing.routing
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.ktor.v3_0.KtorServerTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.time.Clock
import java.time.Duration
import java.util.UUID

fun main(args: Array<String>) = EngineMain.main(args)

/**
 * Everything the process owns, built once per start and closed in reverse on stop.
 * Handed to the routes so tests can build the same graph over Testcontainers.
 */
class Backend(
    val config: BackendConfig,
    val db: Db,
    val redis: RedisStore,
    val telemetry: OpenTelemetry,
    val clock: Clock = Clock.systemUTC(),
    /** The transactional email boundary; the local sink unless the environment names a provider (11e). */
    val email: TransactionalEmailProvider = LocalSinkEmailProvider()
) : AutoCloseable {
    val outboxWriter = OutboxWriter(clock)
    val idempotency = IdempotencyStore(db, clock)
    val rateLimiter = RateLimiter(redis)
    val sessions = SessionService(db, config.auth, clock)
    val emailCodes = EmailCodeService(db, config.auth, sessions, email, outboxWriter, clock)
    val passkeys = PasskeyService(db, config.auth, sessions, clock)
    val accounts = AccountService(db, config.auth, sessions, outboxWriter, clock)
    val circles = com.cirava.backend.circles.CircleService(db, outboxWriter, clock)
    /** The anonymous rate-limit subject for this deployment's proxy situation. */
    val anonymousSubject: (io.ktor.server.application.ApplicationCall) -> String = { it.clientAddress(config.http.behindTls) }
    private val closers = ArrayDeque<AutoCloseable>()
    fun onClose(c: AutoCloseable) = closers.addFirst(c)
    override fun close() { closers.forEach { runCatching { it.close() } }; runCatching { redis.close() }; runCatching { db.close() } }
}

/** The production module Ktor's `EngineMain` loads from `application.yaml`. */
fun Application.module() {
    val config = BackendConfig.from(environment.config)
    if (config.database.migrateOnStart) Db.migrate(config.database)
    val db = Db.open(config.database)
    val redis = RedisStore.open(config.redis.uri)
    val (otel, otelCloser) = Telemetry.open(config.telemetry)
    val email: TransactionalEmailProvider = when (config.auth.emailProvider) {
        "local" -> LocalSinkEmailProvider()
        else -> throw com.cirava.backend.infrastructure.ConfigurationException("Unknown email provider '${config.auth.emailProvider}' (a hosted provider arrives in 11e)")
    }
    val backend = Backend(config, db, redis, otel, email = email).also { it.onClose(otelCloser) }
    // 11e binds the push sink; until then dispatched events are acknowledged into the log only.
    val sink = OutboxSink { event -> LoggerFactory.getLogger("cirava.outbox").info("outbox.event type={} aggregate={} id={}", event.eventType, event.aggregateType, event.id) }
    installBackend(backend, sink)
    // The module created the graph, so the module closes it; installBackend never owns what it was handed.
    monitor.subscribe(ApplicationStopped) { backend.close() }
}

/**
 * Installs plugins, routes and background workers over an already-built [Backend].
 * Shared by production and tests; the caller keeps ownership of [backend] and closes it.
 */
fun Application.installBackend(backend: Backend, sink: OutboxSink) {
    val config = backend.config
    install(CallId) {
        // Never trust an inbound id blindly; accept only a well-formed one, else mint.
        retrieve { call -> call.request.headers[HttpHeaders.XRequestId]?.takeIf { it.length in 8..64 && it.all { ch -> ch.isLetterOrDigit() || ch == '-' } } }
        generate { UUID.randomUUID().toString() }
        replyToHeader(HttpHeaders.XRequestId)
    }
    install(CallLogging) {
        level = Level.INFO
        callIdMdc("requestId")
        // Path and status only: never a query string (it could carry a token) and never a body.
        format { call -> "http ${call.request.local.method.value} ${call.request.local.uri.substringBefore('?')} -> ${call.response.status()?.value ?: "-"}" }
        filter { call -> !call.request.local.uri.startsWith("/health") }
    }
    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
        header("Cache-Control", "no-store")
        header("Referrer-Policy", "no-referrer")
        // Not the framework and its version: a banner is free reconnaissance.
        header(HttpHeaders.Server, "cirava")
        if (config.http.behindTls) header("Strict-Transport-Security", "max-age=31536000; includeSubDomains")
    }
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = false; explicitNulls = false; encodeDefaults = true })
    }
    if (backend.telemetry !== OpenTelemetry.noop()) {
        install(KtorServerTelemetry) { setOpenTelemetry(backend.telemetry) }
    }
    install(BodyLimitPlugin) { maxBytes = config.http.maxBodyBytes }
    installErrorContract()

    routing { v1Routes(backend) }

    val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    if (config.outbox.enabled) {
        OutboxDispatcher(backend.db, sink, config.outbox.batchSize, config.outbox.maxAttempts, backend.clock, backend.telemetry)
            .start(workers, Duration.ofMillis(config.outbox.pollIntervalMillis))
        // Housekeeping rides the same switch: deletions past their grace period, stale challenges, spent idempotency keys.
        backend.accounts.startMaintenance(workers, Duration.ofMinutes(5)) {
            backend.emailCodes.purgeExpired(); backend.passkeys.purgeExpiredChallenges(); backend.idempotency.purgeExpired(); backend.circles.expireDue()
        }
    }
    monitor.subscribe(ApplicationStopped) {
        workers.cancel()
        log.info("backend.stopped")
    }
    log.info("backend.started profile={} port={} outbox={}", config.profile, config.http.port, config.outbox.enabled)
}
