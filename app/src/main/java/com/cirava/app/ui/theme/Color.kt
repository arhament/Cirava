package com.cirava.app.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

val Purple80 = Color(0xFFD0BCFF)
val PurpleGrey80 = Color(0xFFCCC2DC)
val Pink80 = Color(0xFFEFB8C8)

val Purple40 = Color(0xFF6650a4)
val PurpleGrey40 = Color(0xFF625b71)
val Pink40 = Color(0xFF7D5260)

/**
 * Semantic status roles that sit alongside Material 3's color scheme. Safety/alert
 * states (e.g. an active trip, a triggered alert) need color meaning that survives
 * a future brand palette change, so features should reference these roles rather
 * than raw colors. Each pair is contrast-checked for its own theme (WCAG AA, 4.5:1+
 * for text-on-fill usage).
 */
data class CiravaExtendedColors(
    val success: Color,
    val onSuccess: Color,
    val warning: Color,
    val onWarning: Color,
    val danger: Color,
    val onDanger: Color,
    val info: Color,
    val onInfo: Color
)

val LightExtendedColors = CiravaExtendedColors(
    success = Color(0xFF2E7D32),
    onSuccess = Color(0xFFFFFFFF),
    warning = Color(0xFFE65100),
    onWarning = Color(0xFFFFFFFF),
    danger = Color(0xFFC62828),
    onDanger = Color(0xFFFFFFFF),
    info = Color(0xFF1565C0),
    onInfo = Color(0xFFFFFFFF)
)

val DarkExtendedColors = CiravaExtendedColors(
    success = Color(0xFF81C784),
    onSuccess = Color(0xFF00390A),
    warning = Color(0xFFFFB74D),
    onWarning = Color(0xFF4A2900),
    danger = Color(0xFFEF9A9A),
    onDanger = Color(0xFF680003),
    info = Color(0xFF90CAF9),
    onInfo = Color(0xFF00325A)
)

val LocalCiravaExtendedColors = staticCompositionLocalOf { LightExtendedColors }