package com.cirava.app.data.automation

import com.cirava.app.domain.automation.Automation
import com.cirava.app.domain.automation.AutomationAction
import com.cirava.app.domain.automation.AutomationDraft
import com.cirava.app.domain.automation.AutomationGateway
import com.cirava.app.domain.automation.AutomationId
import com.cirava.app.domain.automation.AutomationRule
import com.cirava.app.domain.automation.AutomationRun
import com.cirava.app.domain.automation.AutomationSync
import com.cirava.app.domain.automation.AutomationTrigger
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.domain.notification.NotificationTemplates
import com.cirava.app.domain.notification.PushWakeUp
import com.cirava.app.testing.en
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** An automation that tells somebody reaches them, and nobody else learns that it exists. */
class AutomationNotifierTest {
    private val now = Instant.parse("2026-11-24T10:00:00Z")
    private val me = AccountId("me")
    private val sara = AccountId("sara")
    private val family = CircleId("family")

    private fun rule(id: String, owner: AccountId, circle: CircleId?) = AutomationRule(
        Automation(
            id = AutomationId(id), owner = owner, subject = owner,
            scope = circle?.let { com.cirava.app.domain.automation.AutomationScope.Circle(it) } ?: com.cirava.app.domain.automation.AutomationScope.Personal,
            trigger = AutomationTrigger.TripArrives, action = if (circle == null) AutomationAction.RemindMe else AutomationAction.NotifyCircle,
            createdAt = now, updatedAt = now
        ),
        enabled = true, version = 1, updatedAt = now
    )

    private inner class Server : AutomationGateway {
        var mine = listOf<AutomationRule>()
        var circle = listOf<AutomationRule>()
        var offline = false
        override suspend fun mine(): AutomationSync<List<AutomationRule>> = if (offline) AutomationSync.Offline else AutomationSync.Ok(mine)
        override suspend fun inCircle(circleId: String): AutomationSync<List<AutomationRule>> =
            if (offline) AutomationSync.Offline else AutomationSync.Ok(circle.filter { it.rule.circleId?.value == circleId })
        override suspend fun create(id: String, draft: AutomationDraft): AutomationSync<AutomationRule> = AutomationSync.Offline
        override suspend fun update(id: String, ifVersion: Int, draft: AutomationDraft): AutomationSync<AutomationRule> = AutomationSync.Offline
        override suspend fun setEnabled(id: String, enabled: Boolean): AutomationSync<AutomationRule> = AutomationSync.Offline
        override suspend fun delete(id: String): AutomationSync<Unit> = AutomationSync.Offline
        override suspend fun executions(id: String): AutomationSync<List<AutomationRun>> = AutomationSync.Offline
    }

    private val server = Server()
    private val emitted = mutableListOf<CiravaEvent>()
    private val notifier = AutomationNotifier({ me }, server, { listOf(family.value) }, Clock.fixed(now, ZoneOffset.UTC)) { emitted += it }

    @Test
    fun `my own reminder is shown to me, without a circle and without what it watches`() = runTest {
        server.mine = listOf(rule("r1", me, null))
        notifier.onWakeUp(PushWakeUp("e1", "automation", "r1"))
        val event = emitted.single()
        assertEquals(EventKind.AutomationFired("r1"), event.kind)
        assertEquals("e1", event.id.value)
        assertNull(event.circleId)
        val shown = NotificationTemplates.render(event, null, null)
        assertEquals(NotificationTarget.OpenAutomations, shown.target)
        assertTrue("says nothing about a trip: ${shown.text.en()}", listOf(shown.title, shown.text, shown.publicText).none { it.en().contains("trip", true) || it.en().contains("arriv", true) })
    }

    @Test
    fun `a circle's rule reaches a member as the circle's`() = runTest {
        server.circle = listOf(rule("r2", sara, family))
        notifier.onWakeUp(PushWakeUp("e2", "automation", "r2"))
        assertEquals(family, emitted.single().circleId)
        assertEquals(sara, emitted.single().actor)
    }

    @Test
    fun `a rule this person cannot see, or cannot read now, shows nothing`() = runTest {
        notifier.onWakeUp(PushWakeUp("e3", "automation", "somebody-elses"))
        server.mine = listOf(rule("r1", me, null)); server.offline = true
        notifier.onWakeUp(PushWakeUp("e4", "automation", "r1"))
        assertTrue(emitted.isEmpty())
    }
}
