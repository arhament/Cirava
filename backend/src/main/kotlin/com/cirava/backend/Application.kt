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
import com.cirava.backend.events.LateBoundNudge
import com.cirava.backend.events.OutboxDispatcher
import com.cirava.backend.events.OutboxNudge
import com.cirava.backend.events.OutboxSink
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.notifications.BrevoEmailProvider
import com.cirava.backend.push.FcmPushSender
import com.cirava.backend.push.GoogleServiceAccount
import com.cirava.backend.push.LocalPushSender
import com.cirava.backend.push.PushFanOut
import com.cirava.backend.push.PushSender
import com.cirava.backend.push.PushTokenStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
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
import org.slf4j.event.Level
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * `backend` serves; `backend migrate` applies the migrations as the migration role and
 * exits — the deliberate step a hosted environment runs before a new revision serves
 * (docs/adr/0032, 0036), instead of migrating at start.
 */
fun main(args: Array<String>) {
    // The owner's moderation tool (2026-11-29): run inside the backend container over SSH, never reachable by request.
    if (args.firstOrNull() == "moderate") {
        val config = BackendConfig.from(io.ktor.server.config.yaml.YamlConfig("application.yaml") ?: io.ktor.server.config.MapApplicationConfig())
        kotlin.system.exitProcess(com.cirava.backend.trust.ModerateCommand.run(config, args.drop(1), System.out))
    }
    if (args.firstOrNull() == "migrate") {
        val config = BackendConfig.from(io.ktor.server.config.yaml.YamlConfig("application.yaml") ?: io.ktor.server.config.MapApplicationConfig())
        val result = Db.migrate(config.database)
        println("migrated=" + result.migrationsExecuted + " schema=" + (result.targetSchemaVersion ?: "current"))
        return
    }
    EngineMain.main(args)
}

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
    /** The transactional email boundary: the local sink, or the hosted provider the environment names (docs/adr/0036). */
    val email: TransactionalEmailProvider = LocalSinkEmailProvider(),
    /** The push platform: the local recorder, FCM, or none (registrations kept, wake-ups counted and dropped). */
    val pushSender: PushSender? = LocalPushSender(),
    /** The routing provider, where this deployment holds a Routes key. Null plans no routes and says so. */
    private val routesProvider: com.cirava.backend.routing.RoutesProvider? = null,
    /**
     * The SMS boundary, for emergency contacts who are not Cirava users (Phase 18, 18-C).
     *
     * Null is the honest default and the current state of every deployment: no SMS provider is
     * configured anywhere in this repository, so a contact with only a phone number is recorded as
     * `AwaitingRemoteCapability` rather than as anything having been attempted.
     */
    private val smsProvider: com.cirava.backend.notifications.TransactionalSmsProvider? = null,
    /**
     * The assistant's model (docs/adr/0049). Null is the default and the state of every deployment
     * until the owner configures a provider: the assistant then answers that it is not set up.
     */
    private val assistantModel: com.cirava.backend.assistant.AssistantModel? = null,
    /** Google Play purchase verification (docs/adr/0052). Null where billing is not configured. */
    private val playPurchases: com.cirava.backend.billing.PlayPurchases? = null
) : AutoCloseable {
    // Declared first: members below register themselves here during construction.
    private val closers = ArrayDeque<AutoCloseable>()
    /** Bound to the dispatcher by [installBackend]; until then an append nudges nothing. */
    val outboxNudge = LateBoundNudge()
    val outboxWriter = OutboxWriter(clock, outboxNudge)
    val pushTokens = PushTokenStore(db, clock)
    /** The outbox sink of this deployment: every circle event wakes the phones it concerns (docs/adr/0036). */
    val pushFanOut = PushFanOut(db, pushTokens, pushSender, clock, telemetry)
    val idempotency = IdempotencyStore(db, clock)
    val rateLimiter = RateLimiter(redis)
    val sessions = SessionService(db, config.auth, clock)
    val emailCodes = EmailCodeService(db, config.auth, sessions, email, outboxWriter, clock)
    val passkeys = PasskeyService(db, config.auth, sessions, clock)
    val accounts = AccountService(db, config.auth, sessions, outboxWriter, clock)
    /** Display names (docs/adr/0053): optional, visible only to active circle-mates. */
    val profiles = com.cirava.backend.accounts.ProfileService(db, clock)
    /** The person's own data as one document, and its per-kind counts (docs/adr/0051). */
    val dataExport = com.cirava.backend.privacy.DataExportService(db, clock)
    val circles = com.cirava.backend.circles.CircleService(db, outboxWriter, clock)
    /** The location cloud (docs/adr/0038) and its realtime hub (docs/adr/0039); the hub bridges instances through Redis. */
    val locations = com.cirava.backend.location.LocationService(db, outboxWriter, clock, config.location.history)
    val realtime = com.cirava.backend.location.RealtimeHub(if (config.location.realtime == com.cirava.contract.v1.RealtimeModes.WEBSOCKET) redis else null, telemetry = telemetry).also { hub ->
        onClose(hub)
        pushFanOut.live = { plan -> hub.publishWakeUp(plan.accountIds, plan.wakeUp.eventId, plan.wakeUp.targetType, plan.wakeUp.targetId) }
    }
    /**
     * Route planning (docs/adr/0043). The provider exists only where a key does; the client
     * never holds one, because a Routes key cannot be restricted to an Android app.
     */
    val routes = com.cirava.backend.routing.RouteService(
        provider = routesProvider ?: com.cirava.backend.routing.UnconfiguredRoutesProvider,
        redis = redis,
        clock = clock,
        cacheTtl = config.routing.cacheTtl
    )

    /**
     * Shared trips (docs/adr/0043). Holds the live view a traveller reports and the per-trip
     * consent that lets a circle see it — never a coordinate, never a route, never a history.
     */
    /**
     * The seam between the services that know something happened and the engine that acts on it
     * (docs/adr/0046). Connected to [automations] below, once, because the dependency genuinely runs
     * both ways: a gathering emits a fact, and a rule's action creates a task through the planner.
     */
    val facts = com.cirava.backend.automation.FactBus()

    /** Trips tell safety when somebody arrived; connected below, once safety exists (Phase 18). */
    val arrivals = com.cirava.backend.trips.ArrivalBus()

    val trips = com.cirava.backend.trips.TripService(db, clock, facts = facts, arrivals = arrivals)

    /**
     * The family planner (docs/adr/0044): gatherings and who was invited, tasks, shopping,
     * birthdays and announcements, all circle-owned and all read through bounded windows.
     */
    val planner = com.cirava.backend.planner.PlannerService(db, clock, facts = facts, outbox = outboxWriter)

    /**
     * Messaging (docs/adr/0045): the authority for what was said, in what order, and who may read
     * it. The phone's encrypted store becomes a cache of this plus the queue of what it has not
     * managed to send yet.
     */
    val messaging = com.cirava.backend.messaging.MessagingService(db, outboxWriter, clock)
    /** Reports (2026-11-29): read only by the moderator tool. */
    val reports = com.cirava.backend.trust.ReportService(db, clock, profiles, messaging)

    /**
     * Calls (docs/adr/0050): state and the two descriptions only; the media goes phone to phone. Placed
     * by whoever may write in the direct conversation, which messaging decides.
     */
    val calls = com.cirava.backend.calls.CallService(db, outboxWriter, clock, messaging, config.ice)
    /** Blocking (2026-11-29, docs/security/blocking-policy.md). */
    val blocks = com.cirava.backend.trust.BlockService(db, clock, profiles, locations, calls)
    /** Terms of use (2026-11-29): acceptance, and whether new content waits for it (off unless configured). */
    val terms = com.cirava.backend.trust.TermsService(db, clock, enforced = config.terms.enforced)
    /** Moderation (2026-11-29): the owner's server-side tool; moderators come from the read-only allowlist file (M-1). */
    val moderation = com.cirava.backend.trust.ModerationService(db, clock, sessions, email, com.cirava.backend.trust.ModerateCommand.moderatorsFromFile(), System.getenv("CIRAVA_CONTACT_EMAIL"))

    /**
     * Safety on the server (docs/adr/0045): the real implementation behind `SafetySyncGateway`, so an
     * alert reaches the audience and an acknowledgement reaches the subject. Holds no coordinate.
     */
    /** Emergency contacts, and the SMS channel that reaches the ones who are not Cirava users. */
    /** Whether this deployment can actually send an SMS, so no screen offers a channel it lacks. */
    val smsAvailable: Boolean = smsProvider != null

    /**
     * Email to emergency contacts who don't use Cirava (5 Dec 2026), over the same provider as sign-in codes.
     * The stop link points at this server's public origin: the WebAuthn relying party in production (always the
     * public host, checked at start-up), the configured plain origin locally.
     */
    val contactEmail: com.cirava.backend.safety.ContactEmailChannel? =
        if (!config.email.contactAlerts) null else com.cirava.backend.safety.ContactEmailChannel(
            db, clock, email,
            publicBase = config.auth.webAuthn.let { w ->
                if (w.rpId == "localhost") w.origins.firstOrNull { it.startsWith("http") }?.trimEnd('/') ?: "http://localhost:8080"
                else "https://${w.rpId}"
            }
        )

    val emergencyContacts = com.cirava.backend.safety.EmergencyContactService(db, clock, smsProvider ?: com.cirava.backend.notifications.NoSmsProvider, outboxWriter, contactEmail)

    val safety = com.cirava.backend.safety.SafetyService(db, outboxWriter, clock, emergencyContacts).also { s ->
        // The other half of `arrivals`: a trip reaching Arriving or Completed ends a session that
        // was watching it, rather than leaving it to time out and alarm everybody about somebody
        // who has already arrived.
        arrivals.connect(object : com.cirava.backend.trips.TripArrivals {
            override suspend fun onTripArrived(subject: com.cirava.app.domain.identity.AccountId, tripId: String) {
                java.util.UUID.fromString(subject.value).let { s.onTripArrived(it, tripId) }
            }
        })
    }

    /**
     * Driving summaries (docs/adr/0046). Self-scoped: every read is the actor's own, because the
     * `DrivingShareGrant` that would authorize a cross-member read has no server table.
     */
    val driving = com.cirava.backend.driving.DrivingService(db, clock)

    /** Driving mode shared with one circle, across phones: the grant the phone used to keep to itself. */
    val drivingPresence = com.cirava.backend.driving.DrivingPresenceService(db, outboxWriter, clock)

    /**
     * Automation (docs/adr/0046). Every action is dispatched through the service that already owns
     * that thing — planner, messaging, the outbox — **as the rule's owner**, so those services
     * authorize it a second time and the dispatch cannot act unauthorized even if the engine's
     * pre-check were wrong.
     */
    val automations = com.cirava.backend.automation.AutomationService(
        db, outboxWriter, clock,
        com.cirava.backend.automation.BackendAutomationActions(db, planner, messaging, outboxWriter, clock, safety, allowsContent = { terms.allows(it) })
    ).also { facts.connect(it) }

    /**
     * The assistant (docs/adr/0049). Its tools call the services above **as the person asking**, so
     * each of them authorizes the read exactly as it would for the app; the only write is a proposed
     * task, created through the planner when that person confirms it.
     */
    /** Membership (docs/adr/0052). Consulted by Plus features only; no safety path reads it. */
    val billing = com.cirava.backend.billing.BillingService(db, clock, playPurchases, enforced = config.billing.enforced)
    val assistantProposals = com.cirava.backend.assistant.RedisProposalStore(redis, clock)
    val assistant = com.cirava.backend.assistant.AssistantService(
        assistantModel,
        com.cirava.backend.assistant.AssistantTools(db, circles, locations, trips, safety, planner, assistantProposals),
        planner, assistantProposals, db, clock, profiles
    )

    /** The anonymous rate-limit subject for this deployment's proxy situation. */
    val anonymousSubject: (io.ktor.server.application.ApplicationCall) -> String = { it.clientAddress(config.http.behindTls) }
    fun onClose(c: AutoCloseable) = closers.addFirst(c)
    override fun close() { closers.forEach { runCatching { it.close() } }; runCatching { redis.close() }; runCatching { db.close() } }
}

/** The production module Ktor's `EngineMain` loads from `application.yaml`. */
fun Application.module() {
    val config = BackendConfig.from(environment.config)
    if (config.database.migrateOnStart) Db.migrate(config.database)
    val db = Db.open(config.database)
    val redis = RedisStore.open(config.redis.uri, java.time.Duration.ofSeconds(config.redis.timeoutSeconds.toLong()))
    val (otel, otelCloser) = Telemetry.open(config.telemetry)
    // One outbound client for the hosted providers (email, push): TLS by the JDK, bounded timeouts, no retries of its own.
    val outbound = HttpClient(CIO) {
        install(HttpTimeout) { connectTimeoutMillis = 5_000; requestTimeoutMillis = 10_000; socketTimeoutMillis = 10_000 }
        expectSuccess = false
    }
    val email: TransactionalEmailProvider = when (config.email.provider) {
        "local" -> LocalSinkEmailProvider()
        "brevo" -> BrevoEmailProvider(config.email.apiKey!!, config.email.fromAddress!!, config.email.fromName, outbound)
        else -> throw com.cirava.backend.infrastructure.ConfigurationException("Unknown email provider '${config.email.provider}'")
    }
    val push: PushSender? = when (config.push.provider) {
        "local" -> LocalPushSender()
        "fcm" -> FcmPushSender(GoogleServiceAccount.parse(config.push.fcmServiceAccountJson!!), outbound)
        "none" -> null
        else -> throw com.cirava.backend.infrastructure.ConfigurationException("Unknown push provider '${config.push.provider}'")
    }
    val routing = config.routing.apiKey?.let { com.cirava.backend.routing.GoogleRoutesProvider(it, outbound) }
    val assistantModel = when (config.assistant.provider) {
        "anthropic" -> com.cirava.backend.assistant.AnthropicAssistantModel.create(config.assistant.apiKey!!, config.assistant.model)
        else -> null
    }
    val play = if (config.billing.configured) {
        com.cirava.backend.billing.GooglePlayPurchases(GoogleServiceAccount.parse(config.billing.playServiceAccountJson!!), outbound, config.billing.packageName!!)
    } else null
    val sms = if (config.sms.provider == "twilio") {
        com.cirava.backend.notifications.TwilioSmsProvider(config.sms.accountSid!!, config.sms.authToken!!, config.sms.from!!, outbound)
    } else null
    val backend = Backend(config, db, redis, otel, email = email, pushSender = push, routesProvider = routing, smsProvider = sms, assistantModel = assistantModel, playPurchases = play)
        .also { it.onClose(otelCloser); it.onClose(outbound) }
    installBackend(backend, backend.pushFanOut)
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
    install(io.ktor.server.websocket.WebSockets) {
        pingPeriodMillis = 30_000
        timeoutMillis = 60_000
        maxFrameSize = com.cirava.contract.v1.RealtimeLimits.MAX_FRAME_BYTES.toLong()
        masking = false
    }
    installErrorContract()

    routing { v1Routes(backend) }

    val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    backend.realtime.bridgeScope = workers
    if (config.outbox.enabled) {
        val dispatcher = OutboxDispatcher(backend.db, sink, config.outbox.batchSize, config.outbox.maxAttempts, backend.clock, backend.telemetry)
        dispatcher.start(workers, Duration.ofMillis(config.outbox.pollIntervalMillis))
        // After a commit that appended events: a pass in the request itself where CPU only exists during
        // requests, otherwise a wake-up of the loop so nothing waits for the poll interval (docs/adr/0036).
        backend.outboxNudge.target = if (config.outbox.dispatchInline) dispatcher.inlineNudge(Duration.ofMillis(config.outbox.inlineTimeoutMillis)) else OutboxNudge { dispatcher.kick() }
    }

    // Housekeeping — deletions past their grace period, stale challenges, spent idempotency keys —
    // used to live inside the branch above, and had no business there (docs/adr/0046). With
    // `CIRAVA_OUTBOX_ENABLED=false` nothing purged expired WebAuthn challenges or idempotency keys, no
    // planner reminder was ever sent, and the pass that makes the **server** notice a missed check-in
    // never ran: a deployment could switch off event dispatch and silently lose a safety guarantee.
    //
    // Every subsystem below rides this one five-minute pass deliberately; a second timer would be a
    // second thing to get wrong. Nothing in the block touches the dispatcher.
    backend.accounts.startMaintenance(workers, Duration.ofMinutes(5)) {
        backend.emailCodes.purgeExpired(); backend.passkeys.purgeExpiredChallenges(); backend.idempotency.purgeExpired(); backend.circles.expireDue()
        backend.circles.purgeDissolved(Duration.ofDays(com.cirava.contract.v1.CircleLimits.DISSOLVED_RETENTION_DAYS))
        backend.locations.expireDue(); backend.locations.applyRetention()
        // The planner's own upkeep and its reminders ride the same five-minute pass (docs/adr/0044).
        // A reminder an hour ahead does not need a tighter cadence than that, and an extra timer
        // would be a second scheduler for no benefit.
        backend.planner.runUpkeep()
        for (due in backend.planner.sendDueReminders()) {
            backend.realtime.publishPlanner(
                due.circleId, due.recipients,
                com.cirava.contract.v1.PlannerChangeKinds.GATHERING, due.gathering.id.value
            )
        }
        // Safety rides it too (docs/adr/0045). This is the pass that makes the **server** notice a
        // missed check-in: until now only the subject's own device could, so a flat battery meant
        // nobody was told at all — the exact circumstance a check-in exists for. Five minutes is
        // the right cadence for a deadline measured in tens of minutes, and a tighter timer would
        // be a second scheduler for no benefit.
        backend.safety.runUpkeep(Duration.ofHours(com.cirava.contract.v1.SafetyLimits.RETENTION_HOURS))
        // Driving summaries age out on the same pass (docs/adr/0046). Ninety days: long enough that
        // surviving a reinstall is worth something, short enough that a year of somebody's routine is
        // not sitting there waiting to be asked for.
        backend.driving.runUpkeep(Duration.ofDays(com.cirava.contract.v1.DrivingLimits.RETENTION_DAYS))
        // Stop links older than a year are forgotten; a stop already recorded is kept (5 Dec 2026).
        backend.contactEmail?.purgeTokens()
        // Automation rides the same pass (docs/adr/0046): the rules whose scheduled moment has come,
        // then execution-record retention. No new timer and no Android loop — a rule about "after
        // 18:00" does not need a tighter cadence than five minutes, and a second scheduler is a second
        // thing to get wrong.
        // The gathering facts the reactive half cannot produce: "starting soon" and "began" are both
        // moments in time, so they belong on the pass rather than on a request. Emitted before
        // `runDue` so a rule whose scheduled moment and whose gathering fall in the same pass sees
        // them in the order they happened.
        backend.planner.publishGatheringFacts()
        backend.automations.runDue()
        backend.automations.runUpkeep(Duration.ofDays(com.cirava.contract.v1.AutomationLimits.EXECUTION_RETENTION_DAYS))
        // Messaging's upkeep closes conversations nobody is in and prunes the change log. It does
        // **not** drop messages for age: a conversation is the history a family expects to keep.
        backend.messaging.runUpkeep(
            Duration.ofDays(com.cirava.contract.v1.MessagingLimits.CHANGE_LOG_DAYS),
            Duration.ofDays(com.cirava.contract.v1.MessagingLimits.CLOSED_CONVERSATION_DAYS)
        )
        // Calls: a ring nobody answered and a call both phones went quiet on are settled here too, and
        // history past thirty days goes (docs/adr/0050).
        backend.calls.runUpkeep()
        // Delivered events are machinery, not history: kept a week, dead letters a month (docs/adr/0051).
        backend.db.transaction { tx -> com.cirava.backend.events.OutboxRetention.prune(tx, backend.clock.instant()) }
        // The assistant's audit is identifiers only, and still not kept past thirty days (docs/adr/0049).
        backend.assistant.runUpkeep(Duration.ofDays(com.cirava.contract.v1.AssistantLimits.AUDIT_RETENTION_DAYS))
        // Closed reports and their evidence go 180 days after closing (owner, R1, 2026-11-29).
        backend.reports.runUpkeep()
        backend.moderation.runUpkeep()
    }
    monitor.subscribe(ApplicationStopped) {
        workers.cancel()
        log.info("backend.stopped")
    }
    log.info("backend.started profile={} port={} outbox={} inline={} push={} email={} assistant={}", config.profile, config.http.port, config.outbox.enabled, config.outbox.dispatchInline, backend.pushSender?.name ?: "none", backend.email.name, backend.assistant.modelId ?: "none")
}
