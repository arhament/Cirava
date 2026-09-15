package com.cirava.app.core.design

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Tonal elevation levels. Cirava expresses depth through Material 3 tonal surfaces
 * (`surfaceColorAtElevation`) rather than drop shadows, so surfaces stay legible in
 * dark mode where shadows read as mud.
 *
 * Levels are semantic: pick by what the surface *is*, not by how raised it should look.
 */
object CiravaElevation {
    /** Flush with the background. Page content. */
    val flat: Dp = 0.dp

    /** Grouped content that needs a boundary without lifting: list cards, member rows. */
    val raised: Dp = 1.dp

    /** Surfaces that float over content: bottom sheets, persistent banners. */
    val floating: Dp = 3.dp

    /** Transient surfaces that demand attention: dialogs, menus. */
    val overlay: Dp = 6.dp
}
