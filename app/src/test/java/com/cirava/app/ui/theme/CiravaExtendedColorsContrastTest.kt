package com.cirava.app.ui.theme

import com.cirava.app.testing.contrastRatio
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the accessibility guarantee stated in Color.kt.
 *
 * An earlier revision of the light palette shipped a warning role at 3.79:1 while
 * claiming AA compliance. This computes the ratios instead of trusting the comment,
 * so a future palette change fails here rather than in a user's hands.
 *
 * Freshness and safety states are conveyed by shape and text as well as colour (see
 * FreshnessBadge), but these roles still have to pass on their own: colour is the
 * reinforcement, and reinforcement that cannot be read is not reinforcement.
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

    private companion object {
        const val AA_NORMAL_TEXT = 4.5
    }
}
