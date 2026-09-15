package com.cirava.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.ui.theme.CiravaTheme
import org.junit.Rule
import org.junit.Test

/**
 * Verifies the navigation graph resolves and renders its start destination — the
 * NavHost wiring, not the screen's content. When a real start destination replaces
 * the placeholder, update the assertion to match it.
 */
class CiravaNavHostTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun navHost_rendersStartDestination() {
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost()
            }
        }

        composeTestRule.onNodeWithText("Hello Android!").assertIsDisplayed()
    }
}
