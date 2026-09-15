package com.cirava.app.testing

import androidx.compose.ui.graphics.Color
import kotlin.math.pow

/**
 * WCAG 2.1 contrast math, shared by the palette guards.
 *
 * Test-only: Cirava does not ship a runtime contrast checker, because the palette is
 * fixed at build time (see docs/adr/0002) and can therefore be verified once, here,
 * rather than recomputed on every frame.
 */
internal fun contrastRatio(a: Color, b: Color): Double {
    val luminanceA = relativeLuminance(a)
    val luminanceB = relativeLuminance(b)
    return (maxOf(luminanceA, luminanceB) + 0.05) / (minOf(luminanceA, luminanceB) + 0.05)
}

internal fun relativeLuminance(color: Color): Double =
    0.2126 * linearize(color.red) +
        0.7152 * linearize(color.green) +
        0.0722 * linearize(color.blue)

private fun linearize(channel: Float): Double {
    val value = channel.toDouble()
    return if (value <= 0.03928) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
}
