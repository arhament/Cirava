package com.cirava.app.domain.location

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Local, in-memory measurements of how the engine actually behaves: inter-update
 * intervals and capture-to-receive latency. Holds no coordinates, no identifiers,
 * and dies with the process.
 *
 * This is the evidence the freshness thresholds and the sampling table are waiting
 * for. Until it has been read on real devices in real conditions, both stay labelled
 * INITIAL DEFAULTS.
 */
class LocationTelemetry(private val window: Int = 200) {

    data class Snapshot(
        val sampleCount: Int,
        val lastInterval: Duration?,
        val medianInterval: Duration?,
        val maxInterval: Duration?,
        val medianLatency: Duration?,
        val maxLatency: Duration?
    ) {
        companion object {
            val Empty = Snapshot(0, null, null, null, null, null)
        }
    }

    init {
        require(window > 0) { "window must be positive" }
    }

    private var count = 0
    private var previousCapturedAtMillis: Long? = null
    private val intervalsMillis = ArrayDeque<Long>()
    private val latenciesMillis = ArrayDeque<Long>()

    @Synchronized
    fun record(sample: LocationSample) {
        count += 1
        val captured = sample.capturedAt.toEpochMilli()
        previousCapturedAtMillis?.let { prev ->
            // A re-delivered or out-of-order fix is not an interval; skip rather than record a negative.
            val delta = captured - prev
            if (delta >= 0) push(intervalsMillis, delta)
        }
        previousCapturedAtMillis = captured
        push(latenciesMillis, sample.transitLatency.inWholeMilliseconds)
    }

    @Synchronized
    fun reset() {
        count = 0
        previousCapturedAtMillis = null
        intervalsMillis.clear()
        latenciesMillis.clear()
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(
        sampleCount = count,
        lastInterval = intervalsMillis.lastOrNull()?.milliseconds,
        medianInterval = median(intervalsMillis)?.milliseconds,
        maxInterval = intervalsMillis.maxOrNull()?.milliseconds,
        medianLatency = median(latenciesMillis)?.milliseconds,
        maxLatency = latenciesMillis.maxOrNull()?.milliseconds
    )

    private fun push(deque: ArrayDeque<Long>, value: Long) {
        deque.addLast(value)
        while (deque.size > window) deque.removeFirst()
    }

    private fun median(values: Collection<Long>): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }
}
