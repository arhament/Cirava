package com.cirava.app.features.trust

import com.cirava.app.domain.identity.AccountId
import com.cirava.contract.v1.ReportReasons
import com.cirava.contract.v1.ReportTargets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The report form (2026-11-29): what can be chosen, when it can be sent, and that a retry is the same report. */
class ReportFormTest {
    private val sam = AccountId("acct_sam")
    private val person = ReportSubject.Person(sam, "Sam", hasPhoto = true, hasName = true)
    private val message = ReportSubject.Message(sam, "Sam", "conv-1", "msg-1", "you will regret this")

    @Test
    fun `a person offers the person, and their photo and name only when they have them`() {
        assertEquals(listOf(ReportWhat.Person, ReportWhat.Photo, ReportWhat.Name), ReportForm(person).choices)
        assertEquals(listOf(ReportWhat.Person), ReportForm(person.copy(hasPhoto = false, hasName = false)).choices)
        assertEquals(listOf(ReportWhat.Message), ReportForm(message).choices)
        assertEquals("a message is already chosen", ReportWhat.Message, ReportForm(message).what)
        assertNull(ReportForm(person).what)
    }

    @Test
    fun `the photo reason is offered only for a photo, and first`() {
        val photo = ReportForm(person).choose(ReportWhat.Photo)
        assertEquals(ReportReason.Photo, photo.reasons.first())
        assertFalse(ReportReason.Photo in ReportForm(person).choose(ReportWhat.Person).reasons)
        assertFalse(ReportReason.Photo in ReportForm(message).reasons)
        // Switching from photo to person drops a reason that no longer fits.
        assertNull(photo.reason(ReportReason.Photo).choose(ReportWhat.Person).reason)
        // Something that cannot be chosen is ignored.
        assertNull(ReportForm(person.copy(hasPhoto = false)).choose(ReportWhat.Photo).what)
    }

    @Test
    fun `review needs a choice and a reason, and details within the limit`() {
        val f = ReportForm(message)
        assertFalse(f.canReview)
        assertEquals(ReportForm.Step.Choose, f.review().step)
        val ready = f.reason(ReportReason.Threats)
        assertTrue(ready.canReview)
        assertFalse(ready.details("x".repeat(1001)).canReview)
        assertTrue("spaces around do not count", ready.details("  " + "x".repeat(1000) + "  ").canReview)
        assertEquals(ReportForm.Step.Review, ready.review().step)
    }

    @Test
    fun `the request names exactly what was reported, trimmed, and a retry is the same report`() {
        val f = ReportForm(message).reason(ReportReason.Threats).details("  again and again ").review()
        val r = f.request()
        assertEquals(ReportTargets.MESSAGE, r.target)
        assertEquals("conv-1", r.conversationId); assertEquals("msg-1", r.messageId)
        assertEquals(ReportReasons.THREATS, r.reason)
        assertEquals("again and again", r.details)
        val failed = f.sending().failed()
        assertEquals(ReportForm.Step.Failed, failed.step)
        assertEquals("sending again after a failure is the same report", r.clientReportId, failed.sending().request().clientReportId)
        assertNull(ReportForm(person).choose(ReportWhat.Name).reason(ReportReason.Spam).request().details)
        assertEquals(ReportTargets.DISPLAY_NAME, ReportForm(person).choose(ReportWhat.Name).reason(ReportReason.Spam).request().target)
        assertEquals("acct_sam", ReportForm(person).choose(ReportWhat.Name).reason(ReportReason.Spam).request().accountId)
    }

    @Test
    fun `back from review or a failure returns to the choices, keeping them`() {
        val f = ReportForm(message).reason(ReportReason.Spam).details("hi").review()
        val back = f.back()
        assertEquals(ReportForm.Step.Choose, back.step)
        assertEquals(ReportReason.Spam, back.reason); assertEquals("hi", back.details)
        assertEquals(ReportForm.Step.Choose, f.sending().failed().back().step)
    }
}
