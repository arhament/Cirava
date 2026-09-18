package com.cirava.backend.infrastructure

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.DelegatingSpanData
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.time.Duration

/**
 * OpenTelemetry for the backend (docs/adr/0032): traces and metrics over OTLP/gRPC to
 * whatever collector the environment names, nothing when export is off (tests).
 * Attribute policy: request ids, routes, status codes, durations and counts — never
 * an account id, an email, a token, a body, a coordinate or a client address. The
 * HTTP instrumentation records a few of those by default; [RedactingSpanExporter]
 * strips them before anything leaves the process.
 */
object Telemetry {
    fun open(config: BackendConfig.Telemetry): Pair<OpenTelemetry, AutoCloseable> {
        if (!config.exportEnabled) return OpenTelemetry.noop() to AutoCloseable { }
        val endpoint = config.otlpEndpoint ?: "http://localhost:4317"
        val resource = Resource.getDefault().merge(
            Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), config.serviceName))
        )
        val spans = RedactingSpanExporter(OtlpGrpcSpanExporter.builder().setEndpoint(endpoint).setTimeout(Duration.ofSeconds(5)).build())
        val metrics = OtlpGrpcMetricExporter.builder().setEndpoint(endpoint).setTimeout(Duration.ofSeconds(5)).build()
        val tracer = SdkTracerProvider.builder().setResource(resource).addSpanProcessor(BatchSpanProcessor.builder(spans).build()).build()
        val meter = SdkMeterProvider.builder().setResource(resource)
            .registerMetricReader(PeriodicMetricReader.builder(metrics).setInterval(Duration.ofSeconds(30)).build()).build()
        val sdk = OpenTelemetrySdk.builder().setTracerProvider(tracer).setMeterProvider(meter).build()
        return sdk to AutoCloseable { sdk.close() }
    }

    /**
     * Span attributes that identify or fingerprint a person, or could carry a secret,
     * and therefore never reach a trace store: the query string (a token pasted into a
     * URL), the client address and port, and the user agent.
     */
    val REDACTED_SPAN_ATTRIBUTES: Set<String> = setOf(
        "url.query", "url.full", "client.address", "client.port", "user_agent.original", "network.peer.address", "network.peer.port"
    )
}

/** Drops [Telemetry.REDACTED_SPAN_ATTRIBUTES] from every span before the delegate exports it. */
class RedactingSpanExporter(private val delegate: SpanExporter) : SpanExporter {
    override fun export(spans: Collection<SpanData>): CompletableResultCode = delegate.export(spans.map { Redacted(it) })
    override fun flush(): CompletableResultCode = delegate.flush()
    override fun shutdown(): CompletableResultCode = delegate.shutdown()

    private class Redacted(delegate: SpanData) : DelegatingSpanData(delegate) {
        private val filtered: Attributes = super.getAttributes().let { original ->
            val b = Attributes.builder()
            original.forEach { key, value ->
                if (key.key !in Telemetry.REDACTED_SPAN_ATTRIBUTES) {
                    @Suppress("UNCHECKED_CAST")
                    b.put(key as AttributeKey<Any>, value)
                }
            }
            b.build()
        }
        override fun getAttributes(): Attributes = filtered
    }
}
