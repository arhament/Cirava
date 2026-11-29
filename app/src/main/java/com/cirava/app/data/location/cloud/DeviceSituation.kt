package com.cirava.app.data.location.cloud

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.content.edit
import com.cirava.app.domain.driving.DrivingRepository
import com.cirava.app.domain.driving.DrivingSessionState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.cloud.BatteryBand
import com.cirava.app.domain.location.cloud.UploadSituation
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.app.domain.safety.SafetySessionState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The person's own sharing choices (docs/adr/0038 §10, §90; docs/adr/0054): whether they share at all, how
 * precisely, and whether collection may keep going when the app is not in front. Settings, not secrets; nothing
 * here is a grant — grants live on the server.
 *
 * Kept **per account** and kept across sign-out, restarts and reboots: a person who opted in stays opted in, a
 * person who paused stays paused. A different account on the same phone starts at [SharingDecision.NotConfigured].
 * Never decided means nothing is sent: publishing never starts because the app launched.
 */
enum class SharingDecision {
    /** Never chosen on this phone for this account. Nothing is sent; the person is asked. */
    NotConfigured,
    /** Opted in: publishing runs whenever the server holds a grant and Android allows location. */
    Enabled,
    /** Deliberately off (paused, declined, or Stop in the notification). Only the person turns it back on. */
    Paused
}

interface LocationSharingSettings {
    data class Settings(val decision: SharingDecision, val precision: LocationPrecision, val continuous: Boolean) {
        val enabled: Boolean get() = decision == SharingDecision.Enabled
        companion object { val Private = Settings(decision = SharingDecision.NotConfigured, precision = LocationPrecision.Precise, continuous = false) }
    }
    /** The bound account's choices; [Settings.Private] while nobody is bound. */
    val settings: StateFlow<Settings>
    /** Which account's choices [settings] shows and [update] writes. Null (signed out) shows Private and writes nothing. */
    fun bind(account: AccountId?)
    fun update(transform: (Settings) -> Settings)
    /** Account deletion: this account's choices are forgotten, so it would start undecided. */
    fun forget(account: AccountId)
}

/** The few keys [KeyedSharingSettings] needs; SharedPreferences on a phone, a map in a test. */
interface SharingKeyStore {
    fun getString(key: String): String?
    fun getBoolean(key: String): Boolean?
    fun write(values: Map<String, Any?>)
}

/**
 * One implementation of the rules, over any [SharingKeyStore]. Keys are `<account>.decision`, `<account>.precision`,
 * `<account>.continuous`. The old phone-wide keys (`enabled`, `precision`, `continuous`, before 2026-11-28) move once,
 * to the first account bound after the update: on → Enabled, off → Paused (it was off; an update switches nobody on),
 * never written → nothing to move.
 */
open class KeyedSharingSettings(private val store: SharingKeyStore) : LocationSharingSettings {
    private var account: AccountId? = null
    private val mutable = MutableStateFlow(LocationSharingSettings.Settings.Private)
    override val settings: StateFlow<LocationSharingSettings.Settings> = mutable.asStateFlow()

    @Synchronized
    override fun bind(account: AccountId?) {
        this.account = account
        if (account != null) migrateLegacy(account)
        mutable.value = if (account == null) LocationSharingSettings.Settings.Private else read(account)
    }

    @Synchronized
    override fun update(transform: (LocationSharingSettings.Settings) -> LocationSharingSettings.Settings) {
        val a = account ?: return
        val next = transform(mutable.value)
        store.write(mapOf("${a.value}.decision" to next.decision.name, "${a.value}.precision" to next.precision.name, "${a.value}.continuous" to next.continuous))
        mutable.value = next
    }

    @Synchronized
    override fun forget(account: AccountId) {
        store.write(mapOf("${account.value}.decision" to null, "${account.value}.precision" to null, "${account.value}.continuous" to null))
        if (this.account == account) mutable.value = LocationSharingSettings.Settings.Private
    }

    private fun read(a: AccountId) = LocationSharingSettings.Settings(
        decision = store.getString("${a.value}.decision")?.let { runCatching { SharingDecision.valueOf(it) }.getOrNull() } ?: SharingDecision.NotConfigured,
        precision = if (store.getString("${a.value}.precision") == LocationPrecision.Approximate.name) LocationPrecision.Approximate else LocationPrecision.Precise,
        continuous = store.getBoolean("${a.value}.continuous") ?: false
    )

    private fun migrateLegacy(a: AccountId) {
        val legacy = store.getBoolean(LEGACY_ENABLED) ?: return
        if (store.getString("${a.value}.decision") == null) {
            store.write(mapOf(
                "${a.value}.decision" to (if (legacy) SharingDecision.Enabled else SharingDecision.Paused).name,
                "${a.value}.precision" to (store.getString(LEGACY_PRECISION) ?: LocationPrecision.Precise.name),
                "${a.value}.continuous" to (legacy && (store.getBoolean(LEGACY_CONTINUOUS) ?: false))
            ))
        }
        store.write(mapOf(LEGACY_ENABLED to null, LEGACY_PRECISION to null, LEGACY_CONTINUOUS to null))
    }

    companion object {
        const val LEGACY_ENABLED = "enabled"
        const val LEGACY_PRECISION = "precision"
        const val LEGACY_CONTINUOUS = "continuous"
    }
}

@Singleton
class PrefsLocationSharingSettings @Inject constructor(@ApplicationContext context: Context) :
    KeyedSharingSettings(PrefsSharingKeyStore(context.getSharedPreferences("cirava.location.sharing", Context.MODE_PRIVATE)))

private class PrefsSharingKeyStore(private val prefs: SharedPreferences) : SharingKeyStore {
    override fun getString(key: String): String? = if (prefs.contains(key)) runCatching { prefs.getString(key, null) }.getOrNull() else null
    override fun getBoolean(key: String): Boolean? = if (prefs.contains(key)) runCatching { prefs.getBoolean(key, false) }.getOrNull() else null
    // commit, not apply: a choice is on disk before the process can die (a pause must survive a kill).
    override fun write(values: Map<String, Any?>) = prefs.edit(commit = true) {
        values.forEach { (k, v) -> when (v) { null -> remove(k); is Boolean -> putBoolean(k, v); else -> putString(k, v.toString()) } }
    }
}

/** For tests and previews: the same rules, in memory. */
class MemorySharingKeyStore : SharingKeyStore {
    val values = mutableMapOf<String, Any>()
    override fun getString(key: String) = values[key] as? String
    override fun getBoolean(key: String) = values[key] as? Boolean
    override fun write(values: Map<String, Any?>) { values.forEach { (k, v) -> if (v == null) this.values.remove(k) else this.values[k] = v } }
}

/** For tests and previews: per-account rules in memory, bound to [account] from the start when given. */
class MemorySharingSettings(val store: MemorySharingKeyStore = MemorySharingKeyStore(), account: AccountId? = null) : KeyedSharingSettings(store) {
    init { if (account != null) bind(account) }
}

/**
 * The per-device publish sequence, kept across process restarts (found on two phones, 2026-11-28). The server keeps a
 * cursor per account and device and treats a sequence at or below it as a retry of something already stored: it
 * answers "accepted" and stores nothing. A counter that started again at 1 after a restart, an update or a reboot
 * therefore had its first points silently dropped while the phone said it was sharing.
 */
interface PublishSequenceStore {
    /** The next sequence for [account] on this phone: always greater than any handed out before. */
    fun next(account: AccountId): Long
}

/** For tests: 1, 2, 3… per account, for as long as the object lives (one "install"). */
class MemoryPublishSequenceStore : PublishSequenceStore {
    private val last = mutableMapOf<String, Long>()
    @Synchronized override fun next(account: AccountId): Long = ((last[account.value] ?: 0L) + 1).also { last[account.value] = it }
}

/**
 * On the phone. The first sequence after this change starts at the current epoch second, so it is above any cursor the
 * server kept from the in-memory counter of earlier versions (those counted from 1); after that it only goes up, also
 * if the clock is set back.
 */
@Singleton
class PrefsPublishSequenceStore @Inject constructor(@ApplicationContext context: Context) : PublishSequenceStore {
    private val prefs: SharedPreferences = context.getSharedPreferences("cirava.location.sequence", Context.MODE_PRIVATE)
    @Synchronized override fun next(account: AccountId): Long {
        val next = maxOf(prefs.getLong(account.value, 0L) + 1, System.currentTimeMillis() / 1000)
        prefs.edit(commit = true) { putLong(account.value, next) }
        return next
    }
}

/** The coarse facts the upload and power policies read; never uploaded on their own (docs/adr/0041 §59). */
interface DeviceSituationSource {
    val networkAvailable: StateFlow<Boolean>
    fun battery(): BatteryBand
    /** The exact level, 0–100, sent with each position for the people who may see it (2026-11-29). Null when unknown. */
    fun batteryPercent(): Int? = null
    fun charging(): Boolean? = null
    fun powerSave(): Boolean
    fun situation(account: AccountId, precision: LocationPrecision, foreground: Boolean): Flow<UploadSituation>
}

@Singleton
class AndroidDeviceSituationSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val safety: SafetyRepository,
    private val driving: DrivingRepository,
    private val foreground: AppForegroundState
) : DeviceSituationSource {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val batteryManager = context.getSystemService(BatteryManager::class.java)
    private val network = MutableStateFlow(hasInternet())
    override val networkAvailable: StateFlow<Boolean> = network.asStateFlow()

    init {
        runCatching {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) { network.value = true }
                override fun onLost(n: Network) { network.value = hasInternet() }
                override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) { network.value = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
            })
        }
    }

    private fun hasInternet(): Boolean = connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } ?: false

    override fun batteryPercent(): Int? = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
    override fun charging(): Boolean? = runCatching { batteryManager.isCharging }.getOrNull()

    override fun battery(): BatteryBand {
        val level = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return when {
            level <= 0 -> BatteryBand.Unknown
            batteryManager.isCharging -> BatteryBand.Normal
            level <= 10 -> BatteryBand.Critical
            level <= 20 -> BatteryBand.Low
            else -> BatteryBand.Normal
        }
    }

    override fun powerSave(): Boolean = power.isPowerSaveMode

    override fun situation(account: AccountId, precision: LocationPrecision, foreground: Boolean): Flow<UploadSituation> =
        combine(network, safety.observeSessions().map { s -> s.any { it.subject == account && it.state == SafetySessionState.Active } },
            driving.record.map { r -> r.sessions.any { it.subject == account && it.state == DrivingSessionState.Active } }, this.foreground.isForeground) { net, safe, drive, fg ->
            UploadSituation(precision, powerSave(), battery(), safe, drive, fg, net)
        }
}
