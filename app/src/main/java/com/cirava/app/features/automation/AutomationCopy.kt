package com.cirava.app.features.automation

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.domain.automation.AutomationRun
import com.cirava.contract.v1.AutomationOutcomes
import com.cirava.contract.v1.AutomationReasons

/**
 * Every sentence the automation screens say (docs/adr/0046).
 *
 * The rules this follows, which are the same ones `AutomationSummary` follows one layer down: never
 * an identifier, never JSON, never an internal fact name, and never a claim that something ran when
 * it was refused. The hardest copy here is the execution history, because the interesting rows are
 * the ones where nothing happened — and a person reading "nothing happened" needs to know *which*
 * nothing it was.
 */
object AutomationCopy {

    val TITLE: UiText = res(R.string.automation_copy_title_automations)

    val EMPTY_HEADLINE: UiText = res(R.string.automation_copy_empty_headline_no_automations_yet)
    val EMPTY_DETAIL: UiText = res(R.string.automation_copy_empty_detail_an_automation_watches_for_something)

    val OFFLINE_HEADLINE: UiText = res(R.string.automation_copy_offline_headline_couldn_t_reach_cirava)
    val OFFLINE_NOT_SAVED: UiText = res(R.string.automation_copy_offline_not_saved)
    val OFFLINE_DETAIL: UiText = res(R.string.automation_copy_offline_detail_your_automations_can_t_be)

    /**
     * Automation needs a server, and saying so beats an empty screen that looks broken. The reason is
     * real: a circle rule has to be evaluated somewhere both people's phones are not.
     */
    val UNAVAILABLE_HEADLINE: UiText = res(R.string.automation_copy_unavailable_headline_automations_need_an_account_servi)
    val UNAVAILABLE_DETAIL: UiText = res(R.string.automation_copy_unavailable_detail_this_build_has_no_cirava)

    /** Shown while a write has not been confirmed. Not "Saved": nobody has confirmed anything yet. */
    val PENDING: UiText = res(R.string.automation_copy_pending_waiting_to_sync)

    val SAVED: UiText = res(R.string.automation_copy_saved_automation_saved)
    val DELETED: UiText = res(R.string.automation_copy_deleted_automation_deleted)
    fun enabled(on: Boolean): UiText = if (on) res(R.string.automation_copy_enabled_automation_turned_on) else res(R.string.automation_copy_enabled_automation_turned_off)

    /** What stops a rule being saved, as the one thing to fix next rather than a list. */
    fun blocker(trigger: Boolean, action: Boolean, deviceOnlyInCircle: Boolean): UiText? = when {
        !trigger -> res(R.string.automation_copy_blocker_trigger)
        !action -> res(R.string.automation_copy_blocker_action)
        // The constraint that most surprises people, so it names the reason rather than the rule.
        deviceOnlyInCircle -> res(R.string.automation_copy_blocker_device_only_in_circle)
        else -> null
    }

    /** A refusal from the server, by reason code. The client owns the words. */
    fun refusal(reason: String): UiText = when (reason) {
        AutomationReasons.MALFORMED -> res(R.string.automation_copy_refusal_malformed)
        AutomationReasons.NOT_FOUND -> res(R.string.automation_copy_refusal_not_found)
        AutomationReasons.TOO_MANY -> res(R.string.automation_copy_refusal_too_many)
        AutomationReasons.STALE_EDIT -> res(R.string.automation_copy_refusal_stale_edit)
        AutomationReasons.DEVICE_ONLY_CONDITION -> res(R.string.automation_copy_refusal_device_only_condition)
        "AutomationUnreadable" -> res(R.string.automation_copy_refusal_this_version_of_cirava_doesn)
        else -> res(R.string.automation_copy_refusal_else)
    }

    // ---- execution history -------------------------------------------------------------------------

    /**
     * What one run says. The refusals are the point of this screen.
     *
     * Each sentence has to answer "so why didn't my phone buzz" without a vocabulary lesson. The skip
     * reasons come from the engine as enum names; they are translated here and **not** shown raw,
     * because "TriggerMismatch" is not an explanation.
     */
    fun outcome(run: AutomationRun): UiText = when (run.outcome) {
        AutomationOutcomes.EXECUTED -> res(R.string.automation_copy_outcome_executed)
        // The one that matters most: the rule was fine, and the permission it needed had gone.
        AutomationOutcomes.DENIED -> res(R.string.automation_copy_outcome_denied)
        "Disabled" -> res(R.string.automation_copy_outcome_didn_t_run_it_was)
        "WrongFact", "WrongSubject", "WrongCircle", "TriggerMismatch" -> res(R.string.automation_copy_outcome_didn_t_run_this_wasn)
        "ConditionFailed" -> res(R.string.automation_copy_outcome_didn_t_run_one_of)
        "AlreadyExecuted" -> res(R.string.automation_copy_outcome_already_ran_for_this)
        "CoolingDown" -> res(R.string.automation_copy_outcome_didn_t_run_it_had)
        "TooDeep" -> res(R.string.automation_copy_outcome_stopped_too_many_automations_had)
        else -> res(R.string.automation_copy_outcome_else)
    }

    /** True when this run is worth drawing attention to. Only a denial is. */
    fun isNotable(run: AutomationRun): Boolean = run.outcome == AutomationOutcomes.DENIED

    val HISTORY_TITLE: UiText = res(R.string.automation_copy_history_title_what_this_automation_did)
    val HISTORY_EMPTY: UiText = res(R.string.automation_copy_history_empty_it_hasn_t_had_anything)

    /**
     * The one caveat the history screen owes a reader: it is not forever.
     *
     * Said plainly because somebody looking for "why did this happen last month" would otherwise
     * conclude it never did.
     */
    val HISTORY_RETENTION: UiText = res(R.string.automation_copy_history_retention_kept_for_30_days)

    // ---- the builder -------------------------------------------------------------------------------

    val BUILDER_NEW_TITLE: UiText = res(R.string.automation_copy_builder_new_title_new_automation)
    val BUILDER_EDIT_TITLE: UiText = res(R.string.automation_copy_builder_edit_title_edit_automation)
    val BUILDER_WHEN: UiText = res(R.string.automation_copy_builder_when_when)
    val BUILDER_IF: UiText = res(R.string.automation_copy_builder_if_only_if)
    val BUILDER_THEN: UiText = res(R.string.automation_copy_builder_then_then)
    val BUILDER_PREVIEW: UiText = res(R.string.automation_copy_builder_preview_this_automation_will_read)
    val BUILDER_SAVE: UiText = res(R.string.automation_copy_builder_save_save_automation)
    val BUILDER_ADD_CONDITION: UiText = res(R.string.automation_copy_builder_add_condition_add_a_condition)

    /**
     * The sentence the builder shows above everything else, once per rule.
     *
     * It is here rather than in a help screen because it is the one thing a person needs to know
     * about automation and would otherwise assume the opposite of: a rule does not gain permission
     * by existing.
     */
    val BUILDER_AUTHORIZATION_NOTE: UiText = res(R.string.automation_copy_builder_authorization_note_an_automation_can_only_do)

    val PERSONAL_SCOPE: UiText = res(R.string.automation_copy_personal_scope_just_me)
}
