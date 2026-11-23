package com.cirava.app.features.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class AnnouncementRulesTest {

    private val now = Instant.parse("2026-11-23T10:00:00Z")
    private val circle = CircleId("family")
    private val me = AccountId("me")
    private val sara = AccountId("sara")

    private fun note(id: String, by: AccountId = sara, postedAgo: Duration = Duration.ofHours(1), lasts: Duration? = null): Announcement {
        val posted = now.minus(postedAgo)
        return Announcement(AnnouncementId(id), circle, by, "Bins tonight", posted, lasts?.let { posted.plus(it) })
    }

    @Test
    fun `what is showing is what is still true, newest first`() {
        val list = listOf(
            note("old", postedAgo = Duration.ofDays(2)),
            note("expired", postedAgo = Duration.ofHours(25), lasts = Duration.ofHours(24)),
            note("new", postedAgo = Duration.ofMinutes(5), lasts = Duration.ofHours(24))
        )
        assertEquals(listOf("new", "old"), AnnouncementRules.live(list, now).map { it.id.value })
        // A notice whose time runs out while the screen is open goes with the clock, not with a refresh.
        assertEquals(listOf("old"), AnnouncementRules.live(list, now.plus(Duration.ofDays(1))).map { it.id.value })
    }

    @Test
    fun `the author takes a notice down, and so does whoever runs the circle, and nobody else`() {
        assertTrue(AnnouncementRules.canRemove(note("a", by = me), me, canManage = false))
        assertFalse(AnnouncementRules.canRemove(note("a", by = sara), me, canManage = false))
        assertTrue(AnnouncementRules.canRemove(note("a", by = sara), me, canManage = true))
        assertFalse(AnnouncementRules.canRemove(note("a", by = sara), null, canManage = false))
    }

    @Test
    fun `Post works only when there is something to say, somewhere to say it, and nothing already on its way`() {
        val ready = PlannerUi(selected = circle, available = true)
        assertTrue(AnnouncementRules.canPost("Dinner at 7", ready))
        assertFalse(AnnouncementRules.canPost("   ", ready))
        assertFalse(AnnouncementRules.canPost("Dinner at 7", ready.copy(selected = null)))
        assertFalse(AnnouncementRules.canPost("Dinner at 7", ready.copy(available = false)))
        assertFalse(AnnouncementRules.canPost("Dinner at 7", ready.copy(sync = SyncState.Saving)))
        assertTrue("a failed post can be tried again", AnnouncementRules.canPost("Dinner at 7", ready.copy(sync = SyncState.Failed)))
    }

    @Test
    fun `a lifetime is chosen up front, and until-removed has no end`() {
        assertEquals(now.plus(Duration.ofHours(24)), AnnouncementLifetime.Today.expiry(now))
        assertEquals(now.plus(Duration.ofDays(7)), AnnouncementLifetime.ThisWeek.expiry(now))
        assertNull(AnnouncementLifetime.UntilRemoved.expiry(now))
    }
}
