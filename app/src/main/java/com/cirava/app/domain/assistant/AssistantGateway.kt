package com.cirava.app.domain.assistant

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.contract.v1.AskAssistantResponse
import com.cirava.contract.v1.AssistantMessageDto
import com.cirava.contract.v1.TaskDto
import java.time.ZoneId

/**
 * The assistant on the server (docs/adr/0049). There is no assistant on the phone: the model runs
 * behind Cirava's own API, its key never leaves the server, and every fact it can use is read by a
 * service that authorizes the person asking.
 *
 * The answer's cards are wire records ([AskAssistantResponse.cards]) shown as they arrived: they are
 * what the services said, and translating them into another shape would only be a place to drift.
 */
interface AssistantGateway {
    suspend fun status(): AssistantResult<AssistantAvailability>

    suspend fun ask(circleId: CircleId, messages: List<AssistantMessageDto>, labels: Map<AccountId, String>, zone: ZoneId): AssistantResult<AskAssistantResponse>

    /** The person's own tap on a proposed task; the only way a suggestion becomes a task. */
    suspend fun confirm(proposalId: String): AssistantResult<TaskDto>
}

sealed interface AssistantAvailability {
    data class Available(val model: String?) : AssistantAvailability

    /** This server has no provider configured. Said plainly; never imitated. */
    data object NotSetUp : AssistantAvailability
}

sealed interface AssistantResult<out T> {
    data class Ok<T>(val value: T) : AssistantResult<T>

    /** The server answered no, in its own words, with its machine reason when it gave one. */
    data class Refused(val message: String, val reason: String? = null) : AssistantResult<Nothing>

    /** The server could not be asked. Never the same as an answer. */
    data object Unreachable : AssistantResult<Nothing>
}

/**
 * The person's own private names for people, kept on this phone (they are set in messaging). Sent with a
 * question only for that question, so "where is Sara" can mean somebody; stored by nobody else.
 */
fun interface PersonLabels {
    suspend fun labelsFor(me: AccountId): Map<AccountId, String>
}
