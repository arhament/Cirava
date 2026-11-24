package com.cirava.contract.v1

import kotlinx.serialization.Serializable

/*
 * Push contract (docs/adr/0036).
 *
 * A device registers the token its push platform gave it against the session it is
 * signed in with; the server keeps one token per session and drops it when the session
 * ends or the platform reports it dead. A push carries a wake-up only — an event id and
 * what it is about — never a body, a name, a position or a secret (docs/adr/0035 §2);
 * the phone fetches the fact over an authenticated call.
 */

/** `PUT /v1/push/token`: the token this device holds right now, for the current session. */
@Serializable
data class PushTokenRequest(
    /** The push platform; only [PushPlatforms.FCM] exists. */
    val platform: String,
    /** 1–4096 chars as the platform issued it. Never logged by the server. */
    val token: String
)

object PushPlatforms {
    const val FCM = "fcm"
}

/**
 * The data keys of every push message (an FCM data-only message; no notification
 * block, so the app decides what, if anything, to show after fetching the fact).
 */
object PushKeys {
    const val EVENT_ID = "eventId"
    const val TARGET_TYPE = "targetType"
    const val TARGET_ID = "targetId"
    /** `targetType` for anything about a circle: the phone refreshes its circles. */
    const val TARGET_CIRCLE = "circle"

    /**
     * `targetType` for a conversation: the phone syncs that conversation and shows a notification if
     * it is warranted (docs/adr/0045).
     *
     * The id is all that travels. A push payload never carries a message body — a notification is
     * composed on the device from what it then reads, authorised, so a payload that leaked to a log,
     * a crash report or a platform service discloses that something happened and not what.
     */
    const val TARGET_CONVERSATION = "conversation"

    /**
     * `targetType` for a circle's safety state: the phone reads `GET /v1/circles/{id}/safety` and
     * shows what it is entitled to (a request for help, a missed check-in, an acknowledgement).
     *
     * Its own target rather than [TARGET_CIRCLE] because the two refreshes are different reads and
     * the safety one must never be skipped: a help request that waited for the next circle refresh
     * is a help request nobody saw. The id is the circle; nothing about the person travels.
     */
    const val TARGET_SAFETY = "safety"

    /**
     * `targetType` for "somebody asked you to be their emergency contact": the phone reads
     * `GET /v1/safety/contact-requests`. The id is the contact row; who asked is read, not carried.
     */
    const val TARGET_CONTACT_REQUEST = "contact-request"

    /**
     * `targetType` for "somebody who listed you as an emergency contact needs you": the phone reads
     * `GET /v1/safety/contact-alerts`. The id is the alert; who and why are read, not carried.
     */
    const val TARGET_CONTACT_ALERT = "contact-alert"

    /**
     * `targetType` for "a call to you started, or stopped ringing" (docs/adr/0050): the phone reads
     * `GET /v1/calls/{id}`. The id is the call; who is calling and the offer are read, not carried.
     */
    const val TARGET_CALL = "call"

    /*
     * The planner (docs/adr/0044). Before these existed a gathering, an announcement or a reminder
     * reached only phones whose realtime socket happened to be open at that moment: nobody else was
     * ever told that dinner had been planned. Each target names what happened, because the phone
     * cannot tell a new gathering from an edited one by reading it, and the id is the gathering's
     * (or, for an announcement, the circle's). The title, the venue and the words still never
     * travel: the phone reads the gathering through the authorised route and the notification says
     * only that something happened in which circle.
     */

    /** A gathering was created that this person can see, or they were invited to one. Id: the gathering. */
    const val TARGET_GATHERING_INVITED = "gathering-invited"

    /** A gathering this person can see was edited. Id: the gathering. */
    const val TARGET_GATHERING_CHANGED = "gathering-changed"

    /** A gathering this person can see was called off. Id: the gathering. */
    const val TARGET_GATHERING_CANCELLED = "gathering-cancelled"

    /** A gathering this person is coming to (or hosting) starts within the reminder lead. Id: the gathering. */
    const val TARGET_GATHERING_SOON = "gathering-soon"

    /** Somebody posted an announcement in a circle. Id: the circle. */
    const val TARGET_ANNOUNCEMENT = "announcement"

    /** Somebody gave this person a task in a circle. Id: the circle; which task is read, not carried. */
    const val TARGET_TASK_ASSIGNED = "task-assigned"

    /**
     * One of this person's automations, or one in a circle of theirs, did what it was told to. Id: the
     * automation. Which one, and whether this person may know, is read through the authorised routes.
     */
    const val TARGET_AUTOMATION = "automation"

    /**
     * Wake-ups that also go over an open connection. Messages, calls and the planner have frames of their own;
     * an automation is announced once, by the push. These are re-read rather than announced, so hearing twice is harmless.
     */
    val LIVE_TARGETS: Set<String> = setOf(TARGET_CIRCLE, TARGET_SAFETY, TARGET_CONTACT_REQUEST, TARGET_CONTACT_ALERT)

    /** Every planner target, so a phone can tell a planner wake-up from anything else at a glance. */
    val PLANNER_TARGETS: Set<String> = setOf(
        TARGET_GATHERING_INVITED, TARGET_GATHERING_CHANGED, TARGET_GATHERING_CANCELLED,
        TARGET_GATHERING_SOON, TARGET_ANNOUNCEMENT, TARGET_TASK_ASSIGNED
    )
}
