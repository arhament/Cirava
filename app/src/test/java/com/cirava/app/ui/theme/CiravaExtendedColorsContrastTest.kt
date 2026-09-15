package com.cirava.app.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * Guards the accessibility guarantee stated in Color.kt.
 *
 * An earlier revision of the light palette shipped a warning role at 3.79:1 while
 * claiming AA compliance. This computes the ratios instead of trusting the comment,
 * so a future palette change fails here rather than in a user's hands.
 */
class CiravaExtendedColorsContrastTest {

    @Test
    fun lightSemanticRoles_meetAaForNormalText() {
        assertAllPairsMeetAa(LightExtendedColors, theme = "light")
    }

    @Test
    fun darkSemanticRoles_meetAaForNormalText() {
        assertAllPairsMeetAa(DarkExtendedColors, theme = "dark")
    }

    private fun assertAllPairsMeetAa(colors: CiravaExtendedColors, theme: String) {
        val pairs = listOf(
            Triple("success", colors.success, colors.onSuccess),
            Triple("warning", colors.warning, colors.onWarning),
            Triple("danger", colors.danger, colors.onDanger),
            Triple("info", colors.info, colors.onInfo)
        )

        pairs.forEach { (role, fill, onFill) ->
            val ratio = contrastRatio(fill, onFill)
            assertTrue(
                "$theme $role is ${"%.2f".format(ratio)}:1, below the WCAG AA minimum of $AA_NORMAL_TEXT:1",
                ratio >= AA_NORMAL_TEXT
            )
        }
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val luminanceA = relativeLuminance(a)
        val luminanceB = relativeLuminance(b)
        return (maxOf(luminanceA, luminanceB) + 0.05) / (minOf(luminanceA, luminanceB) + 0.05)
    }

    private fun relativeLuminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun linearize(channel: Float): Double {
        val value = channel.toDouble()
        return if (value <= 0.03928) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
    }

    private companion object {
        const val AA_NORMAL_TEXT = 4.5
    }
}
