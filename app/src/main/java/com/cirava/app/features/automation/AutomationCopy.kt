package com.cirava.app.features.automation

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

    const val TITLE = "Automations"

    const val EMPTY_HEADLINE = "No automations yet"
    const val EMPTY_DETAIL =
        "An automation watches for something and then does one thing — tell somebody you've arrived, " +
            "remind you before a plan, add a task. You choose what it watches and what it does."

    const val OFFLINE_HEADLINE = "Couldn't reach Cirava"
    const val OFFLINE_DETAIL = "Your automations can't be shown right now. Nothing has changed."

    /**
     * Automation needs a server, and saying so beats an empty screen that looks broken. The reason is
     * real: a circle rule has to be evaluated somewhere both people's phones are not.
     */
    const val UNAVAILABLE_HEADLINE = "Automations need an account service"
    const val UNAVAILABLE_DETAIL =
        "This build has no Cirava server configured, and an automation about your circle has to run " +
            "somewhere that isn't just this phone."

    /** Shown while a write has not been confirmed. Not "Saved": nobody has confirmed anything yet. */
    const val PENDING = "Waiting to sync"

    const val SAVED = "Automation saved."
    const val DELETED = "Automation deleted."
    fun enabled(on: Boolean) = if (on) "Automation turned on." else "Automation turned off."

    /** What stops a rule being saved, as the one thing to fix next rather than a list. */
    fun blocker(trigger: Boolean, action: Boolean, deviceOnlyInCircle: Boolean): String? = when {
        !trigger -> "Choose what this automation watches for."
        !action -> "Choose what it should do."
        // The constraint that most surprises people, so it names the reason rather than the rule.
        deviceOnlyInCircle ->
            "Battery, charging and saved places can only be checked on your own phone, so an automation " +
                "that uses them can't be shared with a circle. Make it a personal automation, or pick a " +
                "different condition."
        else -> null
    }

    /** A refusal from the server, by reason code. The client owns the words. */
    fun refusal(reason: String): String = when (reason) {
        AutomationReasons.MALFORMED -> "Cirava couldn't save that automation. Check the choices and try again."
        AutomationReasons.NOT_FOUND -> "That automation is no longer there."
        AutomationReasons.TOO_MANY -> "You've reached the limit for automations. Delete one you no longer need."
        AutomationReasons.STALE_EDIT -> "Somebody changed this automation while you were editing it. Open it again to see the current version."
        AutomationReasons.DEVICE_ONLY_CONDITION ->
            "That condition can only be checked on your own phone, so it can't be part of a circle automation."
        "AutomationUnreadable" ->
            "This version of Cirava doesn't understand that automation. Updating the app should fix it."
        else -> "Cirava couldn't do that just now."
    }

    // ---- execution history -------------------------------------------------------------------------

    /**
     * What one run says. The refusals are the point of this screen.
     *
     * Each sentence has to answer "so why didn't my phone buzz" without a vocabulary lesson. The skip
     * reasons come from the engine as enum names; they are translated here and **not** shown raw,
     * because "TriggerMismatch" is not an explanation.
     */
    fun outcome(run: AutomationRun): String = when (run.outcome) {
        AutomationOutcomes.EXECUTED -> "Ran"
        // The one that matters most: the rule was fine, and the permission it needed had gone.
        AutomationOutcomes.DENIED -> "Didn't run — Cirava isn't allowed to do that any more"
        "Disabled" -> "Didn't run — it was turned off"
        "WrongFact", "WrongSubject", "WrongCircle", "TriggerMismatch" -> "Didn't run — this wasn't what it watches for"
        "ConditionFailed" -> "Didn't run — one of its conditions wasn't true"
        "AlreadyExecuted" -> "Already ran for this"
        "CoolingDown" -> "Didn't run — it had just run"
        "TooDeep" -> "Stopped — too many automations had fired in a row"
        else -> "Didn't run"
    }

    /** True when this run is worth drawing attention to. Only a denial is. */
    fun isNotable(run: AutomationRun): Boolean = run.outcome == AutomationOutcomes.DENIED

    const val HISTORY_TITLE = "What this automation did"
    const val HISTORY_EMPTY = "It hasn't had anything to react to yet."

    /**
     * The one caveat the history screen owes a reader: it is not forever.
     *
     * Said plainly because somebody looking for "why did this happen last month" would otherwise
     * conclude it never did.
     */
    const val HISTORY_RETENTION = "Kept for 30 days."

    // ---- the builder -------------------------------------------------------------------------------

    const val BUILDER_NEW_TITLE = "New automation"
    const val BUILDER_EDIT_TITLE = "Edit automation"
    const val BUILDER_WHEN = "When"
    const val BUILDER_IF = "Only if"
    const val BUILDER_THEN = "Then"
    const val BUILDER_PREVIEW = "This automation will read:"
    const val BUILDER_SAVE = "Save automation"
    const val BUILDER_ADD_CONDITION = "Add a condition"

    /**
     * The sentence the builder shows above everything else, once per rule.
     *
     * It is here rather than in a help screen because it is the one thing a person needs to know
     * about automation and would otherwise assume the opposite of: a rule does not gain permission
     * by existing.
     */
    const val BUILDER_AUTHORIZATION_NOTE =
        "An automation can only do what you could do yourself at the time it runs. If somebody stops " +
            "sharing with you, it stops too — and tells you it did."

    const val PERSONAL_SCOPE = "Just me"
}
