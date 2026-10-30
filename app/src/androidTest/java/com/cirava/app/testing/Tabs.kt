package com.cirava.app.testing

import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso

/**
 * Goes to a top-level tab the way a person would: the bar when it is on screen, otherwise back
 * until it is (detail screens, forms and calls have the whole height, with no bar).
 */
fun ComposeTestRule.openTab(name: String) {
    repeat(MAX_BACKS) {
        waitForIdle()
        if (onAllNodesWithTag("tab.$name").fetchSemanticsNodes().isNotEmpty()) {
            onNodeWithTag("tab.$name").performClick()
            return
        }
        Espresso.pressBack()
    }
    onNodeWithTag("tab.$name").performClick()
}

private const val MAX_BACKS = 4
