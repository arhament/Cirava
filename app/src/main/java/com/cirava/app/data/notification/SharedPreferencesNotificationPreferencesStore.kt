package com.cirava.app.data.notification

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.cirava.app.domain.notification.NotificationPreferences
import com.cirava.app.domain.notification.NotificationPreferencesStore
import com.cirava.app.domain.notification.QuietPeriod
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.DayOfWeek
import java.time.LocalTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Notification preferences in plain app-private SharedPreferences — the same standing
 * as the onboarding flag: settings, not secrets. Encoded by [NotificationPreferencesCodec]
 * so the layout is one tested place; anything unreadable falls back to the defaults
 * rather than to a half-applied state.
 */
@Singleton
class SharedPreferencesNotificationPreferencesStore @Inject constructor(
    @ApplicationContext context: Context
) : NotificationPreferencesStore {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val state = MutableStateFlow(NotificationPreferencesCodec.decode(prefs.getString(KEY, null)))
    override val preferences: StateFlow<NotificationPreferences> = state.asStateFlow()

    override fun update(transform: (NotificationPreferences) -> NotificationPreferences) {
        val next = transform(state.value)
        prefs.edit { putString(KEY, NotificationPreferencesCodec.encode(next)) }
        state.value = next
    }

    private companion object {
        const val PREFS = "notifications"
        const val KEY = "preferences.v1"
    }
}

/**
 * `v2|circle|location|safety|quietEnabled|days|start|end` — versioned, human-readable,
 * strictly parsed. A `v1` record (no safety switch) still decodes, with the switch at
 * its default; any other deviation decodes to the defaults.
 */
object NotificationPreferencesCodec {
    private const val VERSION = "v2"
    private const val LEGACY_VERSION = "v1"

    fun encode(p: NotificationPreferences): String = listOf(
        VERSION,
        p.circleEnabled.toString(),
        p.locationEnabled.toString(),
        p.safetyEnabled.toString(),
        p.quiet.enabled.toString(),
        p.quiet.days.sortedBy { it.value }.joinToString(",") { it.value.toString() },
        p.quiet.start.toString(),
        p.quiet.end.toString()
    ).joinToString("|")

    fun decode(raw: String?): NotificationPreferences {
        if (raw == null) return NotificationPreferences.Default
        val split = raw.split("|")
        // Upgrade a v1 record in place: insert the safety switch at its default.
        val parts = when {
            split.size == 7 && split[0] == LEGACY_VERSION -> listOf(VERSION, split[1], split[2], "true") + split.drop(3)
            split.size == 8 && split[0] == VERSION -> split
            else -> return NotificationPreferences.Default
        }
        return runCatching {
            val days = parts[5].split(",").filter { it.isNotBlank() }.map { DayOfWeek.of(it.toInt()) }.toSet()
            NotificationPreferences(
                circleEnabled = parts[1].toBooleanStrict(),
                locationEnabled = parts[2].toBooleanStrict(),
                safetyEnabled = parts[3].toBooleanStrict(),
                quiet = QuietPeriod(
                    enabled = parts[4].toBooleanStrict(),
                    days = days,
                    start = LocalTime.parse(parts[6]),
                    end = LocalTime.parse(parts[7])
                )
            )
        }.getOrDefault(NotificationPreferences.Default)
    }
}
