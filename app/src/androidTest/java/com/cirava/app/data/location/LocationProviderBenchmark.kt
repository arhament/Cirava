package com.cirava.app.data.location

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.domain.location.LocationEvent
import com.cirava.app.domain.location.SamplingPlan
import com.cirava.app.domain.location.SamplingQuality
import com.cirava.app.domain.location.TimestampPolicy
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * The provider benchmark of docs/adr/0037: both data sources, the same plan, the same
 * window, on the same device, recorded as numbers only — first-fix latency, update
 * count and intervals, accuracy distribution, stale gaps, sources, mocked flags,
 * events. Never a coordinate. The scenario (permission, services, Play availability)
 * is whatever `adb` set before the run; the report records what it found. Runs only
 * when asked (`-e benchmark true`), never with the suite.
 */
class LocationProviderBenchmark {
    private val args = InstrumentationRegistry.getArguments()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val windowSeconds = (args.getString("benchmarkSeconds") ?: "60").toLong()
    private val label = args.getString("benchmarkLabel") ?: "unlabelled"

    private data class Run(val provider: String, val status: String, val playUsable: Boolean, val firstFixMs: Long?, val samples: Int, val intervalsMs: List<Long>,
                           val accuracies: List<Float>, val sources: Map<String, Int>, val mocked: Int, val events: Map<String, Int>, val lastKnownAgeMs: Long?, val skewFlags: Int)

    private fun report(r: Run): String {
        fun p(xs: List<Long>, q: Double) = if (xs.isEmpty()) null else xs.sorted()[((xs.size - 1) * q).toInt()]
        fun pf(xs: List<Float>, q: Double) = if (xs.isEmpty()) null else xs.sorted()[((xs.size - 1) * q).toInt()]
        val stale = r.intervalsMs.count { it > 15_000 }
        return "provider=${r.provider} label=$label window=${windowSeconds}s status=${r.status} playUsable=${r.playUsable} firstFixMs=${r.firstFixMs} samples=${r.samples} " +
            "intervalMs(p50/p90/max)=${p(r.intervalsMs, .5)}/${p(r.intervalsMs, .9)}/${r.intervalsMs.maxOrNull()} staleGaps(>15s)=$stale " +
            "accuracyM(p50/p90/max)=${pf(r.accuracies, .5)}/${pf(r.accuracies, .9)}/${r.accuracies.maxOrNull()} sources=${r.sources} mocked=${r.mocked} skew=${r.skewFlags} events=${r.events} lastKnownAgeMs=${r.lastKnownAgeMs}"
    }

    private fun run(provider: String, source: com.cirava.app.domain.location.LocationDataSource): Run = runBlocking {
        val clock = Clock.systemUTC()
        val status = source.systemStatus()
        val lastKnown = source.lastKnown()
        val lastKnownAge = lastKnown?.let { java.time.Duration.between(it.capturedAt, clock.instant()).toMillis() }
        val plan = SamplingPlan(SamplingQuality.BalancedPower, 5.seconds, 2.seconds, kotlin.time.Duration.ZERO)
        val start = System.nanoTime()
        var firstFix: Long? = null
        var lastAt: Long? = null
        val intervals = ArrayList<Long>(); val accuracies = ArrayList<Float>()
        val sources = HashMap<String, Int>(); val events = HashMap<String, Int>()
        var samples = 0; var mocked = 0; var skew = 0
        withTimeoutOrNull(windowSeconds * 1000) {
            source.updates(plan).takeWhile { true }.collect { e ->
                when (e) {
                    is LocationEvent.Sample -> {
                        val now = System.nanoTime()
                        if (firstFix == null) firstFix = (now - start) / 1_000_000
                        lastAt?.let { intervals += (now - it) / 1_000_000 }
                        lastAt = now
                        samples++
                        e.sample.accuracyMeters?.let { accuracies += it }
                        sources.merge(e.sample.source.name, 1, Int::plus)
                        if (e.sample.mocked) mocked++
                        if (e.sample.clockSkewSuspected) skew++
                    }
                    else -> events.merge(e::class.simpleName ?: "?", 1, Int::plus)
                }
            }
        }
        Run(provider, "${status.permission}/services=${status.servicesEnabled}/powerSave=${status.powerSaveMode}", FusedLocationDataSource.playServicesUsable(context),
            firstFix, samples, intervals, accuracies, sources, mocked, events, lastKnownAge, skew)
    }

    @Test
    fun bothProviders() {
        assumeTrue("run with -e benchmark true", args.getString("benchmark") == "true")
        // Without a visible activity the app is "in the background" and Android 10+ hands it no fixes at all
        // (verified on the Xiaomi: sixty seconds, both providers, zero samples). The benchmark measures a
        // foreground app, which is what foreground sharing and a location foreground service both are.
        val scenario = androidx.test.core.app.ActivityScenario.launch(com.cirava.app.MainActivity::class.java)
        try { measure() } finally { scenario.close() }
    }

    private fun measure() {
        val clock = Clock.systemUTC()
        val platform = AndroidLocationDataSource(context, clock, TimestampPolicy.InitialDefaults)
        val fused = FusedLocationDataSource(context, clock, TimestampPolicy.InitialDefaults)
        val lines = listOf(report(run("fused", fused)), report(run("platform", platform)))
        lines.forEach { Log.i("CiravaBench", it) }
        File(context.filesDir, "benchmark-$label.txt").writeText(lines.joinToString("\n") + "\n")
    }
}
