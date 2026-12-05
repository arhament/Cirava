package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Safety over Cirava's own API (docs/adr/0045).
 *
 * **There is no coordinate on this wire, and there must never be one.** A safety record is
 * identifiers, times and states (ADR 0019): it says that somebody asked to be checked on, or that
 * they need attention, and not where they are. Where they are remains the location cloud's question
 * under its own separate grant, so a safety alert cannot become a way around a location decision.
 *
 * The one piece of free text is the subject's own note, and a journey's destination **label** — their
 * words, short, and shared deliberately.
 *
 * Nothing here escalates. There is no emergency-services field, no automatic anything, and no
 * external contact: Phase 16 synchronises the workflows ADR 0019 built and invents none.
 */
@Serializable
data class SafetySessionDto(
    val sessionId: String,
    val subjectId: String,
    val circleId: String,
    /** [SafetySessionKinds]. */
    val kind: String,
    /** A journey's destination in the subject's own words. Set exactly for a journey. */
    val journeyLabel: String? = null,
    /** The subject's own note about what they are doing. Theirs, and optional. */
    val note: String? = null,
    @Serializable(InstantIso::class) val createdAt: Instant,
    /** When they expect to be done: the deadline a missed check-in is measured against. */
    @Serializable(InstantIso::class) val expectedUntil: Instant,
    /** [SafetySessionStates]. */
    val state: String,
    @Serializable(InstantIso::class) val endedAt: Instant? = null,
    /**
     * When the miss was *observed*, which is not when the deadline passed. A phone that was off does
     * not make a miss retroactive, and the gap is shown rather than hidden.
     */
    @Serializable(InstantIso::class) val missedObservedAt: Instant? = null
)

@Serializable
data class SafetyAlertDto(
    val alertId: String,
    val subjectId: String,
    val circleId: String,
    /** [SafetyAlertCauses]. */
    val cause: String,
    /** The session a missed check-in came from. Set exactly for [SafetyAlertCauses.MISSED_CHECK_IN]. */
    val sessionId: String? = null,
    @Serializable(InstantIso::class) val createdAt: Instant,
    /** [SafetyAlertStates]. */
    val state: String,
    @Serializable(InstantIso::class) val resolvedAt: Instant? = null,
    /** [SafetyAlertResolutions]. */
    val resolution: String? = null,
    val acknowledgements: List<SafetyAcknowledgementDto> = emptyList(),
    /**
     * What the server can truthfully say about each audience member receiving it. An **absent**
     * entry means nothing has been attempted for that person, which says more honestly than a word
     * would ([SafetyDeliveryStatuses]).
     */
    val deliveries: Map<String, String> = emptyMap()
)

@Serializable
data class SafetyAcknowledgementDto(
    val accountId: String,
    @Serializable(InstantIso::class) val at: Instant
)

/** Start a check-in or a journey. Idempotent on the device's own id, so a retry is not a second one. */
@Serializable
data class StartSafetySessionRequest(
    val sessionId: String,
    /** [SafetySessionKinds]. */
    val kind: String,
    val journeyLabel: String? = null,
    val note: String? = null,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val expectedUntil: Instant,
    /**
     * A saved place on the subject's own phone that ends this session on arrival (Phase 18).
     *
     * The **id only**: the device keeps the coordinate, evaluates its own geofence and publishes
     * `PlaceEntered` naming the place, so a session can watch "home" without the server ever holding
     * where home is. Absent means the session ends only the old ways — confirmed, cancelled, or the
     * deadline passing.
     */
    val destinationPlaceId: String? = null,
    /**
     * A Phase 14 trip to watch instead. At most one of this and [destinationPlaceId]; two sources of
     * truth for "did they arrive" means the first to answer silently wins.
     */
    val tripId: String? = null
)

/** End one's own session: confirmed, or withdrawn. [SafetySessionStates], terminal values only. */
@Serializable
data class EndSafetySessionRequest(val state: String)

/** Raise an alert. Idempotent on the device's own id. */
@Serializable
data class RaiseSafetyAlertRequest(
    val alertId: String,
    /** [SafetyAlertCauses]. */
    val cause: String,
    /** Required for a missed check-in, absent otherwise. */
    val sessionId: String? = null,
    @Serializable(InstantIso::class) val createdAt: Instant
)

/** The subject says how it ended. [SafetyAlertResolutions]. */
@Serializable
data class ResolveSafetyAlertRequest(val resolution: String)

@Serializable
data class SafetyStateResponse(
    val circleId: String,
    val sessions: List<SafetySessionDto> = emptyList(),
    val alerts: List<SafetyAlertDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class SafetySessionResponse(
    val session: SafetySessionDto,
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class SafetyAlertResponse(
    val alert: SafetyAlertDto,
    @Serializable(InstantIso::class) val serverTime: Instant
)

// ---- vocabulary --------------------------------------------------------------------------------

object SafetySessionKinds {
    const val CHECK_IN = "CheckIn"
    const val JOURNEY = "Journey"
    val all = setOf(CHECK_IN, JOURNEY)
}

object SafetySessionStates {
    const val ACTIVE = "Active"
    const val COMPLETED = "Completed"
    const val CANCELLED = "Cancelled"
    const val MISSED = "Missed"
    val terminal = setOf(COMPLETED, CANCELLED, MISSED)
    val all = terminal + ACTIVE
}

object SafetyAlertCauses {
    const val MISSED_CHECK_IN = "MissedCheckIn"
    const val HELP_REQUESTED = "HelpRequested"
    const val ROUTE_DEVIATION = "RouteDeviation"
    val all = setOf(MISSED_CHECK_IN, HELP_REQUESTED, ROUTE_DEVIATION)
    /** Causes that name the session they came from. */
    val withSession = setOf(MISSED_CHECK_IN, ROUTE_DEVIATION)
}

object SafetyAlertStates {
    const val OPEN = "Open"
    const val ACKNOWLEDGED = "Acknowledged"
    const val RESOLVED = "Resolved"
    val all = setOf(OPEN, ACKNOWLEDGED, RESOLVED)
}

object SafetyAlertResolutions {
    const val CONFIRMED_OKAY = "ConfirmedOkay"
    const val WITHDRAWN = "Withdrawn"
    val all = setOf(CONFIRMED_OKAY, WITHDRAWN)
}

object SafetyDeliveryStatuses {
    const val SENT = "Sent"
    const val DELIVERED = "Delivered"
    const val ACKNOWLEDGED = "Acknowledged"
    const val FAILED = "Failed"
    val all = setOf(SENT, DELIVERED, ACKNOWLEDGED, FAILED)
}

/** Why a safety call was refused. Finer than the HTTP code, and free of internal detail. */
object SafetyReasons {
    const val SESSION_NOT_FOUND = "SafetySessionNotFound"
    const val ALERT_NOT_FOUND = "SafetyAlertNotFound"
    const val NOT_THE_SUBJECT = "NotTheSubject"
    const val INVALID_TRANSITION = "InvalidTransition"
    const val MALFORMED = "Malformed"
}

object SafetyLimits {
    /** One read of a circle's safety state. Bounded, because a circle's history is not a feed. */
    const val MAX_RECORDS = 100

    /** How many overdue sessions one upkeep pass notices. Bounded so a backlog cannot stall a pass. */
    const val MAX_SWEEP = 200

    /**
     * How long a finished safety record survives before the sweep drops it.
     *
     * A safety record answers "does somebody need attention right now". Afterwards it is a record of
     * somebody's day, which this product does not keep.
     */
    const val RETENTION_HOURS = 72L
}

// ---- emergency contacts (Phase 18, 18-C) -------------------------------------------------------

/**
 * One emergency contact as the owner sees it.
 *
 * [phone] and [email] are the owner's own note of how to reach somebody, returned only to the owner —
 * these routes are the only place in the API that answers with them, and no other account can read
 * this shape for anybody else.
 */
@Serializable
data class EmergencyContactDto(
    val contactId: String,
    /** The contact's Cirava account, when they have one. Absent for somebody who does not use Cirava. */
    val accountId: String? = null,
    val displayName: String,
    val phone: String? = null,
    val email: String? = null,
    val position: Int,
    /** [EmergencyContactVerifications]. */
    val verification: String,
    @Serializable(InstantIso::class) val verifiedAt: Instant? = null,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val updatedAt: Instant,
    /** This contact's address asked Cirava to stop emailing it (5 Dec 2026), so email won't reach them. */
    val emailStopped: Boolean = false
)

@Serializable
data class EmergencyContactsResponse(
    val contacts: List<EmergencyContactDto>,
    /** What this deployment can actually do, so the app never offers a channel it has no provider for. */
    val smsAvailable: Boolean,
    @Serializable(InstantIso::class) val serverTime: Instant,
    /** Whether this deployment emails contacts who don't use Cirava (5 Dec 2026). Absent from older servers: false. */
    val emailAvailable: Boolean = false
)

@Serializable
data class EmergencyContactResponse(
    val contact: EmergencyContactDto,
    @Serializable(InstantIso::class) val serverTime: Instant
)

/** Idempotent on the client's own [contactId], like every other create in this API. */
@Serializable
data class AddEmergencyContactRequest(
    val contactId: String,
    val displayName: String,
    val phone: String? = null,
    val email: String? = null,
    /** Their Cirava account, if the owner picked somebody who uses it. Grants only the possibility of verification. */
    val accountId: String? = null
)

/** Absent fields are left alone; an explicitly empty string clears a channel. */
@Serializable
data class EditEmergencyContactRequest(
    val displayName: String? = null,
    val phone: String? = null,
    val email: String? = null
)

/** Exactly the owner's contacts, once each, in the order they want them tried. */
@Serializable
data class ReorderEmergencyContactsRequest(val orderedIds: List<String>)

/** The contact's own answer. Only the linked account may send it. */
@Serializable
data class AnswerEmergencyContactRequest(val accept: Boolean, val ownerId: String)

/**
 * Somebody listed you as an emergency contact and asked you to confirm (recovery audit R10).
 *
 * Who asked and when — never what they wrote down about you. [ownerId] is an account id: the app
 * names them from the circles it shares with them, or says honestly that it cannot.
 */
@Serializable
data class IncomingContactRequestDto(
    val contactId: String,
    val ownerId: String,
    @Serializable(InstantIso::class) val askedAt: Instant
)

@Serializable
data class IncomingContactRequestsResponse(
    val requests: List<IncomingContactRequestDto>,
    @Serializable(InstantIso::class) val serverTime: Instant
)

/**
 * An alert that reached *you* because somebody listed you as an emergency contact (recovery audit R9).
 *
 * Deliberately smaller than [SafetyAlertDto]: no circle, no acknowledgements, no other people's
 * delivery states. A contact is not in the circle and learns only that this person needs them, when,
 * and whether it has since been resolved. No coordinate, as everywhere in safety.
 */
@Serializable
data class ContactAlertDto(
    val alertId: String,
    val subjectId: String,
    /** [SafetyAlertCauses]. */
    val cause: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    /** [SafetyAlertStates]. */
    val state: String,
    @Serializable(InstantIso::class) val resolvedAt: Instant? = null
)

@Serializable
data class ContactAlertsResponse(
    val alerts: List<ContactAlertDto>,
    @Serializable(InstantIso::class) val serverTime: Instant
)

object EmergencyContactVerifications {
    const val UNVERIFIED = "Unverified"
    const val PENDING = "Pending"
    const val VERIFIED = "Verified"
    const val DECLINED = "Declined"
}

object EmergencyContactLimits {
    const val MAX_CONTACTS = 20
}

/**
 * The one translation between a domain [com.cirava.app.domain.safety.SafetyAlertCause] and the wire
 * (docs/adr/0047). Every reader and writer -- routes, store, gateways -- goes through here. Before it
 * each site had its own `if (MissedCheckIn) ... else HelpRequested`, which is how a third cause would
 * have been silently reported to a family as a request for help.
 */
object SafetyCauseWire {
    fun name(cause: com.cirava.app.domain.safety.SafetyAlertCause): String = when (cause) {
        is com.cirava.app.domain.safety.SafetyAlertCause.MissedCheckIn -> SafetyAlertCauses.MISSED_CHECK_IN
        com.cirava.app.domain.safety.SafetyAlertCause.HelpRequested -> SafetyAlertCauses.HELP_REQUESTED
        is com.cirava.app.domain.safety.SafetyAlertCause.RouteDeviation -> SafetyAlertCauses.ROUTE_DEVIATION
    }

    /** Null for an unknown name, or a session-bound cause without its session: never a guess. */
    fun parse(name: String, sessionId: String?): com.cirava.app.domain.safety.SafetyAlertCause? = when (name) {
        SafetyAlertCauses.HELP_REQUESTED -> com.cirava.app.domain.safety.SafetyAlertCause.HelpRequested
        SafetyAlertCauses.MISSED_CHECK_IN -> sessionId?.takeIf { it.isNotBlank() }?.let {
            com.cirava.app.domain.safety.SafetyAlertCause.MissedCheckIn(com.cirava.app.domain.safety.SafetySessionId(it))
        }
        SafetyAlertCauses.ROUTE_DEVIATION -> sessionId?.takeIf { it.isNotBlank() }?.let {
            com.cirava.app.domain.safety.SafetyAlertCause.RouteDeviation(com.cirava.app.domain.safety.SafetySessionId(it))
        }
        else -> null
    }
}
