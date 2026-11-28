package com.cirava.app.features.circles

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cirava.app.ui.theme.CiravaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A tapped invitation link fills the join field and stays there after the link is marked used
 * (two-phone run, 2026-11-28: the field came up empty). Also: a second link replaces the first.
 */
@RunWith(AndroidJUnit4::class)
class JoinLinkArrivalTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val first = "cirava://join/abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG"
    private val second = "cirava://join/ZYXWVUTSRQPONMLKJIHGFEDCBA9876543210abcdefg"

    @Test
    fun anArrivedLinkStaysInTheFieldAfterItIsConsumedAndANewerOneReplacesIt() {
        val pending = PendingJoinStore()
        var consumed = 0
        pending.offer(first)
        rule.setContent {
            val link by pending.pending.collectAsState()
            CiravaTheme {
                JoinCircleFromLink(pendingLink = link, onLinkConsumed = { consumed++; pending.consume() }, canJoin = true, onJoin = {}, onBack = {})
            }
        }
        rule.waitForIdle()
        assertNull("the link was taken out of the store", pending.pending.value)
        assertEquals(1, consumed)
        rule.onNodeWithTag("join.link").assertTextContains(first)
        rule.onNodeWithTag("join.submit").assertIsEnabled()

        rule.runOnIdle { pending.offer(second) }
        rule.waitForIdle()
        rule.onNodeWithTag("join.link").assertTextContains(second)
        assertEquals(2, consumed)
    }
}
