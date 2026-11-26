package com.cirava.app.data.location.cloud

import com.cirava.contract.v1.PushKeys
import com.cirava.contract.v1.RealtimeServerFrame

import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/**
 * The wake-up frame (docs/adr/0039, 2026-11-24) as both ends write and read it. The server's and the phone's
 * settings are copied from LocationRoutes and RealtimeLocationDataSource: if either changes, this is where the two
 * stop agreeing.
 */
class RealtimeWakeUpFrameTest {
    private val server = Json { ignoreUnknownKeys = false; explicitNulls = false; encodeDefaults = true; classDiscriminator = "type" }
    private val phone = Json { ignoreUnknownKeys = true; classDiscriminator = "type" }

    @Test
    fun aWakeUpCarriesThreeIdentifiersAndNothingElse() {
        val frame = RealtimeServerFrame.WakeUp("0b9f8c1e-0000-4000-8000-000000000001", PushKeys.TARGET_SAFETY, "circle-1")
        val text = server.encodeToString(RealtimeServerFrame.serializer(), frame)
        assertEquals("""{"type":"wakeUp","eventId":"0b9f8c1e-0000-4000-8000-000000000001","targetType":"safety","targetId":"circle-1"}""", text)
        assertEquals(frame, phone.decodeFromString(RealtimeServerFrame.serializer(), text))
    }

    @Test
    fun aPhoneThatDoesNotKnowAFrameDropsItWithoutStopping() {
        // What a phone built before the frame existed does with it: RealtimeLocationDataSource decodes in runCatching and
        // returns on failure. An unknown type must fail to decode rather than become some other frame.
        val unknown = """{"type":"somethingNewer","eventId":"e","targetType":"safety","targetId":"c"}"""
        assertNull(runCatching { phone.decodeFromString(RealtimeServerFrame.serializer(), unknown) }.getOrNull())
    }

    @Test
    fun onlyWakeUpsWithNoFrameOfTheirOwnAreRepeatedLive() {
        assertEquals(setOf(PushKeys.TARGET_CIRCLE, PushKeys.TARGET_SAFETY, PushKeys.TARGET_CONTACT_REQUEST, PushKeys.TARGET_CONTACT_ALERT), PushKeys.LIVE_TARGETS)
        // Messages, calls and the planner have frames of their own; an automation is announced once, by its push.
        for (own in listOf(PushKeys.TARGET_CONVERSATION, PushKeys.TARGET_CALL, PushKeys.TARGET_AUTOMATION, PushKeys.TARGET_ANNOUNCEMENT, PushKeys.TARGET_TASK_ASSIGNED)) {
            assertFalse(own, own in PushKeys.LIVE_TARGETS)
        }
        assertTrue(PushKeys.PLANNER_TARGETS.none { it in PushKeys.LIVE_TARGETS })
    }
}
