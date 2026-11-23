package com.cirava.app.features.planner

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.planner.BackendPlannerGateway
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.PlannerOutcome
import com.cirava.app.domain.planner.TimeWindow
import com.cirava.app.domain.planner.Venue
import com.cirava.app.domain.planner.VenueSource
import com.cirava.contract.v1.CalendarResponse
import com.cirava.contract.v1.CreateGatheringRequest
import com.cirava.contract.v1.GatheringDto
import com.cirava.contract.v1.GatheringResponse
import com.cirava.contract.v1.OccurrenceDto
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * The reported bug: a gathering planned for a future day showed on today's. The cause was the form
 * losing its date when the venue picker opened (see [GatheringDraftTest]); this pins the rest of the
 * path so a date chosen on the screen is the date the calendar draws it on — through the screen's
 * arithmetic, the wire to the server, and the calendar's reading of the server's answer.
 */
class GatheringDateRoundTripTest {

    private val karachi = ZoneId.of("Asia/Karachi")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val now = Instant.parse("2026-11-23T10:00:00Z")
    private val chosen = LocalDate.of(2026, 12, 5)

    private class Access : SessionAccess {
        override suspend fun <T> withAccess(call: suspend (Secret) -> ApiResult<T>): AccountOutcome<T> =
            when (val r = call(Secret("access"))) {
                is ApiResult.Ok -> AccountOutcome.Ok(r.value)
                is ApiResult.Refused -> AccountOutcome.Failed(r.message)
                is ApiResult.Unreachable -> AccountOutcome.Offline
            }
    }

    @Test
    fun `a day chosen on the form is the day sent, and the day the calendar draws it on`() = runTest {
        val (start, end) = GatheringSchedule.window(chosen, LocalTime.of(19, 0), allDay = false, karachi)
        val gathering = Gathering(
            id = GatheringId("g-1"), circleId = CircleId("c-1"), host = AccountId("me"), title = "Dinner",
            window = TimeWindow(start, end, karachi, false),
            venue = Venue("Dera", Coordinate(31.52, 74.35), null, VenueSource.MapPoint),
            createdAt = now, updatedAt = now
        )
        var sent: CreateGatheringRequest? = null
        val dto = GatheringDto(
            gatheringId = "g-1", circleId = "c-1", host = "me", title = "Dinner",
            startsAt = start, endsAt = end, zone = karachi.id, lifecycle = "Scheduled", visibility = "Circle",
            createdAt = now, updatedAt = now
        )
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val body = when {
                path.endsWith("/gatherings") -> {
                    sent = json.decodeFromString(CreateGatheringRequest.serializer(), (request.body as TextContent).text)
                    json.encodeToString(GatheringResponse.serializer(), GatheringResponse(dto, now))
                }
                path.endsWith("/calendar") -> json.encodeToString(
                    CalendarResponse.serializer(),
                    CalendarResponse("c-1", listOf(dto), listOf(OccurrenceDto("g-1", start, end)), now)
                )
                else -> error("unexpected $path")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val gateway = BackendPlannerGateway("https://example.test", Access(), HttpClient(engine))

        assertTrue(gateway.createGathering(CircleId("c-1"), gathering, emptyList()) is PlannerOutcome.Ok)
        // 19:00 on 5 December in Karachi: 14:00 UTC that day, with the zone that says so.
        assertEquals(Instant.parse("2026-12-05T14:00:00Z"), sent!!.startsAt)
        assertEquals("Asia/Karachi", sent!!.zone)

        val month = gateway.calendar(CircleId("c-1"), Instant.parse("2026-11-30T19:00:00Z"), Instant.parse("2026-12-31T19:00:00Z"))
        val days = CalendarDays.group((month as PlannerOutcome.Ok).value, karachi)
        assertEquals(setOf(chosen), days.keys)
        assertNull("not on today", days[now.atZone(karachi).toLocalDate()])
    }

    @Test
    fun `a gathering late in the evening stays on its own day for a reader in its zone`() {
        // 23:30 on the 5th in Karachi is 18:30 UTC the same day; the calendar must not move it by the offset.
        val (start, _) = GatheringSchedule.window(chosen, LocalTime.of(23, 30), allDay = false, karachi)
        val g = Gathering(
            id = GatheringId("late"), circleId = CircleId("c-1"), host = AccountId("me"), title = "Late",
            window = TimeWindow(start, null, karachi, false), createdAt = now, updatedAt = now
        )
        val days = CalendarDays.group(listOf(com.cirava.app.domain.planner.GatheringView(g, null, com.cirava.app.domain.planner.RsvpSummary(0, 0, 0, 0))), karachi)
        assertEquals(setOf(chosen), days.keys)
    }
}
