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
    val outbox: Outbox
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

    data class Redis(val uri: String)

    data class Telemetry(val serviceName: String, val otlpEndpoint: String?, val exportEnabled: Boolean)

    data class Outbox(val enabled: Boolean, val batchSize: Int, val pollIntervalMillis: Long, val maxAttempts: Int)

    val isProduction: Boolean get() = profile == Profile.Production

    companion object {
        private const val DEV_DB_PASSWORD = "cirava-local-only"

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
                redis = Redis(uri = str("cirava.redis.uri", "CIRAVA_REDIS_URI", "redis://localhost:6379/0")),
                telemetry = Telemetry(
                    serviceName = str("cirava.telemetry.serviceName", "OTEL_SERVICE_NAME", "cirava-backend"),
                    otlpEndpoint = env["OTEL_EXPORTER_OTLP_ENDPOINT"]?.takeIf { it.isNotBlank() } ?: config.propertyOrNull("cirava.telemetry.otlpEndpoint")?.getString()?.takeIf { it.isNotBlank() },
                    exportEnabled = bool("cirava.telemetry.exportEnabled", "CIRAVA_TELEMETRY_EXPORT", profile != Profile.Test)
                ),
                outbox = Outbox(
                    enabled = bool("cirava.outbox.enabled", "CIRAVA_OUTBOX_ENABLED", true),
                    batchSize = int("cirava.outbox.batchSize", "CIRAVA_OUTBOX_BATCH", 50),
                    pollIntervalMillis = str("cirava.outbox.pollIntervalMillis", "CIRAVA_OUTBOX_POLL_MS", "1000").toLong(),
                    maxAttempts = int("cirava.outbox.maxAttempts", "CIRAVA_OUTBOX_MAX_ATTEMPTS", 8)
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
        }
        require(http.maxBodyBytes in 1024..(16L * 1024 * 1024)) { "maxBodyBytes out of range" }
        require(outbox.batchSize in 1..1000 && outbox.maxAttempts in 1..50)
    }
}

class ConfigurationException(message: String) : RuntimeException(message)
