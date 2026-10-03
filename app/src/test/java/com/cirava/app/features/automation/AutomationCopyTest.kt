package com.cirava.app.features.automation

import com.cirava.app.domain.automation.AutomationRun
import com.cirava.contract.v1.AutomationOutcomes
import com.cirava.contract.v1.AutomationReasons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * What the automation screens say (docs/adr/0046).
 *
 * The hard part of this copy is the execution history, because the rows worth reading are the ones
 * where **nothing happened** — and a person reading "nothing happened" needs to know which nothing it
 * was, without a vocabulary lesson.
 */
class AutomationCopyTest {

    private val now: Instant = Instant.parse("2026-10-03T09:00:00Z")

    private fun run(outcome: String) = AutomationRun("auto_1", 1, "f1", outcome, 0, now)

    @Test
    fun `every engine skip reason has a sentence, and none of them is the enum name`() {
        // The engine's reasons arrive as enum names. Showing one raw would be the equivalent of
        // "Passkey failed" — technically accurate and useless.
        val reasons = listOf(
            "Disabled", "WrongFact", "WrongSubject", "WrongCircle", "TriggerMismatch",
            "ConditionFailed", "AlreadyExecuted", "CoolingDown", "TooDeep",
            AutomationOutcomes.EXECUTED, AutomationOutcomes.DENIED
        )
        reasons.forEach { reason ->
            val text = AutomationCopy.outcome(run(reason))
            assertTrue("'$reason' has no sentence", text.isNotBlank())
            assertFalse("'$reason' was shown raw: $text", text.contains(reason) && reason != "Ran")
        }
    }

    @Test
    fun `a denial says Cirava is no longer allowed, rather than that something broke`() {
        // The most important sentence on the screen. The rule was fine; the permission had gone. A
        // person who reads "something went wrong" will go looking for a bug instead of a consent.
        val text = AutomationCopy.outcome(run(AutomationOutcomes.DENIED))
        assertTrue(text, text.contains("isn't allowed"))
        assertFalse(text, text.contains("error", ignoreCase = true))
        assertFalse(text, text.contains("failed", ignoreCase = true))
    }

    @Test
    fun `only a denial is drawn attention to`() {
        assertTrue(AutomationCopy.isNotable(run(AutomationOutcomes.DENIED)))
        // A cooldown or a mismatch is ordinary. Highlighting everything highlights nothing.
        listOf(AutomationOutcomes.EXECUTED, "CoolingDown", "TriggerMismatch", "ConditionFailed").forEach {
            assertFalse(it, AutomationCopy.isNotable(run(it)))
        }
    }

    @Test
    fun `a run that happened is stated as simply as possible`() {
        assertEquals("Ran", AutomationCopy.outcome(run(AutomationOutcomes.EXECUTED)))
    }

    @Test
    fun `an outcome this build does not recognise still says something honest`() {
        // A newer server naming a reason this version has never heard of must not produce an empty
        // row: "Didn't run" is true, and less wrong than silence.
        assertEquals("Didn't run", AutomationCopy.outcome(run("SomethingNew")))
    }

    @Test
    fun `the history screen admits it is not forever`() {
        // Somebody looking for last month would otherwise conclude it never happened.
        assertTrue(AutomationCopy.HISTORY_RETENTION, AutomationCopy.HISTORY_RETENTION.contains("30 days"))
    }

    // ---- the builder -------------------------------------------------------------------------------

    @Test
    fun `the blocker names one thing to fix, in the order a person builds`() {
        assertEquals("Choose what this automation watches for.", AutomationCopy.blocker(false, false, false))
        // The action is only mentioned once the trigger exists: a list of everything missing is a
        // worse prompt than the next step.
        assertEquals("Choose what it should do.", AutomationCopy.blocker(true, false, false))
        assertNull(AutomationCopy.blocker(true, true, false))
    }

    @Test
    fun `the device-only constraint explains itself rather than quoting a rule`() {
        val text = AutomationCopy.blocker(true, true, true)
        assertNotNull(text)
        // This is the constraint that most surprises people, so it names the reason and then offers
        // the way out.
        assertTrue(text!!, text.contains("your own phone"))
        assertTrue(text, text.contains("personal automation"))
    }

    @Test
    fun `the builder states that a rule is not a grant, because people assume the opposite`() {
        val note = AutomationCopy.BUILDER_AUTHORIZATION_NOTE
        assertTrue(note, note.contains("only do what you could do yourself"))
        // And that it will say so when it stops — which is what the history screen is for.
        assertTrue(note, note.contains("tells you"))
    }

    @Test
    fun `every server refusal has a sentence that is not the reason code`() {
        listOf(
            AutomationReasons.MALFORMED, AutomationReasons.NOT_FOUND, AutomationReasons.TOO_MANY,
            AutomationReasons.STALE_EDIT, AutomationReasons.DEVICE_ONLY_CONDITION, "AutomationUnreadable"
        ).forEach { reason ->
            val text = AutomationCopy.refusal(reason)
            assertTrue("'$reason' has no sentence", text.isNotBlank())
            assertFalse("'$reason' was shown raw: $text", text.contains(reason))
        }
        // And an unknown reason still says something a person can act on.
        assertTrue(AutomationCopy.refusal("Whatever").isNotBlank())
    }

    @Test
    fun `a stale edit says somebody else changed it, not that the save failed`() {
        val text = AutomationCopy.refusal(AutomationReasons.STALE_EDIT)
        assertTrue(text, text.contains("changed this automation"))
        assertTrue(text, text.contains("Open it again"))
    }

    @Test
    fun `an unreadable rule blames the app's version, because that is whose fault it is`() {
        val text = AutomationCopy.refusal("AutomationUnreadable")
        assertTrue(text, text.contains("version of Cirava"))
        assertTrue(text, text.contains("Updating"))
    }

    @Test
    fun `a pending write is never worded as saved`() {
        // A rule nobody has confirmed must not look like one that is running (docs/adr/0046 §52).
        assertEquals("Waiting to sync", AutomationCopy.PENDING)
        assertFalse(AutomationCopy.PENDING.contains("Saved", ignoreCase = true))
    }

    @Test
    fun `the no-backend state says why automation needs a server`() {
        // Rather than an empty list that looks like "you have no automations". The reason is real: a
        // circle rule has to run somewhere both phones are not.
        assertTrue(AutomationCopy.UNAVAILABLE_DETAIL, AutomationCopy.UNAVAILABLE_DETAIL.contains("isn't just this phone"))
    }

    @Test
    fun `no automation copy exposes an identifier or anything internal`() {
        val everything = listOf(
            AutomationCopy.TITLE, AutomationCopy.EMPTY_HEADLINE, AutomationCopy.EMPTY_DETAIL,
            AutomationCopy.OFFLINE_HEADLINE, AutomationCopy.OFFLINE_DETAIL,
            AutomationCopy.UNAVAILABLE_HEADLINE, AutomationCopy.UNAVAILABLE_DETAIL,
            AutomationCopy.PENDING, AutomationCopy.SAVED, AutomationCopy.DELETED,
            AutomationCopy.HISTORY_TITLE, AutomationCopy.HISTORY_EMPTY, AutomationCopy.HISTORY_RETENTION,
            AutomationCopy.BUILDER_AUTHORIZATION_NOTE, AutomationCopy.PERSONAL_SCOPE
        ) + listOf("Disabled", "TriggerMismatch", AutomationOutcomes.DENIED).map { AutomationCopy.outcome(run(it)) }

        everything.forEach { text ->
            listOf("acct_", "auto_", "c_", "{", "}", "null", "FactKind", "jsonb", "SELECT").forEach { forbidden ->
                assertFalse("'$text' leaked '$forbidden'", text.contains(forbidden))
            }
        }
    }
}
