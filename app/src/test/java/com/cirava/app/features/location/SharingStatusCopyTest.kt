package com.cirava.app.features.location

import com.cirava.app.data.location.cloud.RealtimeState
import com.cirava.app.data.location.cloud.SharingDecision
import com.cirava.app.core.design.component.SharingMode
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.share.GrantId
import com.cirava.app.domain.location.share.GrantState
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.location.share.LocationShareScope
import com.cirava.app.domain.location.cloud.PauseReason
import com.cirava.app.domain.location.cloud.PublishingMode
import com.cirava.app.testing.en
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * What the person is told about their own sharing (docs/adr/0054): undecided, paused, waiting, permission missing and
 * live are different sentences; "live" only while the server accepted a point recently; the header chip is on only
 * when they share and somebody may see them.
 */
class SharingStatusCopyTest {
    private val now = Instant.parse("2026-11-28T10:00:00Z")
    private val time = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC)
    private fun line(p: LocationPublicationState) = publicationLine(p, now, time).en()

    @Test
    fun `undecided, paused and the missing permissions each say what they are`() {
        assertEquals("You haven't chosen whether to share your location. Nothing is sent.", line(LocationPublicationState.NotChosen))
        assertEquals("Sharing paused. Nobody sees your location until you turn it back on.", line(LocationPublicationState.PausedByYou))
        assertTrue(line(LocationPublicationState.Paused(PauseReason.BackgroundPermissionRequired, null)).contains("allow location all the time"))
        assertEquals("Location access is off, so nothing can be sent.", line(LocationPublicationState.Paused(PauseReason.PermissionRestricted, null)))
        assertTrue(line(LocationPublicationState.Preparing).contains("Waiting for a fix"))
        val all = setOf(line(LocationPublicationState.NotChosen), line(LocationPublicationState.PausedByYou), line(LocationPublicationState.NotSharing),
            line(LocationPublicationState.Preparing), line(LocationPublicationState.Paused(PauseReason.BackgroundPermissionRequired, null)),
            line(LocationPublicationState.Paused(PauseReason.PermissionRestricted, null)))
        assertEquals("six different sentences", 6, all.size)
    }

    @Test
    fun `live only within the same 30 seconds as every freshness badge`() {
        val fresh = line(LocationPublicationState.Sharing(now.minusSeconds(10), PublishingMode.Continuous))
        assertTrue(fresh, fresh.startsWith("Sharing live (also when the app is closed)"))
        val edge = line(LocationPublicationState.Sharing(now.minusSeconds(30), PublishingMode.Foreground))
        assertTrue(edge, edge.startsWith("Sharing live while the app is open"))
        // A minute old reads "Recent" on its badge, so this line must not call it live (two phones, 2026-11-29).
        val minute = line(LocationPublicationState.Sharing(now.minusSeconds(60), PublishingMode.Continuous))
        assertFalse(minute, minute.contains("live"))
        val old = line(LocationPublicationState.Sharing(now.minusSeconds(121), PublishingMode.Continuous))
        assertFalse(old, old.contains("live"))
        assertTrue(old, old.contains("Last sent 2 min ago"))
        val never = line(LocationPublicationState.Sharing(null, PublishingMode.Continuous))
        assertFalse("nothing accepted yet is never called live: $never", never.contains("live"))
    }

    private fun ui(decision: SharingDecision, grants: Int, precision: LocationPrecision = LocationPrecision.Precise, publication: LocationPublicationState = LocationPublicationState.Preparing) = CloudSharingUi(
        available = true, decision = decision, enabled = decision == SharingDecision.Enabled, continuous = true, precision = precision,
        publication = publication,
        given = (1..grants).map { GivenShare(grant(it), "Test") }, receivedFrom = emptyList(), shareable = emptyList(),
        realtime = RealtimeState.Disconnected, realtimeMode = "poll", serverTime = null, busy = false, problem = null
    )

    private fun grant(i: Int) = LocationShareGrant(GrantId("g$i"), AccountId("me"), AccountId("r$i"), com.cirava.app.domain.circle.CircleId("c"), LocationShareScope.Continuous, now, null, GrantState.Granted)

    @Test
    fun `the header chip is on only when the person shares and somebody may see them`() {
        assertEquals(SharingMode.Off to null, sharingChip(ui(SharingDecision.Enabled, 0)))
        assertEquals(SharingMode.Off to null, sharingChip(ui(SharingDecision.Paused, 2)))
        assertEquals(SharingMode.Off to null, sharingChip(ui(SharingDecision.NotConfigured, 1)))
        assertEquals(SharingMode.Precise to 2, sharingChip(ui(SharingDecision.Enabled, 2)))
        assertEquals(SharingMode.Approximate to 1, sharingChip(ui(SharingDecision.Enabled, 1, LocationPrecision.Approximate)))
        // Location denied or switched off: nothing can be sent, so the chip does not say sharing.
        assertEquals(SharingMode.Off to null, sharingChip(ui(SharingDecision.Enabled, 1, publication = LocationPublicationState.Paused(PauseReason.PermissionRestricted, null))))
        assertEquals(SharingMode.Off to null, sharingChip(ui(SharingDecision.Enabled, 1, publication = LocationPublicationState.Paused(PauseReason.ServicesDisabled, null))))
        // Waiting in the background for the person to open Cirava or tap resume is still their sharing.
        assertEquals(SharingMode.Precise to 1, sharingChip(ui(SharingDecision.Enabled, 1, publication = LocationPublicationState.Paused(PauseReason.BackgroundPermissionRequired, null))))
    }
}
