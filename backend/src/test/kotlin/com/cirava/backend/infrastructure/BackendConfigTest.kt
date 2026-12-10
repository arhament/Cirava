package com.cirava.backend.infrastructure

import io.ktor.server.config.MapApplicationConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Configuration resolves from file then environment, and a production profile fails closed on any development default. */
class BackendConfigTest {
    private val yaml = MapApplicationConfig(
        "ktor.deployment.port" to "8080",
        "cirava.database.jdbcUrl" to "jdbc:postgresql://localhost:5432/cirava",
        "cirava.database.migrationUsername" to "cirava_migrator",
        "cirava.telemetry.otlpEndpoint" to "http://localhost:4317"
    )
    private val productionEnv = mapOf(
        "CIRAVA_PROFILE" to "production",
        "CIRAVA_DB_JDBC_URL" to "jdbc:postgresql://db.internal:5432/cirava",
        "CIRAVA_DB_PASSWORD" to "s3cret-from-the-secret-manager",
        "CIRAVA_DB_MIGRATION_PASSWORD" to "another-secret",
        "CIRAVA_REDIS_URI" to "rediss://cache.internal:6379/0",
        "CIRAVA_HTTP_BEHIND_TLS" to "true",
        "CIRAVA_DB_MIGRATE_ON_START" to "false",
        "CIRAVA_AUTH_PEPPER" to "a-real-pepper-from-the-secret-manager-0123456789",
        "CIRAVA_WEBAUTHN_RP_ID" to "api.cirava.example",
        "CIRAVA_WEBAUTHN_ORIGINS" to "https://api.cirava.example, android:apk-key-hash:abc123",
        "CIRAVA_ANDROID_CERT_SHA256" to "AA:BB",
        "CIRAVA_EMAIL_PROVIDER" to "brevo",
        "CIRAVA_EMAIL_API_KEY" to "xkeysib-not-a-real-key",
        "CIRAVA_EMAIL_FROM_ADDRESS" to "hello@cirava.example",
        "CIRAVA_PUSH_PROVIDER" to "fcm",
        "CIRAVA_FCM_SERVICE_ACCOUNT_JSON" to """{"type":"service_account","project_id":"cirava-test","private_key":"-----BEGIN PRIVATE KEY-----
MIIB
-----END PRIVATE KEY-----
","client_email":"fcm@cirava-test.iam.gserviceaccount.com","token_uri":"https://oauth2.googleapis.com/token"}"""
    )

    @Test
    fun `local defaults need no environment`() {
        val c = BackendConfig.from(yaml, env = emptyMap())
        assertEquals(BackendConfig.Profile.Local, c.profile)
        assertEquals(8080, c.http.port)
        assertFalse(c.http.behindTls)
        assertEquals("cirava_app", c.database.username)
        assertEquals("cirava_migrator", c.database.migrationUsername)
        assertTrue(c.database.migrateOnStart)
        assertEquals("redis://localhost:6379/0", c.redis.uri)
        assertTrue(c.telemetry.exportEnabled)
        assertEquals("http://localhost:4317", c.telemetry.otlpEndpoint)
        assertTrue(c.outbox.enabled)
    }

    @Test
    fun `the environment overrides the file`() {
        val c = BackendConfig.from(yaml, env = mapOf("PORT" to "9090", "CIRAVA_DB_JDBC_URL" to "jdbc:postgresql://192.0.2.10:5432/cirava", "CIRAVA_PROFILE" to "test"))
        assertEquals(9090, c.http.port)
        assertEquals("jdbc:postgresql://192.0.2.10:5432/cirava", c.database.jdbcUrl)
        assertEquals(BackendConfig.Profile.Test, c.profile)
        assertFalse(c.telemetry.exportEnabled, "tests never export telemetry unless asked")
    }

    @Test
    fun `the Redis timeout is 2 seconds unless a slow host raises it`() {
        assertEquals(2, BackendConfig.from(yaml, env = emptyMap()).redis.timeoutSeconds)
        assertEquals(15, BackendConfig.from(yaml, env = mapOf("CIRAVA_REDIS_TIMEOUT_SECONDS" to "15")).redis.timeoutSeconds)
        assertEquals(60, BackendConfig.from(yaml, env = mapOf("CIRAVA_REDIS_TIMEOUT_SECONDS" to "600")).redis.timeoutSeconds)
    }

    @Test
    fun `a complete production environment resolves`() {
        val c = BackendConfig.from(yaml, env = productionEnv)
        assertTrue(c.isProduction)
        assertTrue(c.http.behindTls)
        assertFalse(c.database.migrateOnStart)
        assertEquals("s3cret-from-the-secret-manager", c.database.password)
        assertEquals("another-secret", c.database.migrationPassword)
        assertEquals(listOf("https://api.cirava.example", "android:apk-key-hash:abc123"), c.auth.webAuthn.origins)
        assertEquals(listOf("AA:BB"), c.auth.webAuthn.androidCertSha256)
    }

    @Test
    fun `production refuses development identity settings`() {
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv - "CIRAVA_AUTH_PEPPER") }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_AUTH_PEPPER" to "cirava-local-only-pepper")) }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_AUTH_PEPPER" to "short")) }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv - "CIRAVA_WEBAUTHN_RP_ID") }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_WEBAUTHN_ORIGINS" to "http://api.cirava.example")) }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv - "CIRAVA_EMAIL_PROVIDER") }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_AUTH_EMAIL_STARTS_PER_CLIENT" to "40")) }
        assertEquals(40, BackendConfig.from(yaml, env = mapOf("CIRAVA_AUTH_EMAIL_STARTS_PER_CLIENT" to "40")).auth.emailStartsPerClient, "a developer backend may raise it")
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv - "CIRAVA_EMAIL_API_KEY") }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv - "CIRAVA_EMAIL_FROM_ADDRESS") }
        // Locally all of those are defaults, and none is a secret worth protecting.
        val local = BackendConfig.from(yaml, env = emptyMap())
        assertEquals("localhost", local.auth.webAuthn.rpId)
        assertEquals("local", local.email.provider)
    }

    @Test
    fun `push must be real in production, may be absent in staging, is local otherwise`() {
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv - "CIRAVA_PUSH_PROVIDER") }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_PUSH_PROVIDER" to "none")) }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv - "CIRAVA_FCM_SERVICE_ACCOUNT_JSON") }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = mapOf("CIRAVA_PUSH_PROVIDER" to "apns")) }
        val staging = BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_PROFILE" to "staging") + ("CIRAVA_PUSH_PROVIDER" to "none") - "CIRAVA_FCM_SERVICE_ACCOUNT_JSON")
        assertEquals("none", staging.push.provider)
        assertTrue(staging.outbox.dispatchInline, "hosted profiles dispatch inline by default (docs/adr/0036)")
        val local = BackendConfig.from(yaml, env = emptyMap())
        assertEquals("local", local.push.provider)
        assertFalse(local.outbox.dispatchInline)
    }

    @Test
    fun `production refuses a missing or development database password`() {
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv - "CIRAVA_DB_PASSWORD") }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_DB_PASSWORD" to "cirava-local-only")) }
    }

    @Test
    fun `production refuses plain HTTP, migrations at start and a localhost database`() {
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_HTTP_BEHIND_TLS" to "false")) }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_DB_MIGRATE_ON_START" to "true")) }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv - "CIRAVA_DB_JDBC_URL") }
        // Staging is held to the same rules.
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = productionEnv + ("CIRAVA_PROFILE" to "staging") - "CIRAVA_DB_PASSWORD") }
    }

    @Test
    fun `the assistant is off by default and each provider reads only its own key`() {
        assertEquals("none", BackendConfig.from(yaml, env = emptyMap()).assistant.provider)

        val gemini = BackendConfig.from(yaml, env = mapOf("CIRAVA_ASSISTANT_PROVIDER" to "gemini", "GEMINI_API_KEY" to "gemini-test-key", "ANTHROPIC_API_KEY" to "anthropic-test-key"))
        assertEquals("gemini", gemini.assistant.provider)
        assertEquals("gemini-test-key", gemini.assistant.apiKey)
        assertEquals(BackendConfig.Assistant.DEFAULT_GEMINI_MODEL, gemini.assistant.model)
        assertFalse(gemini.toString().contains("gemini-test-key"))

        val anthropic = BackendConfig.from(yaml, env = mapOf("CIRAVA_ASSISTANT_PROVIDER" to "anthropic", "GEMINI_API_KEY" to "gemini-test-key", "ANTHROPIC_API_KEY" to "anthropic-test-key"))
        assertEquals("anthropic-test-key", anthropic.assistant.apiKey)
        assertEquals(BackendConfig.Assistant.DEFAULT_MODEL, anthropic.assistant.model)

        val chosen = BackendConfig.from(yaml, env = mapOf("CIRAVA_ASSISTANT_PROVIDER" to "Gemini", "GEMINI_API_KEY" to "k", "CIRAVA_ASSISTANT_MODEL" to "gemini-3.8-flash"))
        assertEquals("gemini-3.8-flash", chosen.assistant.model)

        // A Gemini provider without its own key is refused, even with the other provider's key present.
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = mapOf("CIRAVA_ASSISTANT_PROVIDER" to "gemini", "ANTHROPIC_API_KEY" to "anthropic-test-key")) }
        // The model id is part of the request path, so anything that is not a plain id is refused.
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = mapOf("CIRAVA_ASSISTANT_PROVIDER" to "gemini", "GEMINI_API_KEY" to "k", "CIRAVA_ASSISTANT_MODEL" to "../files?x=1")) }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = mapOf("CIRAVA_ASSISTANT_PROVIDER" to "openai")) }
    }

    @Test
    fun `malformed values are refused rather than defaulted`() {
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = mapOf("CIRAVA_PROFILE" to "prod-ish")) }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = mapOf("PORT" to "eighty")) }
        assertThrows<ConfigurationException> { BackendConfig.from(yaml, env = mapOf("CIRAVA_OUTBOX_ENABLED" to "yes")) }
        assertThrows<IllegalArgumentException> { BackendConfig.from(yaml, env = mapOf("CIRAVA_HTTP_MAX_BODY_BYTES" to "1")) }
    }

    @Test
    fun `a configuration dump never contains a secret`() {
        val c = BackendConfig.from(yaml, env = productionEnv)
        val dump = c.toString()
        assertFalse(dump.contains("s3cret-from-the-secret-manager"), dump)
        assertFalse(dump.contains("another-secret"), dump)
        assertFalse(dump.contains("a-real-pepper"), dump)
        assertFalse(dump.contains("xkeysib"), dump)
        assertFalse(dump.contains("PRIVATE KEY"), dump)
        assertTrue(dump.contains("<redacted>"))
    }
}
