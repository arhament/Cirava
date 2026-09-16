package com.cirava.app.data.safety

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.safety.SafetyPreferences
import com.cirava.app.domain.safety.SafetyPreferencesStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Duration
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Safety defaults in plain app-private SharedPreferences: a circle id and a duration
 * are settings, not secrets. Encoded by [SafetyPreferencesCodec]; anything unreadable
 * falls back to the defaults.
 */
@Singleton
class SharedPreferencesSafetyPreferencesStore @Inject constructor(
    @ApplicationContext context: Context
) : SafetyPreferencesStore {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val state = MutableStateFlow(SafetyPreferencesCodec.decode(prefs.getString(KEY, null)))
    override val preferences: StateFlow<SafetyPreferences> = state.asStateFlow()

    override fun update(transform: (SafetyPreferences) -> SafetyPreferences) {
        val next = transform(state.value)
        prefs.edit { putString(KEY, SafetyPreferencesCodec.encode(next)) }
        state.value = next
    }

    private companion object {
        const val PREFS = "safety"
        const val KEY = "preferences.v1"
    }
}

/** `v1|audienceCircleIdOrEmpty|durationMinutes` — versioned, strictly parsed; any deviation decodes to the defaults. */
object SafetyPreferencesCodec {
    private const val VERSION = "v1"

    fun encode(p: SafetyPreferences): String = listOf(
        VERSION,
        p.defaultAudience?.value ?: "",
        p.defaultDuration.toMinutes().toString()
    ).joinToString("|")

    fun decode(raw: String?): SafetyPreferences {
        if (raw == null) return SafetyPreferences.Default
        val parts = raw.split("|")
        if (parts.size != 3 || parts[0] != VERSION) return SafetyPreferences.Default
        return runCatching {
            SafetyPreferences(
                defaultAudience = parts[1].takeIf { it.isNotBlank() }?.let(::CircleId),
                defaultDuration = Duration.ofMinutes(parts[2].toLong())
            )
        }.getOrDefault(SafetyPreferences.Default)
    }
}
