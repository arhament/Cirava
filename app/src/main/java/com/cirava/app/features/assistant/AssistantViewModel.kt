package com.cirava.app.features.assistant

import com.cirava.app.core.text.res
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.assistant.AssistantAvailability
import com.cirava.app.domain.assistant.AssistantGateway
import com.cirava.app.domain.assistant.AssistantResult
import com.cirava.app.domain.assistant.PersonLabels
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.contract.v1.AskAssistantResponse
import com.cirava.contract.v1.AssistantLimits
import com.cirava.contract.v1.AssistantMessageDto
import com.cirava.contract.v1.AssistantReasons
import com.cirava.contract.v1.AssistantRoles
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.Optional
import javax.inject.Inject

enum class AssistantAvailabilityState {
    /** This build has no backend; the assistant only exists on the server. */
    NoBackend,
    Checking,
    Available,
    /** The server has no provider configured. */
    NotSetUp,
    Unreachable
}

sealed interface AssistantConfirmation {
    data object Confirming : AssistantConfirmation
    data class Confirmed(val title: String) : AssistantConfirmation
    data class Failed(val message: UiText) : AssistantConfirmation
}

sealed interface AssistantReply {
    data object Pending : AssistantReply
    data class Answered(val response: AskAssistantResponse, val confirmations: Map<String, AssistantConfirmation> = emptyMap()) : AssistantReply
    data class Failed(val message: UiText) : AssistantReply
}

data class AssistantExchange(val id: Long, val question: String, val reply: AssistantReply)

data class AssistantState(
    val availability: AssistantAvailabilityState,
    val circleId: CircleId? = null,
    val circleName: String? = null,
    /** Account id → how this phone names them on a card: "You", the person's own label, or a plain fallback. */
    val names: Map<String, UiText> = emptyMap(),
    val exchanges: List<AssistantExchange> = emptyList(),
    val asking: Boolean = false
) {
    fun nameOf(accountId: String): UiText = names[accountId] ?: UNNAMED

    companion object {
        val UNNAMED: UiText = res(R.string.assistant_vm_unnamed)
    }
}

/**
 * One conversation with the assistant about one circle (docs/adr/0049).
 *
 * The conversation lives here and nowhere else: the server keeps none, so the phone sends the earlier
 * turns it wants considered with each question — answered ones only, newest last, inside the shared
 * limits. Leaving the screen for another circle starts over; nothing is persisted.
 */
@HiltViewModel
class AssistantViewModel @Inject constructor(
    private val identity: IdentityRepository,
    private val circles: CircleRepository,
    gateway: Optional<AssistantGateway>,
    private val labels: PersonLabels
) : ViewModel() {
    private val gateway: AssistantGateway? = gateway.orElse(null)
    private val mutableState = MutableStateFlow(
        AssistantState(if (this.gateway == null) AssistantAvailabilityState.NoBackend else AssistantAvailabilityState.Checking)
    )
    val state: StateFlow<AssistantState> = mutableState.asStateFlow()
    private var nextId = 0L

    /** The zone answers are written in. The phone's own, read at the moment of asking. */
    var zone: () -> ZoneId = { ZoneId.systemDefault() }

    fun open(circleId: CircleId) {
        val gateway = gateway ?: return
        if (state.value.circleId == circleId && state.value.availability == AssistantAvailabilityState.Available) return
        mutableState.value = AssistantState(AssistantAvailabilityState.Checking, circleId)
        viewModelScope.launch {
            val me = me()
            val circleName = circles.getCircle(circleId)?.displayName
            val names = if (me == null) emptyMap() else
                labels.labelsFor(me).mapKeys { it.key.value }.mapValues { it.value.raw() } + (me.value to res(R.string.assistant_vm_you))
            val availability = when (val s = gateway.status()) {
                is AssistantResult.Ok -> when (s.value) {
                    is AssistantAvailability.Available -> AssistantAvailabilityState.Available
                    AssistantAvailability.NotSetUp -> AssistantAvailabilityState.NotSetUp
                }
                is AssistantResult.Refused -> AssistantAvailabilityState.Unreachable
                AssistantResult.Unreachable -> AssistantAvailabilityState.Unreachable
            }
            mutableState.update { it.copy(availability = availability, circleName = circleName, names = names) }
        }
    }

    fun retry() {
        val id = state.value.circleId ?: return
        mutableState.update { it.copy(circleId = null) }
        open(id)
    }

    fun ask(question: String) {
        val gateway = gateway ?: return
        val current = state.value
        val circleId = current.circleId ?: return
        val text = question.trim().take(AssistantLimits.MAX_MESSAGE_CHARS)
        if (text.isEmpty() || current.asking || current.availability != AssistantAvailabilityState.Available) return
        val history = history(current.exchanges) + AssistantMessageDto(AssistantRoles.PERSON, text)
        val id = nextId++
        mutableState.update { it.copy(asking = true, exchanges = it.exchanges + AssistantExchange(id, text, AssistantReply.Pending)) }
        viewModelScope.launch {
            val me = me()
            val sentLabels = if (me == null) emptyMap() else labels.labelsFor(me)
                .mapValues { it.value.trim().take(AssistantLimits.MAX_LABEL_CHARS) }
                .filterValues { it.isNotEmpty() }
                .entries.take(AssistantLimits.MAX_LABELS).associate { it.key to it.value }
            val reply = when (val r = gateway.ask(circleId, history, sentLabels, zone())) {
                is AssistantResult.Ok -> AssistantReply.Answered(r.value)
                is AssistantResult.Refused -> {
                    if (r.reason == AssistantReasons.NOT_CONFIGURED) mutableState.update { it.copy(availability = AssistantAvailabilityState.NotSetUp) }
                    AssistantReply.Failed(r.message.raw())
                }
                AssistantResult.Unreachable -> AssistantReply.Failed(res(R.string.assistant_vm_unreachable_ask))
            }
            mutableState.update { s -> s.copy(asking = false, exchanges = s.exchanges.map { if (it.id == id) it.copy(reply = reply) else it }) }
        }
    }

    /** Creates the proposed task — the person's own decision, made here, never the assistant's. */
    fun confirm(exchangeId: Long, proposalId: String) {
        val gateway = gateway ?: return
        val answered = state.value.exchanges.firstOrNull { it.id == exchangeId }?.reply as? AssistantReply.Answered ?: return
        val existing = answered.confirmations[proposalId]
        if (existing is AssistantConfirmation.Confirming || existing is AssistantConfirmation.Confirmed) return
        setConfirmation(exchangeId, proposalId, AssistantConfirmation.Confirming)
        viewModelScope.launch {
            val result = when (val r = gateway.confirm(proposalId)) {
                is AssistantResult.Ok -> AssistantConfirmation.Confirmed(r.value.title)
                is AssistantResult.Refused -> AssistantConfirmation.Failed(r.message.raw())
                AssistantResult.Unreachable -> AssistantConfirmation.Failed(res(R.string.assistant_vm_unreachable_confirm))
            }
            setConfirmation(exchangeId, proposalId, result)
        }
    }

    private fun setConfirmation(exchangeId: Long, proposalId: String, value: AssistantConfirmation) = mutableState.update { s ->
        s.copy(exchanges = s.exchanges.map { e ->
            val reply = e.reply
            if (e.id == exchangeId && reply is AssistantReply.Answered) e.copy(reply = reply.copy(confirmations = reply.confirmations + (proposalId to value))) else e
        })
    }

    /**
     * Earlier turns worth sending: questions that got an answer with words in it, paired with those words.
     * A failed exchange is left out entirely, so the turns always alternate the way the server requires.
     */
    private fun history(exchanges: List<AssistantExchange>): List<AssistantMessageDto> {
        val pairs = exchanges.mapNotNull { e ->
            val answer = (e.reply as? AssistantReply.Answered)?.response?.text?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            listOf(
                AssistantMessageDto(AssistantRoles.PERSON, e.question.take(AssistantLimits.MAX_MESSAGE_CHARS)),
                AssistantMessageDto(AssistantRoles.ASSISTANT, answer.take(AssistantLimits.MAX_MESSAGE_CHARS))
            )
        }
        return pairs.takeLast((AssistantLimits.MAX_MESSAGES - 1) / 2).flatten()
    }

    private fun me(): AccountId? = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId
}
