package com.cirava.app.data.location.cloud

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.BuildConfig
import com.cirava.app.core.security.Secret
import com.cirava.app.data.circle.BackendCircleCommands
import com.cirava.app.data.circle.CachedCircleRepository
import com.cirava.app.data.circle.CircleCacheStore
import com.cirava.app.data.circle.CircleSync
import com.cirava.app.data.circle.KtorCircleApi
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.BackendIdentityRepository
import com.cirava.app.data.identity.DeviceDescriptorProvider
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SecureCredentialStore
import com.cirava.app.data.identity.StoredSession
import com.cirava.app.data.location.AndroidLocationDataSource
import com.cirava.app.data.location.DeviceLocationRepository
import com.cirava.app.data.location.FusedLocationDataSource
import com.cirava.app.data.location.LocationProviderSelector
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.InvitationLink
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.EnginePhase
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.SamplingPolicy
import com.cirava.app.domain.location.TimestampPolicy
import com.cirava.app.domain.location.cloud.BatteryBand
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.cloud.UploadSituation
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.DeviceDescriptor
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.FileInputStream
import java.time.Clock
import java.util.Optional

/**
 * The battery measurement's instrument (Phase 17 acceptance gate 3) — a measurement harness, not a
 * regression test. Every case is skipped unless the run supplies `-e holdMinutes N`, so the ordinary
 * instrumented suite is untouched and its pass count does not move.
 *
 * ### Why this lives inside the app's process
 *
 * A probe script that resets `batterystats`, starts an instrumentation run and reads the counters
 * afterwards measures the setup too: for continuous sharing that is two sign-ins, a circle, an
 * invitation, a confirmation and a grant, all of it HTTP, all of it attributed to this uid. Over a
 * twelve-minute window that is not a rounding error. So the reset happens *here*, after the
 * condition is established and immediately before the hold, through `UiAutomation`'s shell, which
 * instrumentation has and the app does not. The window is then exactly the condition.
 *
 * ### What the number is
 *
 * The per-uid estimate from `dumpsys batterystats`: Android's own power model applied to this uid's
 * measured CPU, sensor (GPS) and radio time. Two things follow, and both matter.
 *
 *  - It is **modelled**, not an observed battery-level delta. The phone is on USB power for adb, so
 *    its level cannot fall; `dumpsys battery unplug` only makes the framework accumulate as though it
 *    had. A percent-per-hour figure needs the phone physically unplugged for long enough that a whole
 *    percent is small against the change, and that needs a person. This never reports one.
 *  - It is **per-uid, and it includes the display**. `batterystats` charges screen energy to whichever
 *    uid is in front, so a foreground condition's headline number is mostly the screen:
 *    `UID u0a403: 45.9 ( screen=45.9 (12m) cpu=0.0668 (3s) )` is twelve minutes of display and three
 *    seconds of this app. The report therefore splits total, screen and the app's own cost, and only
 *    the last of those compares a foreground condition with a backgrounded one.
 *
 * The screen is left on for every condition deliberately: turning it off takes wireless debugging
 * with it on this MIUI device, which loses the run. Doze and app standby are therefore in none of
 * these measurements, so the overnight cost of continuous sharing is not what is measured here — it
 * is bounded below by it.
 */
class BatteryHoldTest {
    private val baseUrl = BuildConfig.BACKEND_BASE_URL.trim()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val http = KtorIdentityApi.defaultClient()
    private val clock = Clock.systemUTC()
    private val foreground = AppForegroundState().apply { set(true) }

    private val holdMinutes: Int =
        InstrumentationRegistry.getArguments().getString("holdMinutes")?.trim()?.toIntOrNull() ?: 0

    private fun shell(command: String): String {
        val fd = instrumentation.uiAutomation.executeShellCommand(command)
        return FileInputStream(fd.fileDescriptor).use { it.readBytes().decodeToString() }
    }

    private fun report(line: String) = Log.i(TAG, line)

    /** The level `dumpsys battery` reports right now, or -1 when it will not say. */
    private fun level(): Int =
        Regex("level: (\\d+)").find(shell("dumpsys battery"))?.groupValues?.get(1)?.toIntOrNull() ?: -1

    private fun screenOn(): Boolean = shell("dumpsys deviceidle get screen").trim() == "true"

    /**
     * Holds for [holdMinutes] with the counters zeroed, then reports this uid's modelled cost.
     *
     * [check] runs at the end, inside the measured process, so a condition cannot report a number
     * for something that quietly stopped halfway: an engine that lost its fixes would otherwise
     * look like excellent battery behaviour.
     */
    private suspend fun hold(label: String, features: String, check: () -> String) {
        val uid = context.packageManager.getApplicationInfo(context.packageName, 0).uid
        val tag = "u0a${uid - 10_000}"

        shell("dumpsys battery unplug")
        shell("dumpsys batterystats --reset")
        val startLevel = level()
        val startScreen = screenOn()
        val startedAt = System.currentTimeMillis()
        // The probe watches for this. Wireless debugging on this phone drops transports, so the run
        // is detached and its result read back from the log — which means "no output yet" has to be
        // distinguishable from "never started", and this line is what distinguishes them.
        report("---- begin $label ----")

        delay(holdMinutes * 60_000L)

        val elapsedSeconds = (System.currentTimeMillis() - startedAt) / 1000
        val stats = shell("dumpsys batterystats")
        val endLevel = level()
        val endScreen = screenOn()
        val stillRunning = check()
        shell("dumpsys battery reset")

        val uidLine = stats.lineSequence().firstOrNull { it.trim().startsWith("UID $tag:") }?.trim()
        val mah = uidLine?.let { Regex("UID \\S+: ([0-9.]+)").find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
        val network = shell("cmd -w wifi status").lineSequence().firstOrNull()?.trim().orEmpty()

        report("---- $label ----")
        report("uid                      $tag")
        report("duration                 ${elapsedSeconds / 60} min ${elapsedSeconds % 60} s")
        report("battery level start/end  $startLevel% / $endLevel%  (on USB power: a level that did not fall proves nothing)")
        report("screen on start/end      $startScreen / $endScreen")
        report("network                  $network")
        report("major active features    $features")
        report("state at the end         $stillRunning")
        // Split out the display, which `batterystats` charges to whichever uid is in front. Without
        // this the headline number for any screen-on condition is the screen, and a foreground
        // condition cannot be compared with a backgrounded one at all.
        val screen = uidLine?.let { Regex("screen=([0-9.]+)").find(it)?.groupValues?.get(1)?.toDoubleOrNull() } ?: 0.0
        // Summed from the component terms, never `total - screen`. `batterystats` prints the total to
        // three significant figures, so on `UID …: 46.0 ( screen=45.9 … cpu=0.0678 … gnss=0.0896 … )`
        // the subtraction yields 0.1 where the components give 0.164 — a 40% error on exactly the
        // number this gate exists to report. `cpu:fg` and friends are dropped: they are a breakdown
        // of `cpu`, and adding them would count that work twice.
        val own = uidLine?.let { line ->
            Regex("(?<![\\w:])([a-z_]+)=([0-9.]+)").findAll(line)
                .filter { it.groupValues[1] != "screen" }
                .sumOf { it.groupValues[2].toDoubleOrNull() ?: 0.0 }
        }
        fun perHour(v: Double) = String.format("%.3f", v * 3600.0 / elapsedSeconds)

        report("modelled uid cost        ${mah?.toString() ?: "below the per-uid reporting cut-off"} mAh")
        report("  of which display       ${if (screen > 0) "$screen mAh (${perHour(screen)} mAh/h)" else "none attributed"}")
        report("  the app's own cost     ${own?.let { "$it mAh (${perHour(it)} mAh/h)" } ?: "n/a"}   <-- the comparable number")
        report("modelled per hour        ${mah?.let { perHour(it) } ?: "n/a"} mAh/h  (total, display included)")
        report("batterystats uid line    ${uidLine ?: "(this uid is not in the estimate block)"}")
        report("---- end $label ----")
    }

    /** True when Cirava's own activity is the one the platform says is resumed. */
    private fun appIsResumed(): Boolean =
        shell("dumpsys activity activities").lineSequence()
            .any { it.contains("topResumedActivity") && it.contains("com.cirava.app/.MainActivity") }

    /**
     * Brings the app up, and waits for the platform to agree that it is resumed.
     *
     * Deliberately **not** `ActivityScenario.launch`. That call waits on
     * `Instrumentation.waitForIdleSync` as well as on the lifecycle, and on this phone it never
     * returned: the run sat well past `TestRunner: started:` with the launcher still on top, never
     * reaching its own first log line — while `am start -W -n com.cirava.app/.MainActivity` brought
     * the same activity up cold in 3.8 seconds and a screenshot showed it rendering normally. This
     * gate needs the app visible, not lifecycle control over it, so it asks the platform the way the
     * shell does and then checks what it got.
     */
    private suspend fun launchApp() {
        // Through the **shell**, not `context.startActivity`. An activity started by the
        // instrumentation process is subject to Android's background-activity-launch rules and this
        // phone refuses it silently — the assertion below fired every time, while the identical
        // `am start -W` from a shell brought the activity up cold in 3.8 seconds. `UiAutomation`'s
        // shell has the privileges the shell has, so the gate asks for the launch the way that works.
        shell("am start -W -n ${context.packageName}/com.cirava.app.MainActivity")
        val resumed = withTimeoutOrNull(60_000) { while (!appIsResumed()) delay(500); true }
        assertTrue("the app has to be the resumed activity, or none of this measures Cirava", resumed == true)
    }

    /** Sends the app behind the launcher, for the one condition that is about the background. */
    private fun sendToBackground() { shell("input keyevent KEYCODE_HOME") }

    // ---- the conditions ---------------------------------------------------------------------------

    /**
     * Condition B: the app is in front and asking the platform for nothing. The floor the other
     * conditions are measured against — a Compose app's own cost, with no collection and no upload.
     */
    @Test
    fun b_appInForegroundWithNoCollection(): Unit = runBlocking {
        assumeTrue(SKIP, holdMinutes > 0)
        launchApp()
        hold("B  app in the foreground, nothing collected", "Compose UI only") {
            if (appIsResumed()) "app still resumed" else "APP LEFT THE FOREGROUND -- condition broken"
        }
    }

    /**
     * Condition C: `ForegroundUse` collection — the plan behind every Cirava surface that shows your
     * own position, navigation and an active trip included. `SamplingPolicy` gives foreground use and
     * continuous sharing the same plan, so this is the navigation and trip cadence as well; there is
     * no separate navigation collection mode to measure.
     */
    @Test
    fun c_foregroundCollectionTheMapAndNavigationCadence(): Unit = runBlocking {
        assumeTrue(SKIP, holdMinutes > 0)
        val selector = LocationProviderSelector(context, FusedLocationDataSource(context, clock, TimestampPolicy.InitialDefaults), AndroidLocationDataSource(context, clock, TimestampPolicy.InitialDefaults))
        assumeTrue("precise or approximate location permission is needed", selector.systemStatus().permission != LocationPermissionStatus.NotGranted)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = DeviceLocationRepository(selector, SamplingPolicy.InitialDefaults, scope)
        launchApp()
        try {
            engine.requestMode("battery-hold", CollectionMode.ForegroundUse)
            assertTrue(
                "a first fix has to arrive, or this measures an engine that is not collecting",
                withTimeoutOrNull(120_000) { engine.state.first { it.phase == EnginePhase.Running && it.latest != null }; true } == true
            )
            hold("C  foreground collection (map, navigation, trip)", "ForegroundUse collection at the production sampling plan") {
                val s = engine.state.value
                "phase=${s.phase} hasFix=${s.latest != null} mode=${s.mode}"
            }
        } finally {
            engine.requestMode("battery-hold", CollectionMode.Idle)
        }
    }

    /**
     * Condition D, the one the phase's battery claim rests on: real continuous sharing, end to end
     * and in the background. The real foreground service, the production sampling plan chosen by
     * `LocationCloudService` rather than one set by this test, real fixes from this phone's provider,
     * real uploads to the LAN backend over HTTP, and the activity classifier running on every
     * published sample — classification has no path of its own to measure, because
     * `LocationCloudService.send` calls it inline on a sample the upload already held.
     */
    @Test
    fun d_continuousSharingWithUploadAndClassification(): Unit = runBlocking {
        assumeTrue(SKIP, holdMinutes > 0)
        assumeTrue("CIRAVA_BACKEND_BASE_URL is not configured on this build", baseUrl.isNotEmpty())
        com.cirava.app.testing.RequireMailSink.orFail(http, baseUrl)
        val selector = LocationProviderSelector(context, FusedLocationDataSource(context, clock, TimestampPolicy.InitialDefaults), AndroidLocationDataSource(context, clock, TimestampPolicy.InitialDefaults))
        assumeTrue("precise or approximate location permission is needed", selector.systemStatus().permission != LocationPermissionStatus.NotGranted)

        launchApp()
        run {
            val sharer = Client("sharer")
            val watcher = Client("watcher")
            val sharerId = sharer.signIn()
            val watcherId = watcher.signIn()

            val circle = (sharer.commands.create(sharerId, "Battery", CircleKind.Permanent) as CircleOutcome.Ok).value
            val link = InvitationLink.build((sharer.commands.createInvitationLink(sharerId, circle.id) as CircleOutcome.Ok).value.token)
            assertTrue(watcher.commands.join(watcherId, InvitationLink.parse(link)!!) is CircleOutcome.Ok)
            assertTrue(sharer.sync.refresh())
            assertTrue(sharer.commands.confirm(sharerId, circle.id, watcherId) is CircleOutcome.Ok)
            sharer.sync.refresh()

            // Sharing on, and a grant, so the phone actually publishes rather than idling at Revoked.
            sharer.cloud.start() // binds the settings to the sharer, signed in (docs/adr/0054)
            sharer.settings.update { it.copy(decision = SharingDecision.Enabled, continuous = true) }
            val grant = sharer.api { sharer.locationApi.grant(it, circle.id.value, CreateLocationGrantRequest(watcherId.value)) }
            assertEquals("Granted", grant.state)
            assertTrue(sharer.cloud.refreshVisibility())
            withTimeout(120_000) { sharer.cloud.publicationState.first { it is LocationPublicationState.Sharing } }
            assertTrue("the real service is up, or this is not continuous sharing", sharer.service.running.value)

            // Out of sight: the service is what keeps collection alive, and that is the thing measured.
            sendToBackground()
            foreground.set(false)

            hold(
                "D  continuous sharing, app in the background",
                "location foreground service, GPS at the continuous plan, HTTP publish, activity classification"
            ) {
                val publication = sharer.cloud.publicationState.value
                val activity = sharer.cloud.activity.value
                "service=${sharer.service.running.value} publication=$publication activity=${activity?.kind}/${activity?.certainty}"
            }

            sharer.cloud.stopSharing()
            listOf(sharer, watcher).forEach { it.identity.signOut() }
        }
    }

    // ---- the client stack, as LocationCloudDeviceTest builds it, with the real service ------------

    private class MemoryCredentials : SecureCredentialStore {
        private var value: StoredSession? = null
        override suspend fun read() = value
        override suspend fun write(stored: StoredSession) { value = stored }
        override suspend fun clear() { value = null }
    }
    private class MemoryCircleCache : CircleCacheStore { private var bytes: ByteArray? = null; override fun read() = bytes; override fun write(bytes: ByteArray) { this.bytes = bytes }; override fun clear() { bytes = null } }
    private class MemoryLocationCache : RemoteLocationCacheStore { private var bytes: ByteArray? = null; override fun read() = bytes; override fun write(bytes: ByteArray) { this.bytes = bytes }; override fun clear() { bytes = null } }
    private class Online : DeviceSituationSource {
        override val networkAvailable: StateFlow<Boolean> = MutableStateFlow(true)
        override fun battery() = BatteryBand.Normal
        override fun powerSave() = false
        override fun situation(account: AccountId, precision: LocationPrecision, foreground: Boolean): Flow<UploadSituation> = flowOf(UploadSituation(precision, false, BatteryBand.Normal, false, false, true, true))
    }

    private inner class Client(val name: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val email = "battery-$name-${System.currentTimeMillis()}@example.com"
        val identity = BackendIdentityRepository(
            MemoryCredentials(), clock, scope, Optional.of(KtorIdentityApi(baseUrl)),
            object : DeviceDescriptorProvider { override fun describe(deviceId: String) = DeviceDescriptor(deviceId, "Xiaomi ($name)", "android", "test") }
        )
        val circleApi = KtorCircleApi(baseUrl)
        val circles = CachedCircleRepository(MemoryCircleCache(), scope)
        val commands = BackendCircleCommands(circleApi, identity, circles, clock)
        val sync = CircleSync(identity, circles, Optional.of(circleApi), identity, foreground, clock, scope)
        val locationApi = KtorRemoteLocationApi(baseUrl)
        val remote = RemoteLocationRepository(MemoryLocationCache(), clock, scope)
        val settings = MemorySharingSettings()
        val selector = LocationProviderSelector(context, FusedLocationDataSource(context, clock, TimestampPolicy.InitialDefaults), AndroidLocationDataSource(context, clock, TimestampPolicy.InitialDefaults))
        val engine = DeviceLocationRepository(selector, SamplingPolicy.InitialDefaults, scope)

        /** The real launcher: this gate is worthless against a service that never started. */
        val service = ContinuousSharingController(AndroidForegroundServiceLauncher(context), foreground)
        val cloud = LocationCloudService(identity, identity, Optional.of(locationApi), engine, circles, settings, Online(), foreground, remote, service, BackendEndpoint(baseUrl), clock, scope)

        suspend fun signIn(): AccountId {
            val started = identity.startEmailSignIn(email)
            assertTrue(started.toString(), started is AuthAttemptState.AwaitingCode)
            assertEquals(AuthAttemptState.Idle, identity.verifyEmailCode(lastCode(email)))
            return (identity.sessionState.value as SessionState.Authenticated).session.accountId
        }

        suspend fun <T> api(call: suspend (Secret) -> ApiResult<T>): T = (identity.withAccess(call) as AccountOutcome.Ok).value
    }

    private suspend fun lastCode(email: String): String {
        val body = http.get("$baseUrl/v1/_local/mail?to=$email").bodyAsText()
        val text = Json.parseToJsonElement(body).jsonArray.last().jsonObject["text"]!!.jsonPrimitive.content
        return Regex("code is (\\d{6})").find(text)!!.groupValues[1]
    }

    private companion object {
        const val TAG = "CiravaBatteryHold"
        const val SKIP = "a measurement, not a regression test: pass -e holdMinutes N to run it"
    }
}
