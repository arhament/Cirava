package com.cirava.app.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// Cirava's own palette: a deep lagoon teal for primary actions, a warm coral kept for
// the moments that ask for attention (asking for help), and warm paper surfaces in
// light / near-black ink with a teal cast in dark. Chosen so the brand never reads as
// a status: teal is not "success" green, coral is not "danger" red.
val Lagoon = Color(0xFF0E6B66)
val LagoonLight = Color(0xFF7FD6CC)
val Coral = Color(0xFFA8442A)
val CoralLight = Color(0xFFFFB4A1)
val Slate = Color(0xFF44525A)
val SlateLight = Color(0xFFB9C8D0)
val Paper = Color(0xFFFBF8F4)
val Ink = Color(0xFF121615)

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