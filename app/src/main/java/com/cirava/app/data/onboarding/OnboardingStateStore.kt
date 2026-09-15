package com.cirava.app.data.onboarding

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether this installation has been through onboarding.
 *
 * Plain SharedPreferences is appropriate here and would not be for anything in
 * `data/identity`: this is a single non-sensitive boolean about UI progress, not a
 * credential. It is excluded from backup with everything else, so a reinstall starts
 * onboarding again — the intended behaviour.
 */
@Singleton
class OnboardingStateStore @Inject constructor(
    @ApplicationContext context: Context
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var completed: Boolean
        get() = prefs.getBoolean(KEY_COMPLETED, false)
        set(value) = prefs.edit { putBoolean(KEY_COMPLETED, value) }

    private companion object {
        const val PREFS = "onboarding"
        const val KEY_COMPLETED = "completed"
    }
}
