package com.cirava.app.features.automation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.automation.Automation
import com.cirava.app.domain.automation.AutomationAction
import com.cirava.app.domain.automation.AutomationCondition
import com.cirava.app.domain.automation.AutomationDraft
import com.cirava.app.domain.automation.AutomationGateway
import com.cirava.app.domain.automation.AutomationRule
import com.cirava.app.domain.automation.AutomationSummary
import com.cirava.app.domain.automation.AutomationSync
import com.cirava.app.domain.automation.AutomationTrigger
import com.cirava.app.domain.automation.AutomationWire
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Optional
import java.util.UUID
import javax.inject.Inject

/**
 * The automations screen (docs/adr/0046).
 *
 * ## Why the gateway is Optional
 *
 * The same pattern safety and messaging use: a build with no backend gets
 * [AutomationListState.Unavailable] and says why, rather than an empty list that looks like "you have
 * no automations". Automation is the one feature where that distinction is unavoidable — a circle rule
 * has to be evaluated somewhere both phones are not.
 *
 * ## Why there is no local store
 *
 * Rules live only on the server, deliberately unlike messaging and safety. A rule is a setting rather
 * than content somebody would lose, and a circle rule cannot be evaluated on a phone anyway. What is
 * kept locally is the *pending state of a write*: a save that has not been confirmed shows
 * [AutomationMessage.Pending] rather than "Saved", because a rule nobody has confirmed must not look
 * like one that is running (§52).
 */
@HiltViewModel
class AutomationViewModel @Inject constructor(
    identity: IdentityRepository,
    private val circles: CircleRepository,
    private val gateway: Optional<AutomationGateway>
) : ViewModel(), AutomationHost {

    private val listState = MutableStateFlow<AutomationListState>(AutomationListState.Loading)
    override val list: StateFlow<AutomationListState> = listState.asStateFlow()

    private val builderState = MutableStateFlow(AutomationBuilderState())
    override val builder: StateFlow<AutomationBuilderState> = builderState.asStateFlow()

    private val historyState = MutableStateFlow<AutomationHistoryState>(AutomationHistoryState.Loading)
    override val history: StateFlow<AutomationHistoryState> = historyState.asStateFlow()

    private val messages = MutableStateFlow<AutomationMessage?>(null)
    override val message: StateFlow<AutomationMessage?> = messages.asStateFlow()

    private val working = MutableStateFlow(false)
    override val busy: StateFlow<Boolean> = working.asStateFlow()

    private val serial = Mutex()
    private val identityRepository = identity

    /** The rules currently shown, so the builder can start from one without re-fetching. */
    private var loaded: List<AutomationRule> = emptyList()
    private var knownCircles: List<Circle> = emptyList()

    override fun refresh() {
        viewModelScope.launch { serial.withLock { reload() } }
    }

    private suspend fun reload() {
        val api = gateway.orElse(null)
        if (api == null) {
            listState.value = AutomationListState.Unavailable
            return
        }
        val me = (identityRepository.sessionState.value as? SessionState.Authenticated)?.session?.accountId
        knownCircles = me?.let { runCatching { circles.observeCirclesFor(it).first() }.getOrDefault(emptyList()) } ?: emptyList()

        // The person's own rules, then each circle's. Two calls rather than one because the server
        // answers different questions: "mine" is theirs to edit, a circle's is theirs to understand.
        val mine = when (val r = api.mine()) {
            is AutomationSync.Ok -> r.value
            AutomationSync.Offline -> { listState.value = AutomationListState.Offline; return }
            AutomationSync.Unavailable -> { listState.value = AutomationListState.Unavailable; return }
            AutomationSync.SignedOut -> { listState.value = AutomationListState.Loading; return }
            is AutomationSync.Refused -> { listState.value = AutomationListState.Failed(AutomationCopy.refusal(r.reason)); return }
        }
        val theirs = knownCircles.flatMap { circle ->
            when (val r = api.inCircle(circle.id.value)) {
                is AutomationSync.Ok -> r.value.filter { it.rule.owner != me }
                // A circle that cannot be read is skipped rather than failing the screen: the other
                // circles' rules are still worth showing, and the row would otherwise vanish silently.
                else -> emptyList()
            }
        }
        loaded = mine + theirs
        listState.value = AutomationListState.Content(
            mine = mine.map { it.toRow(me, true) },
            theirs = theirs.map { it.toRow(me, false) },
            circles = knownCircles
        )
    }

    override fun consumeMessage() { messages.value = null }

    // ---- building ---------------------------------------------------------------------------------

    override fun startNew() {
        builderState.value = AutomationBuilderState().recomputed()
    }

    override fun startEditing(id: String) {
        val existing = loaded.firstOrNull { it.rule.id.value == id } ?: return
        builderState.value = AutomationBuilderState(
            circleId = existing.rule.circleId?.value,
            subjectId = existing.rule.subject.value,
            trigger = existing.rule.trigger,
            conditions = existing.rule.conditions,
            action = existing.rule.action,
            cooldownSeconds = existing.rule.cooldown.seconds,
            editing = id,
            // Carried so a save can refuse a stale edit rather than overwrite somebody.
            editingVersion = existing.version
        ).recomputed()
    }

    override fun chooseCircle(circleId: String?) {
        builderState.update {
            // Changing scope can invalidate the action — only a circle rule can announce — so the
            // action is dropped rather than silently kept and refused at save.
            val keepAction = action?.takeIf { circleId != null || it is AutomationAction.RemindMe || it is AutomationAction.Notify }
            copy(circleId = circleId, action = keepAction)
        }
    }

    override fun chooseTrigger(trigger: AutomationTrigger) = builderState.update { copy(trigger = trigger) }

    override fun addCondition(condition: AutomationCondition) = builderState.update {
        if (conditions.size >= Automation.MAX_CONDITIONS || conditions.contains(condition)) this
        else copy(conditions = conditions + condition)
    }

    override fun removeCondition(condition: AutomationCondition) =
        builderState.update { copy(conditions = conditions - condition) }

    override fun chooseAction(action: AutomationAction) = builderState.update { copy(action = action) }

    override fun cancelBuilding() { builderState.value = AutomationBuilderState() }

    override fun save(onSettled: (Boolean) -> Unit) {
        val draft = builderState.value
        val trigger = draft.trigger ?: return onSettled(false)
        val action = draft.action ?: return onSettled(false)
        if (draft.blocker != null || draft.saving) return onSettled(false)
        val api = gateway.orElse(null) ?: run {
            messages.value = AutomationMessage.Problem(AutomationCopy.UNAVAILABLE_DETAIL)
            return onSettled(false)
        }
        // The form's own id, minted when it opened: a retry after a lost response is the same rule
        // rather than a second one. The server answers 200 from what it already has.
        val id = draft.editing ?: draft.newId
        val me = (identityRepository.sessionState.value as? SessionState.Authenticated)?.session?.accountId

        builderState.update { copy(saving = true) }
        // "Waiting to sync" rather than "Saved": nobody has confirmed anything yet (§52).
        messages.value = AutomationMessage.Pending(AutomationCopy.PENDING)
        var saved = false
        viewModelScope.launch {
            serial.withLock {
                working.value = true
                try {
                    val payload = AutomationDraft(
                        circleId = draft.circleId,
                        subjectId = draft.subjectId ?: me?.value,
                        trigger = trigger,
                        conditions = draft.conditions,
                        action = action,
                        cooldownSeconds = draft.cooldownSeconds
                    )
                    val outcome =
                        if (draft.editing != null && draft.editingVersion != null) api.update(id, draft.editingVersion, payload)
                        else api.create(id, payload)
                    messages.value = when (outcome) {
                        is AutomationSync.Ok -> { saved = true; builderState.value = AutomationBuilderState(); AutomationMessage.Info(AutomationCopy.SAVED) }
                        // Nothing is queued: rules live only on the server. This said "waiting to sync",
                        // and nothing ever synced it (2026-11-24). The form is kept, so it can be sent again.
                        AutomationSync.Offline -> AutomationMessage.Problem(AutomationCopy.OFFLINE_NOT_SAVED)
                        AutomationSync.Unavailable -> AutomationMessage.Problem(AutomationCopy.UNAVAILABLE_DETAIL)
                        AutomationSync.SignedOut -> null
                        is AutomationSync.Refused -> AutomationMessage.Problem(AutomationCopy.refusal(outcome.reason))
                    }
                    reload()
                } finally {
                    working.value = false
                    builderState.update { copy(saving = false) }
                    onSettled(saved)
                }
            }
        }
    }

    // ---- the list ---------------------------------------------------------------------------------

    override fun setEnabled(id: String, enabled: Boolean) = act {
        when (val r = it.setEnabled(id, enabled)) {
            is AutomationSync.Ok -> AutomationMessage.Info(AutomationCopy.enabled(enabled))
            else -> r.problem()
        }
    }

    override fun delete(id: String) = act {
        when (val r = it.delete(id)) {
            is AutomationSync.Ok -> AutomationMessage.Info(AutomationCopy.DELETED)
            else -> r.problem()
        }
    }

    override fun openHistory(id: String) {
        val api = gateway.orElse(null) ?: run { historyState.value = AutomationHistoryState.Failed(AutomationCopy.UNAVAILABLE_DETAIL); return }
        historyState.value = AutomationHistoryState.Loading
        viewModelScope.launch {
            val summary = loaded.firstOrNull { it.rule.id.value == id }?.let { summaryOf(it.rule) } ?: ""
            historyState.value = when (val r = api.executions(id)) {
                is AutomationSync.Ok -> AutomationHistoryState.Content(r.value, summary)
                AutomationSync.Offline -> AutomationHistoryState.Offline
                is AutomationSync.Refused -> AutomationHistoryState.Failed(AutomationCopy.refusal(r.reason))
                else -> AutomationHistoryState.Failed(AutomationCopy.UNAVAILABLE_DETAIL)
            }
        }
    }

    /**
     * Always empty, and that is a finding rather than a stub.
     *
     * This app has no source of member display names � `Membership` carries a role and a state, and
     * the planner labels circles only. A picker showing account ids would be worse than no picker, so
     * the builder offers "my circle" and "me", and notifying one named person waits for names to
     * exist (docs/adr/0046).
     */
    override fun membersOf(circleId: String?): List<Pair<AccountId, String>> = emptyList()

    // ---- internals --------------------------------------------------------------------------------

    private fun act(block: suspend (AutomationGateway) -> AutomationMessage?) {
        val api = gateway.orElse(null) ?: run {
            messages.value = AutomationMessage.Problem(AutomationCopy.UNAVAILABLE_DETAIL)
            return
        }
        viewModelScope.launch {
            serial.withLock {
                working.value = true
                try {
                    block(api)?.let { messages.value = it }
                    reload()
                } finally {
                    working.value = false
                }
            }
        }
    }

    private fun AutomationSync<*>.problem(): AutomationMessage? = when (this) {
        is AutomationSync.Ok -> null
        AutomationSync.Offline -> AutomationMessage.Problem(AutomationCopy.OFFLINE_NOT_SAVED)
        AutomationSync.Unavailable -> AutomationMessage.Problem(AutomationCopy.UNAVAILABLE_DETAIL)
        AutomationSync.SignedOut -> null
        is AutomationSync.Refused -> AutomationMessage.Problem(AutomationCopy.refusal(reason))
    }

    /** Updates the builder and recomputes the preview and the blocker in one step, never separately. */
    private fun MutableStateFlow<AutomationBuilderState>.update(block: AutomationBuilderState.() -> AutomationBuilderState) {
        value = value.block().recomputed()
    }

    /**
     * The preview and the blocker, derived rather than stored.
     *
     * Derived because a preview that could be stale is worse than none: somebody saving a rule after
     * reading a sentence has to be saving *that* sentence.
     */
    private fun AutomationBuilderState.recomputed(): AutomationBuilderState {
        val deviceOnlyInCircle = circleId != null && conditions.any(AutomationWire::isDeviceOnly)
        val blocker = AutomationCopy.blocker(trigger != null, action != null, deviceOnlyInCircle)
        val chosenTrigger = trigger
        val chosenAction = action
        val preview = if (chosenTrigger == null || chosenAction == null) "" else runCatching {
            val me = (identityRepository.sessionState.value as? SessionState.Authenticated)?.session?.accountId
                ?: AccountId("acct_me")
            summaryOf(
                Automation(
                    id = com.cirava.app.domain.automation.AutomationId(editing ?: "preview"),
                    owner = me,
                    subject = subjectId?.let { AccountId(it) } ?: me,
                    scope = circleId?.let { com.cirava.app.domain.automation.AutomationScope.Circle(com.cirava.app.domain.circle.CircleId(it)) }
                        ?: com.cirava.app.domain.automation.AutomationScope.Personal,
                    trigger = chosenTrigger,
                    conditions = conditions,
                    action = chosenAction,
                    createdAt = java.time.Instant.EPOCH,
                    updatedAt = java.time.Instant.EPOCH
                )
            )
            // A preview of an impossible rule is empty rather than wrong: the domain's own `require`s
            // are what decide, so a rule the builder could not save shows no sentence at all.
        }.getOrDefault("")
        return copy(preview = preview, blocker = blocker)
    }

    private fun summaryOf(rule: Automation): String = AutomationSummary.of(
        rule,
        AutomationSummary.Names(
            // Deliberately empty. There is no source of member display names in this app � the
            // planner labels circles only � so the summary says "someone" rather than an account id.
            // The builder offers "my circle" and "me" instead of individuals for the same reason, and
            // `AutomationAction.Notify` stays in the domain for when names exist (docs/adr/0046).
            members = emptyMap(),
            // Place names are device-local, so the server's rule carries an id this phone may not
            // recognise. The summary says "a place" rather than showing the id (docs/adr/0046).
            places = emptyMap(),
            circle = rule.circleId?.let { id -> knownCircles.firstOrNull { it.id == id }?.displayName },
            // Found on the phone: the builder said "3:40 pm" and the sentence under it "15:40".
            clock = { com.cirava.app.core.design.component.PhoneClock.shortTime().format(it) }
        )
    )

    private fun AutomationRule.toRow(me: AccountId?, mine: Boolean) = AutomationRow(
        id = rule.id.value,
        summary = summaryOf(rule),
        enabled = enabled,
        version = version,
        isMine = mine && rule.owner == me,
        circleName = rule.circleId?.let { id -> knownCircles.firstOrNull { it.id == id }?.displayName }
    )

}
