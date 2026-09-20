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
 * The person's own switches for sharing (docs/adr/0038 §10, §90): whether they share
 * at all, how precisely, and whether collection may keep going when the app is not in
 * front. Settings, not secrets; nothing here is a grant — grants live on the server.
 * Off by default: publishing never starts because the app launched.
 */
interface LocationSharingSettings {
    data class Settings(val enabled: Boolean, val precision: LocationPrecision, val continuous: Boolean) {
        companion object { val Private = Settings(enabled = false, precision = LocationPrecision.Precise, continuous = false) }
    }
    val settings: StateFlow<Settings>
    fun update(transform: (Settings) -> Settings)
    /** Sign-out and deletion: the switches go back to off, so a next sign-in starts private. */
    fun reset() = update { Settings.Private }
}

@Singleton
class PrefsLocationSharingSettings @Inject constructor(@ApplicationContext context: Context) : LocationSharingSettings {
    private val prefs: SharedPreferences = context.getSharedPreferences("cirava.location.sharing", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(read())
    override val settings: StateFlow<LocationSharingSettings.Settings> = mutable.asStateFlow()

    private fun read() = LocationSharingSettings.Settings(
        enabled = prefs.getBoolean("enabled", false),
        precision = if (prefs.getString("precision", "Precise") == "Approximate") LocationPrecision.Approximate else LocationPrecision.Precise,
        continuous = prefs.getBoolean("continuous", false)
    )

    override fun update(transform: (LocationSharingSettings.Settings) -> LocationSharingSettings.Settings) {
        val next = transform(mutable.value)
        prefs.edit { putBoolean("enabled", next.enabled); putString("precision", next.precision.name); putBoolean("continuous", next.continuous) }
        mutable.value = next
    }
}

/** For tests and previews: the same switches, in memory. */
class MemorySharingSettings : LocationSharingSettings {
    private val mutable = MutableStateFlow(LocationSharingSettings.Settings.Private)
    override val settings: StateFlow<LocationSharingSettings.Settings> = mutable.asStateFlow()
    override fun update(transform: (LocationSharingSettings.Settings) -> LocationSharingSettings.Settings) { mutable.value = transform(mutable.value) }
}

/** The coarse facts the upload and power policies read; never uploaded on their own (docs/adr/0041 §59). */
interface DeviceSituationSource {
    val networkAvailable: StateFlow<Boolean>
    fun battery(): BatteryBand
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
