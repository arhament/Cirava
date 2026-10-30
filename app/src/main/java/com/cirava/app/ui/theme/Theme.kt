package com.cirava.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.cirava.app.core.design.CiravaShapes

// background/surface are stated explicitly rather than inherited so they can be kept
// identical to @color/cirava_window_background (values/ and values-night/). The window
// background paints before Compose does; if the two drift, launches flash the wrong color.
// Internal, not private, so ThemeContrastTest checks the schemes that ship, not a copy.
internal val CiravaDarkColorScheme = darkColorScheme(
    primary = LagoonLight,
    onPrimary = Color(0xFF003733),
    primaryContainer = Color(0xFF00504B),
    onPrimaryContainer = Color(0xFF9EF2E7),
    secondary = SlateLight,
    onSecondary = Color(0xFF23323A),
    secondaryContainer = Color(0xFF2E3D45),
    onSecondaryContainer = Color(0xFFD5E4EC),
    tertiary = CoralLight,
    onTertiary = Color(0xFF5F1606),
    tertiaryContainer = Color(0xFF7E2B16),
    onTertiaryContainer = Color(0xFFFFDBD1),
    background = Ink,
    onBackground = Color(0xFFE0E3E1),
    surface = Ink,
    onSurface = Color(0xFFE0E3E1),
    surfaceVariant = Color(0xFF3F4947),
    onSurfaceVariant = Color(0xFFC0C8C5),
    surfaceContainerLowest = Color(0xFF0D1110),
    surfaceContainerLow = Color(0xFF1A1E1D),
    surfaceContainer = Color(0xFF1E2221),
    surfaceContainerHigh = Color(0xFF282D2B),
    surfaceContainerHighest = Color(0xFF333836),
    outline = Color(0xFF8A9390),
    outlineVariant = Color(0xFF3F4947)
)

internal val CiravaLightColorScheme = lightColorScheme(
    primary = Lagoon,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFC8EEE8),
    onPrimaryContainer = Color(0xFF00201D),
    secondary = Slate,
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDCE6EC),
    onSecondaryContainer = Color(0xFF16232A),
    tertiary = Coral,
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFDBD1),
    onTertiaryContainer = Color(0xFF3B0900),
    background = Paper,
    onBackground = Color(0xFF1B1D1C),
    surface = Paper,
    onSurface = Color(0xFF1B1D1C),
    surfaceVariant = Color(0xFFE1E5E3),
    onSurfaceVariant = Color(0xFF424947),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF6F2ED),
    surfaceContainer = Color(0xFFF0EBE5),
    surfaceContainerHigh = Color(0xFFEAE5DF),
    surfaceContainerHighest = Color(0xFFE4DFD9),
    outline = Color(0xFF727977),
    outlineVariant = Color(0xFFC2C8C6)
)

@Composable
fun CiravaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    // Off by default: Cirava owns its identity, and safety semantics must not be
    // re-tinted by a device wallpaper. Opting in re-colors Material surfaces only —
    // LocalCiravaExtendedColors (success/warning/danger/info) stays fixed either way.
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }

        darkTheme -> CiravaDarkColorScheme
        else -> CiravaLightColorScheme
    }
    val extendedColors = if (darkTheme) DarkExtendedColors else LightExtendedColors

    CompositionLocalProvider(LocalCiravaExtendedColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            shapes = CiravaShapes,
            content = content
        )
    }
}