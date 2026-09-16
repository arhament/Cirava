package com.cirava.app.core.design.component

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

/**
 * Blocks screenshots and screen recording while a sensitive surface is visible —
 * authentication, and the map, whose canvas shows where a person and their saved
 * places are. Cheap, and it removes an easy channel for a code, a recovery hint or a
 * home address to leak.
 */
@Composable
fun SecureWindow() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}
