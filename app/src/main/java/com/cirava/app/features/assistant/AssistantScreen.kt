package com.cirava.app.features.assistant

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.contract.v1.AssistantCardDto
import com.cirava.contract.v1.AssistantLimits
import com.cirava.contract.v1.AssistantOutcomes
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The assistant (docs/adr/0049). Two things are kept visibly apart on every answer: what the assistant
 * wrote, labelled as its words, and the cards beneath it, which are Cirava's own records with the time
 * each was read. The screen says what is sent and to whom before anybody types.
 */
@Composable
fun AssistantScreen(
    state: AssistantState,
    onBack: () -> Unit,
    onAsk: (String) -> Unit,
    onConfirm: (exchangeId: Long, proposalId: String) -> Unit,
    onRetry: () -> Unit,
    onOpenMap: () -> Unit,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault()
) {
    Scaffold(modifier = modifier.fillMaxSize()) { inner ->
        Column(modifier = Modifier.fillMaxSize().padding(inner).imePadding()) {
            Column(modifier = Modifier.padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm)) {
                TextButton(onClick = onBack) { Text(stringResource(R.string.assistant_back)) }
                Text(
                    state.circleName?.let { "Ask about $it" } ?: stringResource(R.string.assistant_ask_about_this_circle),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            when (state.availability) {
                AssistantAvailabilityState.NoBackend -> Notice(
                    stringResource(R.string.assistant_there_is_no_assistant_in_this_build),
                    stringResource(R.string.assistant_it_runs_on_a_cirava_server_and_this_buil)
                )
                AssistantAvailabilityState.Checking -> Notice(stringResource(R.string.assistant_checking_whether_the_assistant_is_availa), null)
                AssistantAvailabilityState.NotSetUp -> Notice(
                    stringResource(R.string.assistant_the_assistant_isn_t_set_up_on_this_serve),
                    stringResource(R.string.assistant_nothing_you_type_here_would_be_answered)
                )
                AssistantAvailabilityState.Unreachable -> CiravaStateContainer {
                    Text(stringResource(R.string.assistant_cirava_can_t_be_reached_right_now), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.assistant_try_again)) }
                }
                AssistantAvailabilityState.Available -> Conversation(state, onAsk, onConfirm, onOpenMap, zone)
            }
        }
    }
}

@Composable
private fun Notice(title: String, detail: String?) = CiravaStateContainer {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
    detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable
private fun Conversation(
    state: AssistantState,
    onAsk: (String) -> Unit,
    onConfirm: (Long, String) -> Unit,
    onOpenMap: () -> Unit,
    zone: ZoneId
) {
    val listState = rememberLazyListState()
    LaunchedEffect(state.exchanges.size) { if (state.exchanges.isNotEmpty()) listState.animateScrollToItem(state.exchanges.size) }
    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            item {
                DegradedBanner(
                    message = stringResource(R.string.assistant_answers_are_written_by_an_ai_model_anthr),
                    detail = "Your question, the earlier questions in this chat and the names you've given people are sent to it. " +
                        "Locations, messages and contact details are not. The cards under each answer are Cirava's own records; " +
                        "the assistant's wording can still be wrong. It can't contact anyone or change anything without your tap."
                )
            }
            items(state.exchanges, key = { it.id }) { exchange -> ExchangeView(exchange, state, onConfirm, onOpenMap, zone) }
        }
        var draft by rememberSaveable { mutableStateOf("") }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it.take(AssistantLimits.MAX_MESSAGE_CHARS) },
                modifier = Modifier.weight(1f),
                placeholder = { Text(stringResource(R.string.assistant_e_g_is_anyone_on_their_way_home)) },
                enabled = !state.asking
            )
            Button(onClick = { onAsk(draft); draft = "" }, enabled = !state.asking && draft.isNotBlank()) {
                Text(if (state.asking) stringResource(R.string.assistant_checking) else stringResource(R.string.assistant_ask))
            }
        }
    }
}

@Composable
private fun ExchangeView(exchange: AssistantExchange, state: AssistantState, onConfirm: (Long, String) -> Unit, onOpenMap: () -> Unit, zone: ZoneId) {
    Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
        Text(stringResource(R.string.assistant_you_asked), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(exchange.question, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        when (val reply = exchange.reply) {
            AssistantReply.Pending -> Text(stringResource(R.string.assistant_checking_cirava), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            is AssistantReply.Failed -> DegradedBanner(message = stringResource(R.string.assistant_no_answer), detail = reply.message)
            is AssistantReply.Answered -> {
                val r = reply.response
                Text(stringResource(R.string.assistant_assistant), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (r.text.isNotBlank()) Text(r.text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                AssistantCopy.outcomeNote(r.outcome, r.grounded)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                r.cards.forEach { card ->
                    CardView(card, state, reply.confirmations[(card as? AssistantCardDto.ProposedTask)?.proposalId], r.answeredAt, zone,
                        onConfirm = { id -> onConfirm(exchange.id, id) }, onOpenMap = onOpenMap)
                }
            }
        }
    }
}

@Composable
private fun CardView(
    card: AssistantCardDto,
    state: AssistantState,
    confirmation: AssistantConfirmation?,
    answeredAt: Instant,
    zone: ZoneId,
    onConfirm: (String) -> Unit,
    onOpenMap: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(
                "[${card.ref}] From Cirava · checked ${AssistantCopy.time(card.asOf, zone)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val lines = AssistantCopy.lines(card, state::nameOf, answeredAt, zone)
            lines.forEachIndexed { i, line ->
                Text(
                    line,
                    style = if (i == 0) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                    color = if (i == 0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            when (card) {
                is AssistantCardDto.MemberLocation -> OutlinedButton(onClick = onOpenMap) { Text(stringResource(R.string.assistant_open_the_map)) }
                is AssistantCardDto.ProposedTask -> when (confirmation) {
                    null -> Button(onClick = { onConfirm(card.proposalId) }) { Text(stringResource(R.string.assistant_add_this_task)) }
                    AssistantConfirmation.Confirming -> Text(stringResource(R.string.assistant_adding), style = MaterialTheme.typography.bodyMedium)
                    is AssistantConfirmation.Confirmed -> Text(stringResource(R.string.assistant_added_to_the_circle_s_tasks), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                    is AssistantConfirmation.Failed -> Text(confirmation.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                else -> Unit
            }
        }
    }
}

/** The words on this screen, kept apart so they can be tested without composing anything. */
object AssistantCopy {
    private val clock = DateTimeFormatter.ofPattern("HH:mm")
    private val dayAndClock = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm")

    fun time(instant: Instant, zone: ZoneId, today: Instant = Instant.now()): String {
        val local = instant.atZone(zone)
        return if (local.toLocalDate() == today.atZone(zone).toLocalDate()) clock.format(local) else dayAndClock.format(local)
    }

    fun outcomeNote(outcome: String, grounded: Boolean): String? = when (outcome) {
        AssistantOutcomes.REFUSED -> "The assistant declined to answer this."
        AssistantOutcomes.INCOMPLETE -> "This answer is incomplete."
        else -> if (!grounded) "Not checked against your circle — nothing from Cirava was read for this answer." else null
    }

    private fun minutesBefore(earlier: Instant, later: Instant): String {
        val minutes = Duration.between(earlier, later).toMinutes().coerceAtLeast(0)
        return when {
            minutes < 1 -> "moments before this answer"
            minutes == 1L -> "1 minute before this answer"
            minutes < 120 -> "$minutes minutes before this answer"
            else -> "${minutes / 60} hours before this answer"
        }
    }

    fun lines(card: AssistantCardDto, nameOf: (String) -> String, answeredAt: Instant, zone: ZoneId, today: Instant = Instant.now()): List<String> = when (card) {
        is AssistantCardDto.MemberLocation -> listOfNotNull(
            "${nameOf(card.accountId)} — location from ${time(card.capturedAt, zone, today)}",
            "${minutesBefore(card.capturedAt, answeredAt).replaceFirstChar { it.uppercase() }} · ${card.freshness}",
            card.accuracyMeters?.let { "Within about ${it.toInt()} m" },
            if (card.approximate) "Approximate: this phone was only allowed a rough location" else null,
            if (card.mocked) "Their phone reported this location as simulated" else null
        )
        is AssistantCardDto.MemberUnavailable -> listOf(
            nameOf(card.accountId),
            if (card.reason == "NeverPublished") "Hasn't shared a location yet" else "Isn't sharing their location with you"
        )
        is AssistantCardDto.Trip -> listOfNotNull(
            "${nameOf(card.travellerId)} — heading to ${card.destinationLabel}",
            card.etaAt?.let { eta -> "Expected ${time(eta, zone, today)}" + (card.etaComputedAt?.let { " (estimated at ${time(it, zone, today)})" } ?: "") }
                ?: "No arrival estimate",
            "Trip ${card.state.lowercase()} · last updated ${time(card.updatedAt, zone, today)}"
        )
        is AssistantCardDto.CheckIn -> listOf(
            "${nameOf(card.subjectId)} — ${if (card.kind == "Journey") "journey check-in" else "check-in"}",
            "Expected to confirm by ${time(card.expectedUntil, zone, today)}"
        )
        is AssistantCardDto.Alert -> listOf(
            "${nameOf(card.subjectId)} — ${alertReason(card.reason)}",
            "Raised ${time(card.raisedAt, zone, today)} · ${if (card.state == "Acknowledged") "someone has responded" else "nobody has responded yet"}",
            "Circle members were notified in Cirava. Emergency services were not contacted."
        )
        is AssistantCardDto.Event -> listOfNotNull(
            card.title,
            "Starts ${time(card.startsAt, zone, today)}" + (card.endsAt?.let { " · ends ${time(it, zone, today)}" } ?: "")
        )
        is AssistantCardDto.Task -> listOfNotNull(
            card.title,
            card.dueAt?.let { "Due ${time(it, zone, today)}" },
            card.assigneeId?.let { "Assigned to ${nameOf(it)}" }
        )
        is AssistantCardDto.ProposedTask -> listOfNotNull(
            "Suggested task: ${card.title}",
            card.dueAt?.let { "Due ${time(it, zone, today)}" },
            card.notes,
            "Nothing is added unless you tap below, before ${time(card.expiresAt, zone, today)}."
        )
    }

    private fun alertReason(reason: String) = when (reason) {
        "HelpRequested" -> "asked for help"
        "MissedCheckIn" -> "missed a check-in"
        "RouteDeviation" -> "left their expected route"
        else -> "safety alert"
    }
}
