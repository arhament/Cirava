package com.cirava.backend.infrastructure

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.opentelemetry.instrumentation.ktor.v3_0.KtorServerTelemetry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The real telemetry wiring, as `Application.module()` builds it when export is on: the SDK, the OTLP
 * exporters and the Ktor server instrumentation, serving one request. Every other backend test runs
 * with `OpenTelemetry.noop()`, which never loads these classes — so a mismatched instrumentation and
 * API (2.31 instrumentation against API 1.67, 2026-10-30) passed the whole suite and only showed when
 * the restore drill started a real backend.
 */
class TelemetryWiringTest {
    @Test
    fun theExportingSdkAndTheKtorInstrumentation_loadAndServeARequest() {
        val (otel, closer) = Telemetry.open(BackendConfig.Telemetry("cirava-telemetry-test", "http://127.0.0.1:4317", exportEnabled = true))
        try {
            testApplication {
                application {
                    install(KtorServerTelemetry) { setOpenTelemetry(otel) }
                    routing { get("/ping") { call.respondText("pong") } }
                }
                val r = client.get("/ping")
                assertEquals(HttpStatusCode.OK, r.status)
                assertEquals("pong", r.bodyAsText())
            }
        } finally {
            closer.close()
        }
    }
}
