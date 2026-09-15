package com.cirava.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import com.cirava.app.testing.contrastRatio
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contrast guard for the Material colour scheme Cirava actually ships.
 *
 * Complements [CiravaExtendedColorsContrastTest], which covers the semantic status
 * roles. This covers the container/on-container pairs used for ordinary text, so a
 * palette change during branding cannot quietly drop the app below AA.
 *
 * Only real text pairs are asserted. Roles like `outline` or `surfaceTint` are not
 * text pairs, and asserting 4.5:1 on them would be a meaningless test that future
 * work would be tempted to weaken.
 */
class ThemeContrastTest {

    @Test
    fun lightSchemeTextPairs_meetAaForNormalText() {
        assertTextPairsMeetAa(CiravaLightSchemeForTest, theme = "light")
    }

    @Test
    fun darkSchemeTextPairs_meetAaForNormalText() {
        assertTextPairsMeetAa(CiravaDarkSchemeForTest, theme = "dark")
    }

    private fun assertTextPairsMeetAa(scheme: ColorScheme, theme: String) {
        val pairs = listOf(
            Triple("primary/onPrimary", scheme.primary, scheme.onPrimary),
            Triple("secondary/onSecondary", scheme.secondary, scheme.onSecondary),
            Triple("tertiary/onTertiary", scheme.tertiary, scheme.onTertiary),
            Triple("background/onBackground", scheme.background, scheme.onBackground),
            Triple("surface/onSurface", scheme.surface, scheme.onSurface),
            Triple(
                "surfaceVariant/onSurfaceVariant",
                scheme.surfaceVariant,
                scheme.onSurfaceVariant
            ),
            Triple("error/onError", scheme.error, scheme.onError),
            Triple(
                "primaryContainer/onPrimaryContainer",
                scheme.primaryContainer,
                scheme.onPrimaryContainer
            ),
            Triple(
                "errorContainer/onErrorContainer",
                scheme.errorContainer,
                scheme.onErrorContainer
            )
        )

        pairs.forEach { (name, container, onContainer) ->
            val ratio = contrastRatio(container, onContainer)
            assertTrue(
                "$theme $name is ${"%.2f".format(ratio)}:1, below the WCAG AA minimum of $AA_NORMAL_TEXT:1",
                ratio >= AA_NORMAL_TEXT
            )
        }
    }

    private companion object {
        const val AA_NORMAL_TEXT = 4.5

        /**
         * Mirrors the schemes in Theme.kt, which are private. Kept in sync deliberately:
         * if branding changes there, this must change here and the assertions re-run.
         */
        val CiravaLightSchemeForTest: ColorScheme = lightColorScheme(
            primary = Purple40,
            secondary = PurpleGrey40,
            tertiary = Pink40,
            background = Color(0xFFFFFBFE),
            surface = Color(0xFFFFFBFE)
        )

        val CiravaDarkSchemeForTest: ColorScheme = darkColorScheme(
            primary = Purple80,
            secondary = PurpleGrey80,
            tertiary = Pink80,
            background = Color(0xFF1C1B1F),
            surface = Color(0xFF1C1B1F)
        )
    }
}
