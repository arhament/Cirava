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
 * than raw colors.
 *
 * These roles are deliberately NOT derived from Material You dynamic color: a
 * danger state must never shift hue because of someone's wallpaper.
 *
 * Contrast ratios below were computed against each role's paired on-color (WCAG 2.1
 * relative luminance). All meet AA for normal text (>= 4.5:1), so each role is safe
 * both as a fill behind its on-color and as a foreground on the theme surface.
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
    success = Color(0xFF2E7D32), // 5.13:1 vs white
    onSuccess = Color(0xFFFFFFFF),
    warning = Color(0xFFB23C00), // 5.93:1 vs white
    onWarning = Color(0xFFFFFFFF),
    danger = Color(0xFFC62828), // 5.62:1 vs white
    onDanger = Color(0xFFFFFFFF),
    info = Color(0xFF1565C0), // 5.75:1 vs white
    onInfo = Color(0xFFFFFFFF)
)

val DarkExtendedColors = CiravaExtendedColors(
    success = Color(0xFF81C784), // 8.51:1 vs dark surface
    onSuccess = Color(0xFF00390A),
    warning = Color(0xFFFFB74D), // 9.89:1 vs dark surface
    onWarning = Color(0xFF4A2900),
    danger = Color(0xFFEF9A9A), // 7.95:1 vs dark surface
    onDanger = Color(0xFF680003),
    info = Color(0xFF90CAF9), // 9.78:1 vs dark surface
    onInfo = Color(0xFF00325A)
)

val LocalCiravaExtendedColors = staticCompositionLocalOf { LightExtendedColors }