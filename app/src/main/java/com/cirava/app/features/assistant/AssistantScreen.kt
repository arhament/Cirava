package com.cirava.app.features.assistant

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.res
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.plural
import com.cirava.app.core.text.UiText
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
                    state.circleName?.let { stringResource(R.string.assistant_ask_about, it) } ?: stringResource(R.string.assistant_ask_about_this_circle),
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
                    message = stringResource(R.string.assistant_answers_are_written_by_gemini),
                    detail = stringResource(R.string.assistant_ai_detail)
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
            is AssistantReply.Failed -> DegradedBanner(message = stringResource(R.string.assistant_no_answer), detail = reply.message.resolve())
            is AssistantReply.Answered -> {
                val r = reply.response
                Text(stringResource(R.string.assistant_assistant), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val shown = withoutMemberRefs(r.text)
                if (shown.isNotBlank()) Text(shown, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                AssistantCopy.outcomeNote(r.outcome, r.grounded)?.let {
                    Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                stringResource(R.string.assistant_card_header, card.ref, AssistantCopy.time(card.asOf, zone)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val lines = AssistantCopy.lines(card, state::nameOf, answeredAt, zone)
            lines.forEachIndexed { i, line ->
                Text(
                    line.resolve(),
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
                    is AssistantConfirmation.Failed -> Text(confirmation.message.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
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

    fun outcomeNote(outcome: String, grounded: Boolean): UiText? = when (outcome) {
        AssistantOutcomes.REFUSED -> res(R.string.assistant_copy_declined)
        AssistantOutcomes.INCOMPLETE -> res(R.string.assistant_copy_incomplete)
        else -> if (!grounded) res(R.string.assistant_copy_not_grounded) else null
    }

    /** How long before the answer a reading was taken, at the start of a line. */
    private fun minutesBefore(earlier: Instant, later: Instant): UiText {
        val minutes = Duration.between(earlier, later).toMinutes().coerceAtLeast(0)
        return when {
            minutes < 1 -> res(R.string.assistant_copy_moments_before)
            minutes < 120 -> plural(R.plurals.assistant_copy_minutes_before, minutes.toInt(), minutes)
            else -> plural(R.plurals.assistant_copy_hours_before, (minutes / 60).toInt(), minutes / 60)
        }
    }

    fun lines(card: AssistantCardDto, nameOf: (String) -> UiText, answeredAt: Instant, zone: ZoneId, today: Instant = Instant.now()): List<UiText> = when (card) {
        is AssistantCardDto.MemberLocation -> listOfNotNull(
            res(R.string.assistant_copy_location_from, nameOf(card.accountId), time(card.capturedAt, zone, today)),
            // The freshness word is the server's, as the card carried it.
            res(R.string.assistant_copy_age_freshness, minutesBefore(card.capturedAt, answeredAt), card.freshness),
            card.accuracyMeters?.let { res(R.string.assistant_copy_within_metres, it.toInt()) },
            if (card.approximate) res(R.string.assistant_copy_approximate) else null,
            if (card.mocked) res(R.string.assistant_copy_mocked) else null
        )
        is AssistantCardDto.MemberUnavailable -> listOf(
            nameOf(card.accountId),
            if (card.reason == "NeverPublished") res(R.string.assistant_copy_never_shared) else res(R.string.assistant_copy_not_sharing)
        )
        is AssistantCardDto.Trip -> listOfNotNull(
            res(R.string.assistant_copy_heading_to, nameOf(card.travellerId), card.destinationLabel),
            card.etaAt?.let { eta ->
                card.etaComputedAt?.let { res(R.string.assistant_copy_expected_estimated_at, time(eta, zone, today), time(it, zone, today)) }
                    ?: res(R.string.assistant_copy_expected, time(eta, zone, today))
            } ?: res(R.string.assistant_copy_no_arrival_estimate),
            // The trip state is the server's own word for it.
            res(R.string.assistant_copy_trip_state_updated, card.state.lowercase(), time(card.updatedAt, zone, today))
        )
        is AssistantCardDto.CheckIn -> listOf(
            if (card.kind == "Journey") res(R.string.assistant_copy_journey_check_in, nameOf(card.subjectId))
            else res(R.string.assistant_copy_check_in, nameOf(card.subjectId)),
            res(R.string.assistant_copy_confirm_by, time(card.expectedUntil, zone, today))
        )
        is AssistantCardDto.Alert -> listOf(
            res(R.string.assistant_copy_alert_reason, nameOf(card.subjectId), alertReason(card.reason)),
            if (card.state == "Acknowledged") res(R.string.assistant_copy_raised_responded, time(card.raisedAt, zone, today))
            else res(R.string.assistant_copy_raised_not_responded, time(card.raisedAt, zone, today)),
            res(R.string.assistant_copy_alert_who_was_told)
        )
        is AssistantCardDto.Event -> listOfNotNull(
            card.title.raw(),
            card.endsAt?.let { res(R.string.assistant_copy_starts_ends, time(card.startsAt, zone, today), time(it, zone, today)) }
                ?: res(R.string.assistant_copy_starts, time(card.startsAt, zone, today))
        )
        is AssistantCardDto.Task -> listOfNotNull(
            card.title.raw(),
            card.dueAt?.let { res(R.string.assistant_copy_due, time(it, zone, today)) },
            card.assigneeId?.let { res(R.string.assistant_copy_assigned_to, nameOf(it)) }
        )
        is AssistantCardDto.ProposedTask -> listOfNotNull(
            res(R.string.assistant_copy_suggested_task, card.title),
            card.dueAt?.let { res(R.string.assistant_copy_due, time(it, zone, today)) },
            card.notes?.raw(),
            res(R.string.assistant_copy_nothing_added_unless, time(card.expiresAt, zone, today))
        )
    }

    private fun alertReason(reason: String): UiText = when (reason) {
        "HelpRequested" -> res(R.string.assistant_copy_reason_help)
        "MissedCheckIn" -> res(R.string.assistant_copy_reason_missed_check_in)
        "RouteDeviation" -> res(R.string.assistant_copy_reason_route_deviation)
        else -> res(R.string.assistant_copy_reason_other)
    }
}

/**
 * The server removes member refs (`[m1]`) from answers; this also removes them on the phone, so an
 * answer from a server that predates that fix never shows one. Card refs (`[c2]`) stay.
 */
internal fun withoutMemberRefs(text: String): String =
    text.replace(Regex("""\s*\(\s*\[?m\d+\]?\s*\)|\s*\[m\d+\]"""), "")
        .replace(Regex(" {2,}"), " ").replace(Regex(" ([,.;:!?])"), "$1").trim()
