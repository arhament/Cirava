package com.cirava.app.features.place

import com.cirava.app.domain.automation.Automation
import com.cirava.app.domain.automation.AutomationAction
import com.cirava.app.domain.automation.AutomationCondition
import com.cirava.app.domain.automation.AutomationId
import com.cirava.app.domain.automation.AutomationRule
import com.cirava.app.domain.automation.AutomationScope
import com.cirava.app.domain.automation.AutomationTrigger
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalTime

/** "Tell my circle when I arrive / leave" switches on a saved place (5 Dec 2026). */
class PlaceAlertsTest {
    private val now = Instant.parse("2026-12-05T12:00:00Z")
    private val me = AccountId("acct-me")
    private val mum = AccountId("acct-mum")
    private val family = Circle(CircleId("c-family"), "Family", CircleKind.Permanent, me, now)
    private val friends = Circle(CircleId("c-friends"), "Friends", CircleKind.Permanent, me, now)

    private fun rule(
        id: String,
        trigger: AutomationTrigger,
        circle: CircleId = family.id,
        action: AutomationAction = AutomationAction.SendMessage("Arrived at Home"),
        owner: AccountId = me,
        enabled: Boolean = true,
        conditions: List<AutomationCondition> = emptyList()
    ) = AutomationRule(
        Automation(AutomationId(id), owner, owner, AutomationScope.Circle(circle), trigger, conditions, action, createdAt = now, updatedAt = now),
        enabled = enabled, version = 1, updatedAt = now
    )

    @Test
    fun `each circle gets its own arrive and leave switch, read from the rules`() {
        val rules = listOf(
            rule("r1", AutomationTrigger.EntersPlace("p-home")),
            rule("r2", AutomationTrigger.LeavesPlace("p-home"), circle = friends.id)
        )
        val rows = PlaceAlerts.rows(rules, listOf(family, friends), me, "p-home")
        assertEquals(listOf(PlaceAlertRow(family.id, "Family", arrive = true, leave = false), PlaceAlertRow(friends.id, "Friends", arrive = false, leave = true)), rows)
    }

    @Test
    fun `another place, a disabled rule, or a rule with conditions does not turn a switch on`() {
        val rules = listOf(
            rule("other-place", AutomationTrigger.EntersPlace("p-work")),
            rule("disabled", AutomationTrigger.EntersPlace("p-home"), enabled = false),
            rule("conditional", AutomationTrigger.EntersPlace("p-home"), conditions = listOf(AutomationCondition.TimeWindow(LocalTime.of(8, 0), LocalTime.of(9, 0), "UTC")))
        )
        assertFalse(PlaceAlerts.rows(rules, listOf(family), me, "p-home").single().arrive)
        // The disabled one is still found, so turning the switch on re-enables it rather than duplicating.
        assertEquals(listOf("disabled"), PlaceAlerts.matching(rules, me, "p-home", family.id, arrive = true).map { it.rule.id.value })
    }

    @Test
    fun `a builder rule that notifies the circle counts as on, so the screen never invites a duplicate`() {
        val rules = listOf(rule("built", AutomationTrigger.EntersPlace("p-home"), action = AutomationAction.NotifyCircle))
        assertTrue(PlaceAlerts.rows(rules, listOf(family), me, "p-home").single().arrive)
    }

    @Test
    fun `a rule about someone else, or a reminder to myself, is not this switch`() {
        val rules = listOf(
            rule("theirs", AutomationTrigger.EntersPlace("p-home"), owner = mum),
            rule("reminder", AutomationTrigger.EntersPlace("p-home"), action = AutomationAction.RemindMe)
        )
        assertTrue(PlaceAlerts.matching(rules, me, "p-home", family.id, arrive = true).isEmpty())
    }

    @Test
    fun `the switch creates a circle message rule about me, with the sentence the screen showed`() {
        val d = PlaceAlerts.draft(me, "p-home", family.id, arrive = false, message = "  Left Home ")
        assertEquals(family.id.value, d.circleId)
        assertEquals(me.value, d.subjectId)
        assertEquals(AutomationTrigger.LeavesPlace("p-home"), d.trigger)
        assertEquals(AutomationAction.SendMessage("Left Home"), d.action)
        assertTrue(d.conditions.isEmpty())
    }

    @Test
    fun `no circles means no switches, said rather than blank`() {
        assertTrue(PlaceAlerts.rows(emptyList(), emptyList(), me, "p-home").isEmpty())
    }
}
