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
 * `v4|circle|location|safety|driving|messaging|quietEnabled|days|start|end` — versioned,
 * human-readable, strictly parsed. Older records (`v1` without the safety switch, `v2`
 * without the driving switch, `v3` without the messaging switch) still decode with the
 * missing switches at their defaults; any other deviation decodes to the defaults.
 */
object NotificationPreferencesCodec {
    private const val VERSION = "v4"

    fun encode(p: NotificationPreferences): String = listOf(
        VERSION,
        p.circleEnabled.toString(),
        p.locationEnabled.toString(),
        p.safetyEnabled.toString(),
        p.drivingEnabled.toString(),
        p.messagingEnabled.toString(),
        p.quiet.enabled.toString(),
        p.quiet.days.sortedBy { it.value }.joinToString(",") { it.value.toString() },
        p.quiet.start.toString(),
        p.quiet.end.toString()
    ).joinToString("|")

    fun decode(raw: String?): NotificationPreferences {
        if (raw == null) return NotificationPreferences.Default
        val split = raw.split("|")
        // Upgrade older records in place: insert the missing switches at their defaults.
        val parts = when {
            split.size == 7 && split[0] == "v1" -> listOf(VERSION, split[1], split[2], "true", "true", "true") + split.drop(3)
            split.size == 8 && split[0] == "v2" -> listOf(VERSION, split[1], split[2], split[3], "true", "true") + split.drop(4)
            split.size == 9 && split[0] == "v3" -> listOf(VERSION, split[1], split[2], split[3], split[4], "true") + split.drop(5)
            split.size == 10 && split[0] == VERSION -> split
            else -> return NotificationPreferences.Default
        }
        return runCatching {
            val days = parts[7].split(",").filter { it.isNotBlank() }.map { DayOfWeek.of(it.toInt()) }.toSet()
            NotificationPreferences(
                circleEnabled = parts[1].toBooleanStrict(),
                locationEnabled = parts[2].toBooleanStrict(),
                safetyEnabled = parts[3].toBooleanStrict(),
                drivingEnabled = parts[4].toBooleanStrict(),
                messagingEnabled = parts[5].toBooleanStrict(),
                quiet = QuietPeriod(
                    enabled = parts[6].toBooleanStrict(),
                    days = days,
                    start = LocalTime.parse(parts[8]),
                    end = LocalTime.parse(parts[9])
                )
            )
        }.getOrDefault(NotificationPreferences.Default)
    }
}
