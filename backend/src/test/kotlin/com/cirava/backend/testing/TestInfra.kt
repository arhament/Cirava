package com.cirava.backend.testing

import com.cirava.backend.Backend
import com.cirava.backend.events.OutboxSink
import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.installBackend
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.RedisStore
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.opentelemetry.api.OpenTelemetry
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Real PostgreSQL/PostGIS and Redis for every integration test, started once per test
 * JVM (docs/adr/0032). Docker is required: a missing daemon fails the suite with a
 * clear message rather than skipping, because a skipped database test is not evidence.
 *
 * The database is provisioned exactly like the local stack: the same init script creates
 * the least-privileged `cirava_app` role, migrations run as `cirava_migrator`, and the
 * application pool connects as `cirava_app` — so every test also proves the grants.
 */
object TestInfra {
    const val MIGRATOR = "cirava_migrator"
    const val APP_ROLE = "cirava_app"
    private const val LOCAL_ONLY_PASSWORD = "cirava-local-only"

    private val rolesScript = Paths.get("..", "infra", "local", "postgres-init", "01-roles.sql").toAbsolutePath().normalize().also {
        check(Files.exists(it)) { "roles init script missing: $it" }
    }

    private val postgres: PostgreSQLContainer<*> by lazy {
        PostgreSQLContainer(DockerImageName.parse("postgis/postgis:17-3.5").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("cirava").withUsername(MIGRATOR).withPassword(LOCAL_ONLY_PASSWORD)
            .withCopyFileToContainer(MountableFile.forHostPath(rolesScript), "/docker-entrypoint-initdb.d/01-roles.sql")
            .also { it.start() }
    }
    private val redis: GenericContainer<*> by lazy {
        GenericContainer(DockerImageName.parse("redis:8.4-alpine")).withExposedPorts(6379).also { it.start() }
    }

    val databaseConfig: BackendConfig.Database by lazy {
        BackendConfig.Database(
            jdbcUrl = postgres.jdbcUrl, username = APP_ROLE, password = LOCAL_ONLY_PASSWORD,
            migrationUsername = MIGRATOR, migrationPassword = LOCAL_ONLY_PASSWORD,
            migrateOnStart = true, poolSize = 8
        ).also { Db.migrate(it) }
    }
    val redisUri: String by lazy { "redis://${redis.host}:${redis.getMappedPort(6379)}/0" }

    fun config(outboxEnabled: Boolean = false, maxBodyBytes: Long = 256 * 1024, behindTls: Boolean = false, termsEnforced: Boolean = false) = BackendConfig(
        profile = BackendConfig.Profile.Test,
        http = BackendConfig.Http("127.0.0.1", 0, maxBodyBytes, behindTls = behindTls),
        database = databaseConfig,
        redis = BackendConfig.Redis(redisUri),
        telemetry = BackendConfig.Telemetry("cirava-backend-test", null, exportEnabled = false),
        outbox = BackendConfig.Outbox(outboxEnabled, 10, 100, 3, dispatchInline = false, inlineTimeoutMillis = 3000),
        auth = BackendConfig.Auth(
            pepper = "test-pepper-not-a-secret-0123456789",
            accessTokenTtl = java.time.Duration.ofMinutes(15),
            refreshTokenTtl = java.time.Duration.ofDays(30),
            emailCodeTtl = java.time.Duration.ofMinutes(10),
            emailCodeMaxAttempts = 5,
            emailStartsPerClient = 10,
            deletionGrace = java.time.Duration.ofDays(7),
            webAuthn = BackendConfig.WebAuthn("localhost", "Cirava Test", listOf("http://localhost:8080"), "com.cirava.app", emptyList())
        ),
        push = BackendConfig.Push("local", null),
        email = BackendConfig.Email("local", null, null, "Cirava"),
        routing = BackendConfig.Routing(null, java.time.Duration.ofMinutes(3)),
        location = BackendConfig.Location("websocket", com.cirava.backend.location.LocationService.HistoryPolicy()),
        terms = BackendConfig.Terms(termsEnforced)
    )

    fun openDb(): Db = Db.open(databaseConfig)
    fun openRedis(): RedisStore = RedisStore.open(redisUri)

    /** A plain JDBC connection as the migration owner, for tests that must act above the application role. */
    fun migratorConnection(): java.sql.Connection =
        java.sql.DriverManager.getConnection(postgres.jdbcUrl, MIGRATOR, LOCAL_ONLY_PASSWORD)

    /**
     * A Redis store whose server has gone away: a throwaway container that is stopped
     * once the client has connected. Every command then fails after the client timeout.
     */
    fun deadRedis(): RedisStore {
        val box = GenericContainer(DockerImageName.parse("redis:8.4-alpine")).withExposedPorts(6379).also { it.start() }
        val store = RedisStore.open("redis://${box.host}:${box.getMappedPort(6379)}/0")
        box.stop()
        return store
    }

    /** A backend graph over the shared containers with a controllable clock. */
    fun backend(
        clock: MutableClock = MutableClock(),
        outboxEnabled: Boolean = false,
        maxBodyBytes: Long = 256 * 1024,
        behindTls: Boolean = false,
        redis: RedisStore = openRedis(),
        email: com.cirava.backend.notifications.TransactionalEmailProvider = com.cirava.backend.notifications.LocalSinkEmailProvider(),
        pushSender: com.cirava.backend.push.PushSender? = com.cirava.backend.push.LocalPushSender(),
        routesProvider: com.cirava.backend.routing.RoutesProvider? = null,
        /** The SMS boundary. Null is the honest default: no deployment has one. */
        smsProvider: com.cirava.backend.notifications.TransactionalSmsProvider? = null,
        /** The assistant's model. Null is every deployment's default: no provider configured. */
        assistantModel: com.cirava.backend.assistant.AssistantModel? = null,
        /** Terms of use enforcement; off like every deployment by default. */
        termsEnforced: Boolean = false
    ): Backend = Backend(config(outboxEnabled, maxBodyBytes, behindTls, termsEnforced), openDb(), redis, OpenTelemetry.noop(), clock, email, pushSender, routesProvider, smsProvider, assistantModel)

    /** Ktor's test host with the full plugin and route graph over [backend], plus any test-only [routes]. */
    fun app(backend: Backend, sink: OutboxSink = OutboxSink { }, routes: Route.() -> Unit = {}, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        environment { config = MapApplicationConfig() }
        application {
            installBackend(backend, sink)
            routing { routes() }
        }
        block()
    }

    /** Empties the mutable tables between tests through the application role (DELETE is granted; TRUNCATE is not). */
    private val redisAdmin by lazy { io.lettuce.core.RedisClient.create(redisUri).connect() }

    /** Rate-limit counters live in Redis under real TTLs; tests start from an empty keyspace. */
    fun clearRedis() { redisAdmin.sync().flushdb() }

    suspend fun clear(db: Db) {
        clearRedis()
        db.transaction { tx ->
            // Conversations first, and explicitly. A circle conversation cascades from its circle, but
            // a **direct** one has no circle, and since V013 no conversation cascades from its creator
            // either — deliberately, so that one person deleting their account cannot empty a family's
            // chat. The consequence is that nothing else here would clear them.
            tx.execute("DELETE FROM automations"); tx.execute("DELETE FROM driving_summaries"); tx.execute("DELETE FROM driving_presence"); tx.execute("DELETE FROM conversations") // cascades members, messages, reactions, deliveries, changes
            tx.execute("DELETE FROM circles") // cascades memberships, invitations, circle events, safety
            tx.execute("DELETE FROM push_tokens")
            tx.execute("DELETE FROM location_history"); tx.execute("DELETE FROM location_publications"); tx.execute("DELETE FROM location_audit")
            tx.execute("DELETE FROM terms_acceptances")
            tx.execute("DELETE FROM moderation_actions"); tx.execute("DELETE FROM account_restrictions")
            tx.execute("DELETE FROM reports") // its account ids are set null, not cascaded (evidence outlives accounts)
            tx.execute("DELETE FROM accounts") // cascades devices, sessions, passkeys, audit, account-bound challenges
            tx.execute("DELETE FROM email_challenges"); tx.execute("DELETE FROM webauthn_challenges")
            tx.execute("DELETE FROM outbox_events"); tx.execute("DELETE FROM idempotency_keys")
            tx.execute("DELETE FROM contact_email_tokens"); tx.execute("DELETE FROM contact_email_stops")
        }
    }
}

class MutableClock(private var now: Instant = Instant.parse("2026-09-18T12:00:00Z")) : Clock() {
    /** Follows the wall clock until [set] or [advance] pins it: for load runs, where real captures must not be "too old". */
    private var live = false
    fun advance(seconds: Long) { now = instant().plusSeconds(seconds); live = false }
    fun set(instant: Instant) { now = instant; live = false }
    fun followSystem() { live = true }
    override fun instant(): Instant = if (live) Instant.now() else now
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
}
