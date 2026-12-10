package com.cirava.backend.infrastructure

import io.ktor.server.config.ApplicationConfig

/**
 * Every setting the backend reads, typed, resolved once at start (docs/adr/0032).
 *
 * Values come from `application.yaml` and may be overridden by environment variables;
 * secrets come **only** from the environment or an injected secret file, never from a
 * committed file. A production profile refuses to start with a missing secret or a
 * development default, so a misconfigured deployment fails closed at boot instead of
 * serving with a known password.
 */
data class BackendConfig(
    val profile: Profile,
    val http: Http,
    val database: Database,
    val redis: Redis,
    val telemetry: Telemetry,
    val outbox: Outbox,
    val auth: Auth,
    val push: Push,
    val email: Email,
    val routing: Routing,
    val location: Location,
    val assistant: Assistant = Assistant.NONE,
    /** The calls' network path (docs/adr/0050): STUN and TURN from the environment only, none by default. */
    val ice: com.cirava.backend.calls.CallService.Ice = com.cirava.backend.calls.CallService.Ice(),
    /** Membership (docs/adr/0052). No billing and nothing enforced by default. */
    val billing: Billing = Billing.NONE,
    /** SMS to emergency contacts who don't use Cirava (Phase 18-C). None by default: nothing is sent. */
    val sms: Sms = Sms.NONE,
    /** Terms of use (2026-11-29). Not enforced by default: new content is refused without acceptance only when on. */
    val terms: Terms = Terms.OFF
) {
    enum class Profile { Local, Test, Staging, Production }

    /**
     * [behindTls] means the process sits behind the platform's TLS-terminating proxy: HSTS is
     * sent and the proxy's `X-Forwarded-For` is trusted for the client address. Off, the socket
     * peer is the client and forwarded headers are ignored (they would be client-controlled).
     */
    data class Http(val host: String, val port: Int, val maxBodyBytes: Long, val behindTls: Boolean)

    data class Database(
        val jdbcUrl: String, val username: String, val password: String,
        /** Migrations may run as a different, more privileged role than the application (docs/adr/0032). */
        val migrationUsername: String, val migrationPassword: String,
        val migrateOnStart: Boolean, val poolSize: Int
    ) {
        /** Never let a config dump carry a secret into a log line. */
        override fun toString() = "Database(jdbcUrl=$jdbcUrl, username=$username, migrationUsername=$migrationUsername, migrateOnStart=$migrateOnStart, poolSize=$poolSize, password=<redacted>)"
    }

    /** [timeoutSeconds]: connect and command timeout; 2 s unless a slow host needs more (an Oracle micro did). */
    data class Redis(val uri: String, val timeoutSeconds: Int = 2)

    data class Telemetry(val serviceName: String, val otlpEndpoint: String?, val exportEnabled: Boolean)

    /**
     * [dispatchInline] runs an outbox pass inside the request that appended the event, bounded by
     * [inlineTimeoutMillis], before the request answers (docs/adr/0036): on a platform that grants
     * CPU only while a request is in flight, the background loop alone would deliver nothing
     * until the next request happened to arrive.
     */
    data class Outbox(val enabled: Boolean, val batchSize: Int, val pollIntervalMillis: Long, val maxAttempts: Int, val dispatchInline: Boolean, val inlineTimeoutMillis: Long)

    /**
     * Push (docs/adr/0036). `local` records wake-ups in memory for the developer and the device
     * tests; `fcm` needs the Firebase service account JSON (the whole document, from the
     * environment or a mounted secret file — never a committed file); `none` accepts token
     * registrations and drops wake-ups, counted, for a staging environment that has no push
     * platform yet. Production refuses anything but `fcm`.
     */
    data class Push(val provider: String, val fcmServiceAccountJson: String?) {
        override fun toString() = "Push(provider=$provider, fcmServiceAccount=${if (fcmServiceAccountJson == null) "absent" else "<redacted>"})"
    }

    /**
     * The location cloud (docs/adr/0038, 0039). [realtime] is `websocket` where a connection may live
     * (the LAN backend, an always-on instance) and `poll` where every open connection is billed as a
     * request (request-billed Cloud Run); the phone reads it from `/v1/meta`. The trail is bounded by
     * [history]: days kept, minimum spacing between points, and a hard cap per account.
     */
    data class Location(val realtime: String, val history: com.cirava.backend.location.LocationService.HistoryPolicy)

    /**
     * Route planning (docs/adr/0043). The Routes API key is a **server** secret: Google's
     * web-service keys take IP restrictions only, so this value must never reach an APK.
     * Absent means the deployment plans no routes and says so.
     */
    data class Routing(val apiKey: String?, val cacheTtl: java.time.Duration) {
        val configured: Boolean get() = apiKey != null
        override fun toString() = "Routing(configured=$configured, cacheTtl=$cacheTtl, apiKey=${if (apiKey == null) "absent" else "<redacted>"})"
    }

    /**
     * The assistant (docs/adr/0049, 0055). `none` unless the owner has configured a provider: `anthropic`
     * (key in ANTHROPIC_API_KEY) or `gemini` (key in GEMINI_API_KEY). The key is a backend secret from the
     * environment only, and its use can cost money per question, so it is never on by default anywhere.
     */
    data class Assistant(val provider: String, val apiKey: String?, val model: String) {
        val configured: Boolean get() = provider != "none"
        override fun toString() = "Assistant(provider=$provider, model=$model, apiKey=${if (apiKey == null) "absent" else "<redacted>"})"

        companion object {
            const val DEFAULT_MODEL = "claude-opus-5-5"
            /** Stable, on Gemini's free tier, and Google's pick for new projects (checked 2026-12-10, docs/adr/0055). */
            const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
            val NONE = Assistant("none", null, DEFAULT_MODEL)

            fun defaultModel(provider: String) = if (provider == "gemini") DEFAULT_GEMINI_MODEL else DEFAULT_MODEL
        }
    }

    /**
     * Membership (docs/adr/0052). `play` verifies purchases with the Google Play Developer API as a service
     * account (a backend secret, environment only). [enforced] turns the Plus gates on; it is refused
     * without `play`, because a gate nobody can pass would take features away from everyone.
     * [rtdnSecret] guards the Pub/Sub push endpoint for Play's notifications.
     */
    /** [enforced]: refuse new content (messages, names, photos, circle names, plans) until the current terms are accepted. */
    data class Terms(val enforced: Boolean) {
        companion object { val OFF = Terms(enforced = false) }
    }

    data class Billing(val provider: String, val playServiceAccountJson: String?, val packageName: String?, val enforced: Boolean, val rtdnSecret: String?) {
        val configured: Boolean get() = provider == "play"
        override fun toString() = "Billing(provider=$provider, packageName=$packageName, enforced=$enforced, serviceAccount=${if (playServiceAccountJson == null) "absent" else "<redacted>"}, rtdnSecret=${if (rtdnSecret == null) "absent" else "<redacted>"})"

        companion object {
            val NONE = Billing("none", null, null, enforced = false, rtdnSecret = null)
        }
    }

    /**
     * SMS (Phase 18-C). `twilio` sends through Twilio's Messages API with the account SID, auth token
     * (a secret, environment only) and a sending number or Messaging Service SID. `none` records
     * contacts without Cirava as not reachable yet, and says so.
     */
    data class Sms(val provider: String, val accountSid: String?, val authToken: String?, val from: String?) {
        override fun toString() = "Sms(provider=$provider, accountSid=$accountSid, from=$from, authToken=${if (authToken == null) "absent" else "<redacted>"})"

        companion object {
            val NONE = Sms("none", null, null, null)
        }
    }

    /** Transactional email (docs/adr/0033, 0036): `local` is the in-memory sink; `brevo` is the hosted provider. */
    data class Email(val provider: String, val apiKey: String?, val fromAddress: String?, val fromName: String) {
        override fun toString() = "Email(provider=$provider, fromAddress=$fromAddress, fromName=$fromName, apiKey=${if (apiKey == null) "absent" else "<redacted>"})"
    }

    /**
     * Identity settings (docs/adr/0033). The pepper keys the HMAC over email codes so a
     * copied database cannot brute-force six digits; it is a secret from the environment.
     * The WebAuthn relying party id is the backend's public host; its origins are the
     * Android app's signing-key origins (`android:apk-key-hash:…`) plus, locally, the
     * plain HTTP origin. Digital Asset Links are served from the same settings.
     */
    data class Auth(
        val pepper: String,
        val accessTokenTtl: java.time.Duration,
        val refreshTokenTtl: java.time.Duration,
        val emailCodeTtl: java.time.Duration,
        val emailCodeMaxAttempts: Int,
        /** Sign-in starts one client address may make in ten minutes. 10 in production; the LAN developer backend, where one phone runs whole test suites, may raise it. */
        val emailStartsPerClient: Int,
        val deletionGrace: java.time.Duration,
        val webAuthn: WebAuthn
    ) {
        override fun toString() = "Auth(accessTokenTtl=$accessTokenTtl, refreshTokenTtl=$refreshTokenTtl, emailCodeTtl=$emailCodeTtl, emailCodeMaxAttempts=$emailCodeMaxAttempts, deletionGrace=$deletionGrace, webAuthn=$webAuthn, pepper=<redacted>)"
    }

    data class WebAuthn(
        val rpId: String,
        val rpName: String,
        val origins: List<String>,
        /** The Android package and signing-certificate SHA-256 fingerprints published in assetlinks.json. */
        val androidPackage: String,
        val androidCertSha256: List<String>
    )

    val isProduction: Boolean get() = profile == Profile.Production

    companion object {
        private const val DEV_DB_PASSWORD = "cirava-local-only"
        private const val DEV_PEPPER = "cirava-local-only-pepper"

        fun from(config: ApplicationConfig, env: Map<String, String> = System.getenv()): BackendConfig {
            fun str(key: String, envName: String, default: String? = null): String =
                env[envName]?.takeIf { it.isNotBlank() }
                    ?: config.propertyOrNull(key)?.getString()?.takeIf { it.isNotBlank() }
                    ?: default
                    ?: throw ConfigurationException("Missing required setting $key ($envName)")
            fun int(key: String, envName: String, default: Int) = str(key, envName, default.toString()).toIntOrNull()
                ?: throw ConfigurationException("$key must be an integer")
            fun bool(key: String, envName: String, default: Boolean) = when (str(key, envName, default.toString()).lowercase()) {
                "true" -> true; "false" -> false; else -> throw ConfigurationException("$key must be true or false")
            }

            val profile = when (str("cirava.profile", "CIRAVA_PROFILE", "local").lowercase()) {
                "local" -> Profile.Local; "test" -> Profile.Test; "staging" -> Profile.Staging; "production", "prod" -> Profile.Production
                else -> throw ConfigurationException("CIRAVA_PROFILE must be local, test, staging or production")
            }
            val production = profile == Profile.Production || profile == Profile.Staging
            val dbPassword = str("cirava.database.password", "CIRAVA_DB_PASSWORD", if (production) null else DEV_DB_PASSWORD)
            val migrationUser = str("cirava.database.migrationUsername", "CIRAVA_DB_MIGRATION_USERNAME", str("cirava.database.username", "CIRAVA_DB_USERNAME", "cirava_app"))
            val migrationPassword = str("cirava.database.migrationPassword", "CIRAVA_DB_MIGRATION_PASSWORD", dbPassword)
            fun seconds(key: String, envName: String, default: Long) = java.time.Duration.ofSeconds(str(key, envName, default.toString()).toLongOrNull()
                ?: throw ConfigurationException("$key must be a number of seconds"))
            fun list(key: String, envName: String, default: String) = str(key, envName, default).split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val cfg = BackendConfig(
                profile = profile,
                http = Http(
                    host = str("ktor.deployment.host", "CIRAVA_HTTP_HOST", "0.0.0.0"),
                    port = int("ktor.deployment.port", "PORT", 8080),
                    maxBodyBytes = str("cirava.http.maxBodyBytes", "CIRAVA_HTTP_MAX_BODY_BYTES", (256 * 1024).toString()).toLong(),
                    behindTls = bool("cirava.http.behindTls", "CIRAVA_HTTP_BEHIND_TLS", production)
                ),
                database = Database(
                    jdbcUrl = str("cirava.database.jdbcUrl", "CIRAVA_DB_JDBC_URL", "jdbc:postgresql://localhost:5432/cirava"),
                    username = str("cirava.database.username", "CIRAVA_DB_USERNAME", "cirava_app"),
                    password = dbPassword,
                    migrationUsername = migrationUser,
                    migrationPassword = migrationPassword,
                    migrateOnStart = bool("cirava.database.migrateOnStart", "CIRAVA_DB_MIGRATE_ON_START", !production),
                    poolSize = int("cirava.database.poolSize", "CIRAVA_DB_POOL_SIZE", 10)
                ),
                redis = Redis(
                    uri = str("cirava.redis.uri", "CIRAVA_REDIS_URI", "redis://localhost:6379/0"),
                    timeoutSeconds = int("cirava.redis.timeoutSeconds", "CIRAVA_REDIS_TIMEOUT_SECONDS", 2).coerceIn(1, 60)
                ),
                telemetry = Telemetry(
                    serviceName = str("cirava.telemetry.serviceName", "OTEL_SERVICE_NAME", "cirava-backend"),
                    otlpEndpoint = env["OTEL_EXPORTER_OTLP_ENDPOINT"]?.takeIf { it.isNotBlank() } ?: config.propertyOrNull("cirava.telemetry.otlpEndpoint")?.getString()?.takeIf { it.isNotBlank() },
                    exportEnabled = bool("cirava.telemetry.exportEnabled", "CIRAVA_TELEMETRY_EXPORT", profile != Profile.Test)
                ),
                outbox = Outbox(
                    enabled = bool("cirava.outbox.enabled", "CIRAVA_OUTBOX_ENABLED", true),
                    batchSize = int("cirava.outbox.batchSize", "CIRAVA_OUTBOX_BATCH", 50),
                    pollIntervalMillis = str("cirava.outbox.pollIntervalMillis", "CIRAVA_OUTBOX_POLL_MS", "1000").toLong(),
                    maxAttempts = int("cirava.outbox.maxAttempts", "CIRAVA_OUTBOX_MAX_ATTEMPTS", 8),
                    dispatchInline = bool("cirava.outbox.dispatchInline", "CIRAVA_OUTBOX_DISPATCH_INLINE", production),
                    inlineTimeoutMillis = str("cirava.outbox.inlineTimeoutMillis", "CIRAVA_OUTBOX_INLINE_TIMEOUT_MS", "3000").toLong()
                ),
                auth = Auth(
                    pepper = str("cirava.auth.pepper", "CIRAVA_AUTH_PEPPER", if (production) null else DEV_PEPPER),
                    accessTokenTtl = seconds("cirava.auth.accessTokenTtlSeconds", "CIRAVA_AUTH_ACCESS_TTL_SECONDS", 15 * 60),
                    refreshTokenTtl = seconds("cirava.auth.refreshTokenTtlSeconds", "CIRAVA_AUTH_REFRESH_TTL_SECONDS", 30L * 24 * 3600),
                    emailCodeTtl = seconds("cirava.auth.emailCodeTtlSeconds", "CIRAVA_AUTH_EMAIL_CODE_TTL_SECONDS", 10 * 60),
                    emailCodeMaxAttempts = int("cirava.auth.emailCodeMaxAttempts", "CIRAVA_AUTH_EMAIL_CODE_MAX_ATTEMPTS", 5),
                    emailStartsPerClient = int("cirava.auth.emailStartsPerClient", "CIRAVA_AUTH_EMAIL_STARTS_PER_CLIENT", 10),
                    deletionGrace = seconds("cirava.auth.deletionGraceSeconds", "CIRAVA_AUTH_DELETION_GRACE_SECONDS", 7L * 24 * 3600),
                    webAuthn = WebAuthn(
                        rpId = str("cirava.auth.webauthn.rpId", "CIRAVA_WEBAUTHN_RP_ID", "localhost"),
                        rpName = str("cirava.auth.webauthn.rpName", "CIRAVA_WEBAUTHN_RP_NAME", "Cirava"),
                        origins = list("cirava.auth.webauthn.origins", "CIRAVA_WEBAUTHN_ORIGINS", "http://localhost:8080"),
                        androidPackage = str("cirava.auth.webauthn.androidPackage", "CIRAVA_ANDROID_PACKAGE", "com.cirava.app"),
                        androidCertSha256 = list("cirava.auth.webauthn.androidCertSha256", "CIRAVA_ANDROID_CERT_SHA256", "")
                    )
                ),
                push = Push(
                    provider = str("cirava.push.provider", "CIRAVA_PUSH_PROVIDER", "local").lowercase(),
                    fcmServiceAccountJson = env["CIRAVA_FCM_SERVICE_ACCOUNT_JSON"]?.takeIf { it.isNotBlank() }
                        ?: env["CIRAVA_FCM_SERVICE_ACCOUNT_FILE"]?.takeIf { it.isNotBlank() }?.let { path ->
                            runCatching { java.io.File(path).readText() }.getOrElse { throw ConfigurationException("CIRAVA_FCM_SERVICE_ACCOUNT_FILE cannot be read") }
                        }
                ),
                routing = Routing(
                    apiKey = str("cirava.routing.apiKey", "CIRAVA_ROUTES_API_KEY", "").takeIf { it.isNotBlank() },
                    cacheTtl = seconds("cirava.routing.cacheTtlSeconds", "CIRAVA_ROUTES_CACHE_TTL_SECONDS", 180)
                ),
                email = Email(
                    provider = str("cirava.email.provider", "CIRAVA_EMAIL_PROVIDER", "local").lowercase(),
                    apiKey = env["CIRAVA_EMAIL_API_KEY"]?.takeIf { it.isNotBlank() },
                    fromAddress = str("cirava.email.fromAddress", "CIRAVA_EMAIL_FROM_ADDRESS", "").takeIf { it.isNotBlank() },
                    fromName = str("cirava.email.fromName", "CIRAVA_EMAIL_FROM_NAME", "Cirava")
                ),
                location = Location(
                    realtime = str("cirava.location.realtime", "CIRAVA_REALTIME_MODE", "websocket").lowercase(),
                    history = com.cirava.backend.location.LocationService.HistoryPolicy(
                        retention = java.time.Duration.ofDays(int("cirava.location.historyDays", "CIRAVA_LOCATION_HISTORY_DAYS", 1).toLong()),
                        minSpacing = java.time.Duration.ofSeconds(int("cirava.location.historySpacingSeconds", "CIRAVA_LOCATION_HISTORY_SPACING_SECONDS", 300).toLong()),
                        maxPointsPerAccount = int("cirava.location.historyMaxPoints", "CIRAVA_LOCATION_HISTORY_MAX_POINTS", 400).toLong()
                    )
                ),
                assistant = str("cirava.assistant.provider", "CIRAVA_ASSISTANT_PROVIDER", "none").lowercase().let { provider ->
                    Assistant(
                        provider = provider,
                        // Each provider reads only its own key, so a key left from the other one is never sent anywhere.
                        apiKey = env[if (provider == "gemini") "GEMINI_API_KEY" else "ANTHROPIC_API_KEY"]?.takeIf { it.isNotBlank() },
                        model = str("cirava.assistant.model", "CIRAVA_ASSISTANT_MODEL", Assistant.defaultModel(provider))
                    )
                },
                billing = Billing(
                    provider = str("cirava.billing.provider", "CIRAVA_BILLING_PROVIDER", "none").lowercase(),
                    playServiceAccountJson = env["CIRAVA_PLAY_SERVICE_ACCOUNT_JSON"]?.takeIf { it.isNotBlank() }
                        ?: env["CIRAVA_PLAY_SERVICE_ACCOUNT_FILE"]?.takeIf { it.isNotBlank() }?.let { java.io.File(it).readText() },
                    packageName = str("cirava.billing.packageName", "CIRAVA_PLAY_PACKAGE_NAME", "com.cirava.app").takeIf { it.isNotBlank() },
                    enforced = str("cirava.billing.enforced", "CIRAVA_BILLING_ENFORCED", "false").toBoolean(),
                    rtdnSecret = env["CIRAVA_PLAY_RTDN_SECRET"]?.takeIf { it.isNotBlank() }
                ),
                sms = Sms(
                    provider = str("cirava.sms.provider", "CIRAVA_SMS_PROVIDER", "none").lowercase(),
                    accountSid = env["TWILIO_ACCOUNT_SID"]?.takeIf { it.isNotBlank() },
                    authToken = env["TWILIO_AUTH_TOKEN"]?.takeIf { it.isNotBlank() },
                    from = env["TWILIO_FROM"]?.takeIf { it.isNotBlank() }
                ),
                terms = Terms(enforced = str("cirava.terms.enforced", "CIRAVA_TERMS_ENFORCED", "false").toBoolean()),
                ice = com.cirava.backend.calls.CallService.Ice(
                    stunUrls = env["CIRAVA_ICE_STUN_URLS"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
                    turnUrls = env["CIRAVA_TURN_URLS"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
                    turnSecret = env["CIRAVA_TURN_SECRET"]?.takeIf { it.isNotBlank() }
                )
            )
            cfg.validate()
            return cfg
        }
    }

    /** Fail closed: a production or staging process never runs on a development default. */
    private fun validate() {
        if (profile == Profile.Production || profile == Profile.Staging) {
            if (database.password == DEV_DB_PASSWORD) throw ConfigurationException("CIRAVA_DB_PASSWORD is the development default")
            if (!http.behindTls) throw ConfigurationException("CIRAVA_HTTP_BEHIND_TLS must be true: production is HTTPS only")
            if (database.migrateOnStart) throw ConfigurationException("Migrations run as a deliberate step in $profile, not at start")
            if (database.jdbcUrl.contains("localhost")) throw ConfigurationException("Database URL points at localhost in $profile")
            if (auth.pepper == DEV_PEPPER || auth.pepper.length < 32) throw ConfigurationException("CIRAVA_AUTH_PEPPER must be a real secret of at least 32 characters")
            if (auth.webAuthn.rpId == "localhost") throw ConfigurationException("CIRAVA_WEBAUTHN_RP_ID must be the public host in $profile")
            if (auth.webAuthn.origins.any { it.startsWith("http://") }) throw ConfigurationException("WebAuthn origins must be https or android app origins in $profile")
            if (email.provider == "local") throw ConfigurationException("CIRAVA_EMAIL_PROVIDER must be a real provider in $profile")
            if (push.provider == "local") throw ConfigurationException("CIRAVA_PUSH_PROVIDER must be fcm (or none in staging) in $profile")
            if (profile == Profile.Production && push.provider != "fcm") throw ConfigurationException("CIRAVA_PUSH_PROVIDER must be fcm in production")
        }
        when (push.provider) {
            "local", "none" -> Unit
            "fcm" -> if (push.fcmServiceAccountJson == null) throw ConfigurationException("CIRAVA_PUSH_PROVIDER=fcm needs CIRAVA_FCM_SERVICE_ACCOUNT_JSON or CIRAVA_FCM_SERVICE_ACCOUNT_FILE")
            else -> throw ConfigurationException("CIRAVA_PUSH_PROVIDER must be local, none or fcm")
        }
        when (email.provider) {
            "local" -> Unit
            "brevo" -> if (email.apiKey == null || email.fromAddress == null) throw ConfigurationException("CIRAVA_EMAIL_PROVIDER=brevo needs CIRAVA_EMAIL_API_KEY and CIRAVA_EMAIL_FROM_ADDRESS")
            else -> throw ConfigurationException("CIRAVA_EMAIL_PROVIDER must be local or brevo")
        }
        if (ice.turnUrls.isNotEmpty() != (ice.turnSecret != null)) throw ConfigurationException("CIRAVA_TURN_URLS and CIRAVA_TURN_SECRET go together")
        if ((ice.stunUrls + ice.turnUrls).any { !it.startsWith("stun:") && !it.startsWith("turn:") && !it.startsWith("turns:") }) throw ConfigurationException("ICE URLs must be stun:, turn: or turns:")
        when (assistant.provider) {
            "none" -> Unit
            "anthropic" -> if (assistant.apiKey == null) throw ConfigurationException("CIRAVA_ASSISTANT_PROVIDER=anthropic needs ANTHROPIC_API_KEY")
            "gemini" -> {
                if (assistant.apiKey == null) throw ConfigurationException("CIRAVA_ASSISTANT_PROVIDER=gemini needs GEMINI_API_KEY")
                // The model id becomes part of the request path.
                if (!Regex("[a-z0-9][a-z0-9.-]{0,63}").matches(assistant.model)) throw ConfigurationException("CIRAVA_ASSISTANT_MODEL is not a Gemini model id")
            }
            else -> throw ConfigurationException("CIRAVA_ASSISTANT_PROVIDER must be none, anthropic or gemini")
        }
        when (sms.provider) {
            "none" -> Unit
            "twilio" -> {
                if (sms.accountSid == null || sms.authToken == null || sms.from == null) throw ConfigurationException("CIRAVA_SMS_PROVIDER=twilio needs TWILIO_ACCOUNT_SID, TWILIO_AUTH_TOKEN and TWILIO_FROM")
                if (!sms.from.startsWith("+") && !sms.from.startsWith("MG")) throw ConfigurationException("TWILIO_FROM must be a +E.164 number or a Messaging Service SID (MG...)")
            }
            else -> throw ConfigurationException("CIRAVA_SMS_PROVIDER must be none or twilio")
        }
        when (billing.provider) {
            "none" -> if (billing.enforced) throw ConfigurationException("CIRAVA_BILLING_ENFORCED=true needs CIRAVA_BILLING_PROVIDER=play: nobody could buy what the gates require")
            "play" -> {
                if (billing.playServiceAccountJson == null) throw ConfigurationException("CIRAVA_BILLING_PROVIDER=play needs CIRAVA_PLAY_SERVICE_ACCOUNT_JSON or CIRAVA_PLAY_SERVICE_ACCOUNT_FILE")
                if (billing.packageName == null) throw ConfigurationException("CIRAVA_BILLING_PROVIDER=play needs CIRAVA_PLAY_PACKAGE_NAME")
                if ((profile == Profile.Production || profile == Profile.Staging) && (billing.rtdnSecret?.length ?: 0) < 32) throw ConfigurationException("CIRAVA_PLAY_RTDN_SECRET of at least 32 characters is required in $profile")
            }
            else -> throw ConfigurationException("CIRAVA_BILLING_PROVIDER must be none or play")
        }
        require(outbox.inlineTimeoutMillis in 100..30_000) { "inlineTimeoutMillis out of range" }
        require(auth.emailStartsPerClient in 3..100) { "emailStartsPerClient out of range" }
        if ((profile == Profile.Production || profile == Profile.Staging) && auth.emailStartsPerClient > 10) throw ConfigurationException("CIRAVA_AUTH_EMAIL_STARTS_PER_CLIENT above 10 is a developer setting, refused in $profile")
        if (location.realtime != "websocket" && location.realtime != "poll") throw ConfigurationException("CIRAVA_REALTIME_MODE must be websocket or poll")
        require(location.history.retention.toDays() in 1..30 && location.history.minSpacing.seconds in 10..3600 && location.history.maxPointsPerAccount in 10..10_000) { "location history policy out of range" }
        require(http.maxBodyBytes in 1024..(16L * 1024 * 1024)) { "maxBodyBytes out of range" }
        require(outbox.batchSize in 1..1000 && outbox.maxAttempts in 1..50)
        require(auth.emailCodeMaxAttempts in 1..10 && !auth.accessTokenTtl.isNegative && auth.refreshTokenTtl > auth.accessTokenTtl)
        require(auth.webAuthn.rpId.isNotBlank() && auth.webAuthn.origins.isNotEmpty())
    }
}

class ConfigurationException(message: String) : RuntimeException(message)
