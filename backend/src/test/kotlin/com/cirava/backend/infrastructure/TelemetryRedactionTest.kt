package com.cirava.backend.infrastructure

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** What the HTTP instrumentation records is not what leaves the process: identifying attributes are stripped at export. */
class TelemetryRedactionTest {

    private class Capture : SpanExporter {
        val spans = mutableListOf<SpanData>()
        override fun export(spans: Collection<SpanData>): CompletableResultCode { this.spans += spans; return CompletableResultCode.ofSuccess() }
        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    @Test
    fun `query strings, client addresses and user agents never reach the exporter`() {
        val capture = Capture()
        val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(RedactingSpanExporter(capture))).build()
        provider.get("test").spanBuilder("GET /v1/meta").setSpanKind(SpanKind.SERVER)
            .setAttribute("http.request.method", "GET")
            .setAttribute("http.route", "/v1/meta")
            .setAttribute("http.response.status_code", 200L)
            .setAttribute("url.path", "/v1/meta")
            .setAttribute("url.query", "token=should-never-be-stored")
            .setAttribute("client.address", "192.0.2.44")
            .setAttribute("client.port", 51234L)
            .setAttribute("user_agent.original", "Cirava/1.0 (Xiaomi)")
            .startSpan().end()
        provider.shutdown()

        val exported = capture.spans.single()
        assertEquals("GET /v1/meta", exported.name)
        val attrs = exported.attributes
        assertEquals("GET", attrs.get(AttributeKey.stringKey("http.request.method")))
        assertEquals("/v1/meta", attrs.get(AttributeKey.stringKey("http.route")))
        assertEquals(200L, attrs.get(AttributeKey.longKey("http.response.status_code")))
        assertEquals("/v1/meta", attrs.get(AttributeKey.stringKey("url.path")))
        for (key in Telemetry.REDACTED_SPAN_ATTRIBUTES) {
            assertNull(attrs.asMap().keys.firstOrNull { it.key == key }, "$key must be stripped")
        }
        assertEquals(4, attrs.size())
    }
}
