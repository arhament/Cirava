package com.cirava.app.domain.circle

import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/** Provisional (UUID) until a backend assigns the durable identifier. */
@JvmInline
value class CircleId(val value: String) {
    init {
        require(value.isNotBlank()) { "CircleId must not be blank" }
    }
}

/**
 * Whether a circle is an ongoing relationship or bounded to an occasion.
 *
 * Expiry is part of the *kind*, not a nullable field on the circle: a temporary circle
 * cannot exist without an end, and a permanent one cannot acquire one by accident.
 */
sealed interface CircleKind {
    data object Permanent : CircleKind
    data class Temporary(val expiresAt: Instant) : CircleKind
}

enum class CircleLifecycle {
    Active,

    /** A temporary circle past its expiry. Terminal. Computed, never scheduled. */
    Expired,

    /** Dissolved by its owner. Terminal. */
    Dissolved
}

/**
 * A trusted relationship boundary. Not a group chat, not a list of users: the scope
 * inside which memberships exist and against which every permission is evaluated.
 */
data class Circle(
    val id: CircleId,
    val displayName: String,
    val kind: CircleKind,
    val createdBy: AccountId,
    val createdAt: Instant,
    val lifecycle: CircleLifecycle = CircleLifecycle.Active
) {
    init {
        require(displayName.isNotBlank()) { "Circle displayName must not be blank" }
        require(displayName.length <= MAX_NAME_LENGTH) { "Circle displayName too long" }
        if (kind is CircleKind.Temporary) {
            require(kind.expiresAt.isAfter(createdAt)) { "Temporary circle must expire after creation" }
        }
    }

    companion object {
        const val MAX_NAME_LENGTH = 60
    }
}

/**
 * Derives a circle's effective lifecycle from the clock. Pure, so expiry cannot
 * silently fail: it is recomputed on every read rather than depending on a timer that
 * might not fire.
 */
object CircleLifecyclePolicy {
    fun evaluate(circle: Circle, now: Instant): CircleLifecycle = when {
        circle.lifecycle == CircleLifecycle.Dissolved -> CircleLifecycle.Dissolved
        circle.lifecycle == CircleLifecycle.Expired -> CircleLifecycle.Expired
        circle.kind is CircleKind.Temporary && !now.isBefore(circle.kind.expiresAt) ->
            CircleLifecycle.Expired
        else -> CircleLifecycle.Active
    }

    fun isActive(circle: Circle, now: Instant): Boolean =
        evaluate(circle, now) == CircleLifecycle.Active
}
