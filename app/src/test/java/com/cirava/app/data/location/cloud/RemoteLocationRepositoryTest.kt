package com.cirava.app.data.location.cloud

import com.cirava.app.testing.en
import com.cirava.app.core.text.raw
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.app.domain.permission.Decision
import com.cirava.contract.v1.CircleLocationsResponse
import com.cirava.contract.v1.MemberLocationDto
import com.cirava.contract.v1.MemberLocationUnavailableDto
import com.cirava.contract.v1.RealtimeServerFrame
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * The phone's cache of other people's latest points (docs/adr/0038 §83–84): a snapshot
 * replaces a circle's picture, a realtime event applies only when newer, an ended
 * visibility drops a member now, forgetting a circle drops everything about it,
 * another account never sees a previous one's cache, and what the map is handed
 * carries freshness measured from capture.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteLocationRepositoryTest {
    private val t0 = Instant.parse("2026-09-20T10:00:00Z")
    private var now = t0
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
    }
    private val circle = CircleId("c1")
    private val me = AccountId("me"); private val dad = AccountId("dad"); private val mom = AccountId("mom")

    private class MemoryStore : RemoteLocationCacheStore {
        var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
        override fun clear() { bytes = null }
    }

    private fun dto(account: AccountId, captured: Instant, seq: Long, lat: Double = 31.5) =
        MemberLocationDto(account.value, lat, 74.3, captured, captured.plusSeconds(1), 10f, "Precise", "Gnss", false, null, null, seq, "Live")

    private fun snapshot(vararg visible: MemberLocationDto, unavailable: List<MemberLocationUnavailableDto> = emptyList(), version: String = "v1") =
        CircleLocationsResponse(circle.value, visible.toList(), unavailable, version, now)

    @Test
    fun `a snapshot replaces the picture and an event applies only when newer`() = runTest(StandardTestDispatcher()) {
        val store = MemoryStore()
        val repo = RemoteLocationRepository(store, clock, backgroundScope)
        repo.bind(me)
        repo.applySnapshot(snapshot(dto(dad, t0, 5), unavailable = listOf(MemberLocationUnavailableDto(mom.value, "NotShared"))), "\"v1\"")
        val c = repo.observe(circle).first()!!
        assertEquals(setOf(dad), c.visible.keys)
        assertEquals(RemoteLocationUnavailableReason.NotAuthorized, c.unavailable.single().reason)

        // Event 6 (newer) moves Dad; event 4 (older capture) and a replayed 6 do not.
        repo.applyEvent(RealtimeServerFrame.Location(circle.value, dto(dad, t0.plusSeconds(10), 6, lat = 31.6)))
        assertEquals(31.6, repo.observe(circle).first()!!.visible[dad]!!.coordinate.latitude, 0.0)
        repo.applyEvent(RealtimeServerFrame.Location(circle.value, dto(dad, t0.plusSeconds(5), 4, lat = 31.55)))
        repo.applyEvent(RealtimeServerFrame.Location(circle.value, dto(dad, t0.plusSeconds(10), 6, lat = 31.7)))
        assertEquals(31.6, repo.observe(circle).first()!!.visible[dad]!!.coordinate.latitude, 0.0)
        assertEquals(6, repo.observe(circle).first()!!.visible[dad]!!.deviceSeq)

        // An event for a circle this phone does not follow is ignored, not cached.
        repo.applyEvent(RealtimeServerFrame.Location("other", dto(mom, t0, 1)))
        assertNull(repo.observe(CircleId("other")).first())
    }

    @Test
    fun `visibility ending drops the member now, forgetting a circle drops everything, a new snapshot restores`() = runTest(StandardTestDispatcher()) {
        val repo = RemoteLocationRepository(MemoryStore(), clock, backgroundScope)
        repo.bind(me)
        repo.applySnapshot(snapshot(dto(dad, t0, 1), dto(mom, t0, 1)), null)
        repo.applyVisibility(RealtimeServerFrame.Visibility(circle.value, dad.value, "Ended"))
        val c = repo.observe(circle).first()!!
        assertEquals(setOf(mom), c.visible.keys)
        assertEquals(RemoteLocationUnavailableReason.SharingEnded, c.unavailable.single { it.account == dad }.reason)
        // A frame that was already in flight when the revocation landed cannot bring Dad back; the caller is told,
        // so it can ask the server (after a pause and resume this is how an open viewer sees him again).
        assertEquals(false, repo.applyEvent(RealtimeServerFrame.Location(circle.value, dto(dad, t0.plusSeconds(30), 9))))
        assertEquals(setOf(mom), repo.observe(circle).first()!!.visible.keys)
        assertEquals("an ordinary point is applied and says so", true, repo.applyEvent(RealtimeServerFrame.Location(circle.value, dto(mom, t0.plusSeconds(31), 3))))
        // Only a snapshot that includes him again does (a new grant, confirmed by the server).
        repo.applySnapshot(snapshot(dto(dad, t0.plusSeconds(40), 10), dto(mom, t0, 1)), null)
        assertEquals(setOf(dad, mom), repo.observe(circle).first()!!.visible.keys)
        repo.applySnapshot(snapshot(dto(mom, t0.plusSeconds(1), 2), unavailable = listOf(MemberLocationUnavailableDto(dad.value, "NotShared"))), null)
        assertEquals(setOf(mom), repo.observe(circle).first()!!.visible.keys)
        repo.forget(circle)
        assertNull(repo.observe(circle).first())
    }

    @Test
    fun `the cache is account-scoped, encrypted-store backed, and never handed to a different account`() = runTest(StandardTestDispatcher()) {
        val store = MemoryStore()
        val first = RemoteLocationRepository(store, clock, backgroundScope)
        first.bind(me)
        first.applySnapshot(snapshot(dto(dad, t0, 1)), "\"v1\"")
        testScheduler.runCurrent()
        assertTrue(store.bytes != null && store.bytes!!.isNotEmpty())
        assertFalse(String(store.bytes!!).contains("\"accountId\":\"me\""))

        // Same account, new process: the picture comes back from disk with its etag, so the next poll is a cheap 304.
        val again = RemoteLocationRepository(store, clock, backgroundScope)
        again.bind(me)
        assertEquals("\"v1\"", again.observe(circle).first()!!.etag)
        assertEquals(setOf(dad), again.observe(circle).first()!!.visible.keys)

        // Another account on the same phone starts empty and the previous cache is gone.
        val other = RemoteLocationRepository(store, clock, backgroundScope)
        other.bind(AccountId("someone-else"))
        assertNull(other.observe(circle).first())
        assertNull(store.bytes)

        again.clear()
        assertNull(again.observe(circle).first())
    }

    @Test
    fun `what the map is handed carries freshness from capture and excludes the viewer`() = runTest(StandardTestDispatcher()) {
        val repo = RemoteLocationRepository(MemoryStore(), clock, backgroundScope)
        repo.bind(me)
        repo.applySnapshot(snapshot(dto(dad, t0.minusSeconds(10), 1), dto(me, t0, 1)), null)
        val members = repo.observe(me).first()
        val d = members.single()
        assertEquals(dad, d.account)
        assertTrue(d.decision is Decision.Allowed)
        assertEquals(LocationFreshness.Live, d.presentation.freshness)
        assertEquals("Updated 10s ago", d.presentation.headline.en())
        now = t0.plusSeconds(20 * 60)
        val later = repo.observe(me).first().single()
        assertEquals(LocationFreshness.Aging, later.presentation.freshness)
        assertTrue(later.presentation.headline.en().startsWith("Last updated"))
        now = t0.plusSeconds(60 * 60)
        val stale = repo.observe(me).first().single()
        assertEquals(LocationFreshness.Stale, stale.presentation.freshness)
        assertTrue(stale.presentation.isLastKnown)
    }

    @Test
    fun `a member's battery arrives with their position, and an impossible level is dropped, not the member`() {
        val ok = dto(dad, now, 3).copy(batteryPercent = 84, charging = true, batteryAt = now)
        with(RemoteLocationRepository.Companion) {
            val r = ok.toRemote()!!
            assertEquals(84, r.batteryPercent); assertEquals(true, r.charging); assertEquals(now, r.batteryAt)
            val wrong = dto(dad, now, 4).copy(batteryPercent = 150, charging = true, batteryAt = now).toRemote()!!
            assertEquals(null, wrong.batteryPercent); assertEquals(null, wrong.charging); assertEquals(null, wrong.batteryAt)
            // Kept through the phone's own cache.
            assertEquals(84, r.toDto().toRemote()!!.batteryPercent)
        }
    }
}
