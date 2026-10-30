package com.cirava.backend.assistant

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Resource
import com.cirava.app.domain.planner.Assignment
import com.cirava.app.domain.planner.TaskState
import com.cirava.app.domain.safety.SafetyAlertReason
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.backend.circles.CircleAuthority
import com.cirava.backend.circles.CircleService
import com.cirava.backend.location.LocationService
import com.cirava.backend.persistence.Db
import com.cirava.backend.planner.PlannerOutcome
import com.cirava.backend.planner.PlannerService
import com.cirava.backend.safety.SafetyOutcome
import com.cirava.backend.safety.SafetyService
import com.cirava.backend.trips.TripService
import com.cirava.contract.v1.AssistantCardDto
import com.cirava.app.domain.location.LocationPrecision
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * One question's working state: who is asking, about which circle, and the cards gathered so far
 * (docs/adr/0049 decisions 2 and 3).
 *
 * Accounts are named to the model by refs local to this question (`m1`, `m2`), with the person's own
 * label beside them where the phone sent one; cards by `c1`, `c2`. Neither survives the question.
 */
class AssistantContext(
    val actor: UUID,
    val circleId: UUID,
    private val labels: Map<String, String>,
    val zone: ZoneId,
    private val clock: java.time.Clock,
    /** Names people chose for themselves (docs/adr/0053), visible to the person asking. */
    private val displayNames: Map<String, String> = emptyMap()
) {
    private val memberRefs = LinkedHashMap<String, String>()
    private val cardIndex = LinkedHashMap<String, Int>()
    private val collected = ArrayList<AssistantCardDto>()

    val cards: List<AssistantCardDto> get() = collected.toList()

    fun now(): Instant = clock.instant()

    /** How the model sees a person: a ref, "you" when it is the asker, and their label if one was sent. */
    fun member(accountId: String): JsonObject = buildJsonObject {
        put("ref", memberRefs.getOrPut(accountId) { "m${memberRefs.size + 1}" })
        if (accountId == actor.toString()) put("isYou", true)
        (labels[accountId] ?: displayNames[accountId])?.let { put("label", it) }
    }

    /**
     * Adds (or refreshes) the card for one record and returns its ref. The same record read twice in a
     * question keeps its ref and takes the later read, so the text and the screen agree on which it is.
     */
    fun card(key: String, make: (ref: String) -> AssistantCardDto): String {
        val existing = cardIndex[key]
        return if (existing != null) {
            val ref = collected[existing].ref
            collected[existing] = make(ref)
            ref
        } else {
            val ref = "c${collected.size + 1}"
            cardIndex[key] = collected.size
            collected += make(ref)
            ref
        }
    }

    /** A time as the person reads it: their zone, to the minute. */
    fun local(instant: Instant): String = OffsetDateTime.ofInstant(instant, zone).truncatedTo(ChronoUnit.MINUTES).toString()

    fun minutesAgo(instant: Instant, now: Instant): Long = Duration.between(instant, now).toMinutes().coerceAtLeast(0)
}

sealed interface ToolRun {
    data class Ok(val result: JsonObject) : ToolRun

    /** The service said no. [reason] goes to the model so it can say so rather than guess. */
    data class Denied(val reason: String) : ToolRun

    /** The model's input was wrong; [message] tells it what to fix. */
    data class Invalid(val message: String) : ToolRun
}

interface AssistantTool {
    val spec: ToolSpec
    suspend fun run(ctx: AssistantContext, input: JsonObject): ToolRun
}

/** A proposal waiting for the person (decision 5). Bound to them; consumed once. */
data class TaskProposal(val id: UUID, val actor: UUID, val circleId: UUID, val title: String, val notes: String?, val dueAt: Instant?, val expiresAt: Instant)

interface ProposalStore {
    suspend fun save(proposal: TaskProposal)

    /** The proposal, removed so it can be confirmed once; null when absent, expired or not [actor]'s. */
    suspend fun consume(actor: UUID, id: UUID): TaskProposal?
}

/**
 * The tool set (decision 4). Every read goes to the service that owns it, **as the person asking**,
 * so the service's own authorization decides; a tool never reads a store directly.
 *
 * Deliberately absent: messages, emergency contacts, location history, and every write except a
 * proposed task.
 */
class AssistantTools(
    private val db: Db,
    private val circles: CircleService,
    private val locations: LocationService,
    private val trips: TripService,
    private val safety: SafetyService,
    private val planner: PlannerService,
    private val proposals: ProposalStore
) {
    val all: List<AssistantTool> = listOf(
        tool("circle_members", "Lists the active members of the circle: a ref for each, whether it is the person asking, their label if the person has given one, and their role.") { ctx, _ ->
            val view = circles.viewOf(ctx.actor, ctx.circleId) ?: return@tool ToolRun.Denied("NotAMember")
            ToolRun.Ok(buildJsonObject {
                put("circle", view.circle.displayName)
                putJsonArray("members") {
                    view.memberships.filter { it.state == MembershipState.Active }.forEach { m ->
                        add(JsonObject(ctx.member(m.accountId.value) + ("role" to JsonPrimitive(m.role.name))))
                    }
                }
            })
        },
        tool(
            "member_locations",
            "The latest location update of each member the person may see, with how long ago it was captured and how fresh it is (Live, Recent, Aging, Stale). " +
                "No coordinates or addresses are returned: each location is shown to the person on a card, referenced as [cN]. " +
                "Members the person may not see are listed with the reason (NotShared, or NeverPublished)."
        ) { ctx, _ ->
            when (val snapshot = locations.circleSnapshot(ctx.actor, ctx.circleId)) {
                is CircleOutcome.Err -> ToolRun.Denied(snapshot.error.toString())
                is CircleOutcome.Ok -> {
                    val now = snapshot.value.serverTime
                    ToolRun.Ok(buildJsonObject {
                        put("asOf", ctx.local(now))
                        putJsonArray("visible") {
                            snapshot.value.visible.forEach { v ->
                                val row = v.row
                                val id = row.accountId.toString()
                                val ref = ctx.card("loc:$id") { r ->
                                    AssistantCardDto.MemberLocation(
                                        ref = r, asOf = now, accountId = id,
                                        latitude = row.coordinate.latitude, longitude = row.coordinate.longitude,
                                        accuracyMeters = row.accuracyMeters, capturedAt = row.capturedAt, freshness = v.freshness,
                                        approximate = row.precision != LocationPrecision.Precise, mocked = row.mocked
                                    )
                                }
                                add(buildJsonObject {
                                    put("member", ctx.member(id))
                                    put("updatedMinutesAgo", ctx.minutesAgo(row.capturedAt, now))
                                    put("freshness", v.freshness)
                                    if (row.precision != LocationPrecision.Precise) put("approximate", true)
                                    if (row.mocked) put("reportedAsMocked", true)
                                    row.activity?.let { put("activity", it); row.activityCertainty?.let { c -> put("activityCertainty", c) } }
                                    put("card", ref)
                                })
                            }
                        }
                        putJsonArray("unavailable") {
                            snapshot.value.unavailable.forEach { u ->
                                val id = u.accountId.toString()
                                val ref = ctx.card("loc:$id") { r -> AssistantCardDto.MemberUnavailable(r, now, id, u.reason) }
                                add(buildJsonObject { put("member", ctx.member(id)); put("reason", u.reason); put("card", ref) })
                            }
                        }
                    })
                }
            }
        },
        tool(
            "shared_trips",
            "Trips other members are currently sharing with this circle and the person may see: destination label, state, estimated arrival and when that estimate was computed. Each trip is also shown on a card."
        ) { ctx, _ ->
            val now = ctx.now()
            val rows = trips.circleTrips(ctx.actor, ctx.circleId)
            ToolRun.Ok(buildJsonObject {
                put("asOf", ctx.local(now))
                putJsonArray("trips") {
                    rows.forEach { t ->
                        val ref = ctx.card("trip:${t.id.value}") { r ->
                            AssistantCardDto.Trip(
                                ref = r, asOf = now, tripId = t.id.value, travellerId = t.accountId.value, state = t.state.name,
                                destinationLabel = t.destinationLabel, etaAt = t.etaAt, etaComputedAt = t.etaComputedAt, updatedAt = t.updatedAt
                            )
                        }
                        add(buildJsonObject {
                            put("traveller", ctx.member(t.accountId.value))
                            put("destination", t.destinationLabel)
                            put("state", t.state.name)
                            t.etaAt?.let { put("estimatedArrival", ctx.local(it)) }
                            t.etaComputedAt?.let { put("estimateComputedMinutesAgo", ctx.minutesAgo(it, now)) }
                            put("lastUpdatedMinutesAgo", ctx.minutesAgo(t.updatedAt, now))
                            put("card", ref)
                        })
                    }
                }
            })
        },
        tool(
            "safety_status",
            "Running check-ins and unresolved safety alerts in this circle. An alert means circle members were notified inside Cirava; Cirava never contacts emergency services."
        ) { ctx, _ ->
            when (val state = safety.circleSafety(ctx.actor, ctx.circleId)) {
                is SafetyOutcome.Err -> ToolRun.Denied(state.failure.toString())
                is SafetyOutcome.Ok -> {
                    val now = ctx.now()
                    val (sessions, alerts) = state.value
                    ToolRun.Ok(buildJsonObject {
                        put("asOf", ctx.local(now))
                        putJsonArray("activeCheckIns") {
                            sessions.filter { it.state == SafetySessionState.Active }.forEach { s ->
                                val kind = when (val k = s.kind) { is SafetySessionKind.Journey -> "Journey"; SafetySessionKind.CheckIn -> "CheckIn" }
                                val ref = ctx.card("session:${s.id.value}") { r ->
                                    AssistantCardDto.CheckIn(r, now, s.id.value, s.subject.value, kind, s.state.name, s.expectedUntil)
                                }
                                add(buildJsonObject {
                                    put("member", ctx.member(s.subject.value))
                                    put("kind", kind)
                                    (s.kind as? SafetySessionKind.Journey)?.let { put("journeyTo", it.destinationLabel) }
                                    put("expectedBy", ctx.local(s.expectedUntil))
                                    put("card", ref)
                                })
                            }
                        }
                        putJsonArray("unresolvedAlerts") {
                            alerts.filter { it.state != SafetyAlertState.Resolved }.forEach { a ->
                                val reason = SafetyAlertReason.of(a.cause).name
                                val ref = ctx.card("alert:${a.id.value}") { r ->
                                    AssistantCardDto.Alert(r, now, a.id.value, a.subject.value, reason, a.state.name, a.createdAt)
                                }
                                add(buildJsonObject {
                                    put("member", ctx.member(a.subject.value))
                                    put("reason", reason)
                                    put("state", a.state.name)
                                    put("raisedMinutesAgo", ctx.minutesAgo(a.createdAt, now))
                                    put("acknowledgedBy", a.acknowledgements.size)
                                    put("card", ref)
                                })
                            }
                        }
                    })
                }
            }
        },
        tool(
            "upcoming_events",
            "Events on the circle's shared calendar that the person may see, from now until the given number of days ahead.",
            schema(required = listOf("days")) { putJsonObject("days") { put("type", "integer"); put("description", "How many days ahead to look, 1 to 31.") } }
        ) { ctx, input ->
            val days = input["days"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..31 } ?: return@tool ToolRun.Invalid("days must be an integer from 1 to 31")
            val now = ctx.now()
            when (val calendar = planner.calendar(ctx.actor, ctx.circleId, now, now.plus(Duration.ofDays(days.toLong())))) {
                is PlannerOutcome.Err -> ToolRun.Denied(calendar.failure.toString())
                is PlannerOutcome.Ok -> ToolRun.Ok(buildJsonObject {
                    put("asOf", ctx.local(now))
                    putJsonArray("events") {
                        calendar.value.forEach { view ->
                            val g = view.gathering
                            val starts = view.occurrences.ifEmpty { listOf(g.window.startsAt) }
                            starts.filter { !it.isBefore(now.minus(Duration.ofHours(12))) }.forEach { start ->
                                val end = g.window.endsAt?.let { start.plus(Duration.between(g.window.startsAt, it)) }
                                val ref = ctx.card("event:${g.id.value}:$start") { r -> AssistantCardDto.Event(r, now, g.id.value, g.title, start, end) }
                                add(buildJsonObject {
                                    put("title", g.title)
                                    put("starts", ctx.local(start))
                                    end?.let { put("ends", ctx.local(it)) }
                                    if (g.window.allDay) put("allDay", true)
                                    view.myRsvp?.let { put("yourResponse", it.toString()) }
                                    put("card", ref)
                                })
                            }
                        }
                    }
                })
            }
        },
        tool("open_tasks", "The circle's open tasks: title, due time, and who it is assigned to.") { ctx, _ ->
            when (val tasks = planner.tasks(ctx.actor, ctx.circleId)) {
                is PlannerOutcome.Err -> ToolRun.Denied(tasks.failure.toString())
                is PlannerOutcome.Ok -> {
                    val now = ctx.now()
                    ToolRun.Ok(buildJsonObject {
                        put("asOf", ctx.local(now))
                        putJsonArray("tasks") {
                            tasks.value.filter { it.state == TaskState.Open }.forEach { t ->
                                val assignee = (t.assignment as? Assignment.Member)?.accountId?.value
                                val ref = ctx.card("task:${t.id.value}") { r -> AssistantCardDto.Task(r, now, t.id.value, t.title, t.state.name, t.dueAt, assignee) }
                                add(buildJsonObject {
                                    put("title", t.title)
                                    t.dueAt?.let { put("due", ctx.local(it)) }
                                    when (val a = t.assignment) {
                                        is Assignment.Member -> put("assignedTo", ctx.member(a.accountId.value))
                                        Assignment.WholeCircle -> put("assignedTo", "everyone")
                                        Assignment.Unassigned -> Unit
                                    }
                                    put("card", ref)
                                })
                            }
                        }
                    })
                }
            }
        },
        tool(
            "propose_task",
            "Proposes adding a task to the circle's list. Nothing is created: the person sees the proposal on a card and must confirm it within 10 minutes. Never say the task was added.",
            schema(required = listOf("title", "due", "notes")) {
                putJsonObject("title") { put("type", "string"); put("description", "Short task title, at most 120 characters.") }
                putJsonObject("due") {
                    putJsonArray("type") { add(JsonPrimitive("string")); add(JsonPrimitive("null")) }
                    put("description", "ISO-8601 date-time with offset, e.g. 2026-11-02T18:00+05:00, or null.")
                }
                putJsonObject("notes") {
                    putJsonArray("type") { add(JsonPrimitive("string")); add(JsonPrimitive("null")) }
                    put("description", "Optional notes, at most 500 characters, or null.")
                }
            }
        ) { ctx, input ->
            val title = input.string("title")?.trim().orEmpty()
            if (title.isEmpty() || title.length > MAX_TITLE) return@tool ToolRun.Invalid("title must be 1 to $MAX_TITLE characters")
            val notes = input.string("notes")?.trim()?.ifEmpty { null }
            if (notes != null && notes.length > MAX_NOTES) return@tool ToolRun.Invalid("notes must be at most $MAX_NOTES characters")
            val now = ctx.now()
            val due = input.string("due")?.let { raw ->
                runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull() ?: return@tool ToolRun.Invalid("due must be an ISO-8601 date-time with an offset, or null")
            }
            if (due != null && (due.isBefore(now) || due.isAfter(now.plus(Duration.ofDays(366))))) return@tool ToolRun.Invalid("due must be in the next year")
            val allowed = db.read { tx -> CircleAuthority.allows(tx, ctx.actor, Action.ViewPlanner, Resource.CircleResource(CircleId(ctx.circleId.toString())), now) }
            if (!allowed) return@tool ToolRun.Denied("PlannerNotAvailable")
            val proposal = TaskProposal(UUID.randomUUID(), ctx.actor, ctx.circleId, title, notes, due, now.plus(PROPOSAL_TTL))
            proposals.save(proposal)
            val ref = ctx.card("proposal:${proposal.id}") { r ->
                AssistantCardDto.ProposedTask(r, now, proposal.id.toString(), title, notes, due, proposal.expiresAt)
            }
            ToolRun.Ok(buildJsonObject {
                put("status", "awaitingConfirmation")
                put("created", false)
                put("card", ref)
                put("note", "Nothing has been added. The person must tap Confirm on the card within 10 minutes.")
            })
        }
    )

    private val byName = all.associateBy { it.spec.name }

    fun named(name: String): AssistantTool? = byName[name]

    companion object {
        val PROPOSAL_TTL: Duration = Duration.ofMinutes(10)
        const val MAX_TITLE = 120
        const val MAX_NOTES = 500

        private fun schema(required: List<String> = emptyList(), properties: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties", properties)
            putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
            put("additionalProperties", false)
        }

        private fun tool(
            name: String,
            description: String,
            inputSchema: JsonObject = schema(),
            run: suspend (AssistantContext, JsonObject) -> ToolRun
        ): AssistantTool = object : AssistantTool {
            override val spec = ToolSpec(name, description, inputSchema)
            override suspend fun run(ctx: AssistantContext, input: JsonObject): ToolRun = run(ctx, input)
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull
    }
}
