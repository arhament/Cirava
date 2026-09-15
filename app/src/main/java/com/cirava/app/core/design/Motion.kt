package com.cirava.app.core.design

import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * Motion tokens. In Cirava motion exists to explain a state change or a spatial
 * relationship. It is never decoration, and it never delays comprehension of a
 * safety-relevant state.
 */
object CiravaMotion {
    /** State flips that must feel immediate: toggles, selection, badge changes. */
    const val INSTANT_MILLIS = 100

    /** The default for most transitions: content swaps, banner enter/exit. */
    const val STANDARD_MILLIS = 200

    /** Larger spatial moves: sheets, full-surface transitions. */
    const val EXPRESSIVE_MILLIS = 300
}

/**
 * True when the user has reduced or disabled animations at the OS level.
 *
 * Callers should degrade to an opacity change or no animation rather than simply running
 * the same animation faster — the setting expresses a sensitivity, not impatience.
 * Cirava honours this everywhere, including safety surfaces.
 */
@Composable
fun rememberReducedMotionEnabled(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        val scale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
        scale == 0f
    }
}

/** Returns [durationMillis], or 0 when the user has asked for reduced motion. */
@Composable
fun motionDuration(durationMillis: Int): Int =
    if (rememberReducedMotionEnabled()) 0 else durationMillis
