package com.cirava.app.features.place

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.automation.AutomationAction
import com.cirava.app.domain.automation.AutomationDraft
import com.cirava.app.domain.automation.AutomationRule
import com.cirava.app.domain.automation.AutomationScope
import com.cirava.app.domain.automation.AutomationTrigger
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId

/**
 * "Tell my circle when I arrive / leave" on a saved place (5 Dec 2026, `docs/product/cirava-vs-life360.md` gap 3).
 *
 * The automation engine could already do this, but only through a four-step builder that most people
 * would never find. These switches are a shortcut onto the same rules, nothing new on the server: a switch
 * that is on is an enabled rule "when I arrive at this place, send a message to that circle", and turning
 * it off deletes the rule. A rule the person wrote in the builder with the same trigger and circle counts
 * as the switch being on, so the two views never disagree.
 *
 * ### Why a message and not a bare notification
 *
 * `NotifyCircle` tells the circle only that "an automation ran": its payload deliberately names no place.
 * That keeps a lock screen quiet, and it also makes the alert nearly useless. A message names the place in
 * the person's own words ("Arrived at Home"), lands in the circle's chat where it can be answered, and the
 * switch says exactly what will be sent before it is turned on. The place's coordinate never leaves the
 * phone; its name goes into the message, and the screen says so.
 */
sealed interface PlaceAlertsState {
    /** This build has no automation backend. The section is not shown. */
    data object Unavailable : PlaceAlertsState
    data object Loading : PlaceAlertsState

    /** The rules could not be read; the switches would be guesses, so none are shown. */
    data class Failed(val reason: UiText) : PlaceAlertsState

    data class Content(val rows: List<PlaceAlertRow>, val busy: Boolean = false) : PlaceAlertsState
}

data class PlaceAlertRow(val circleId: CircleId, val circleName: String, val arrive: Boolean, val leave: Boolean)

object PlaceAlerts {

    /** One row per circle the person is in, each saying whether an arrival or departure is told to it. */
    fun rows(rules: List<AutomationRule>, circles: List<Circle>, me: AccountId, placeId: String): List<PlaceAlertRow> =
        circles.map { circle ->
            PlaceAlertRow(
                circleId = circle.id,
                circleName = circle.displayName,
                arrive = matching(rules, me, placeId, circle.id, arrive = true).any { it.enabled },
                leave = matching(rules, me, placeId, circle.id, arrive = false).any { it.enabled }
            )
        }

    /**
     * The person's own rules that tell [circle] about this place, enabled or not. Any action that reaches
     * the circle counts — a message, an announcement or a notification — so a rule written in the builder
     * shows the switch on rather than inviting a duplicate.
     */
    fun matching(rules: List<AutomationRule>, me: AccountId, placeId: String, circle: CircleId, arrive: Boolean): List<AutomationRule> =
        rules.filter { r ->
            val rule = r.rule
            rule.owner == me && rule.subject == me &&
                (rule.scope as? AutomationScope.Circle)?.circleId == circle &&
                rule.conditions.isEmpty() &&
                when (val t = rule.trigger) {
                    is AutomationTrigger.EntersPlace -> arrive && t.placeId == placeId
                    is AutomationTrigger.LeavesPlace -> !arrive && t.placeId == placeId
                    else -> false
                } &&
                (rule.action is AutomationAction.SendMessage || rule.action is AutomationAction.NotifyCircle || rule.action is AutomationAction.Announce)
        }

    /** The rule a switch creates. [message] is the sentence the screen showed, already in the person's language. */
    fun draft(me: AccountId, placeId: String, circle: CircleId, arrive: Boolean, message: String): AutomationDraft = AutomationDraft(
        circleId = circle.value,
        subjectId = me.value,
        trigger = if (arrive) AutomationTrigger.EntersPlace(placeId) else AutomationTrigger.LeavesPlace(placeId),
        action = AutomationAction.SendMessage(message.trim().take(AutomationAction.SendMessage.MAX_BODY))
    )
}
