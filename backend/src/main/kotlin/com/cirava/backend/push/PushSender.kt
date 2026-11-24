package com.cirava.backend.push

import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.ArrayDeque

/**
 * A wake-up for one phone (docs/adr/0035 §2, docs/adr/0036): the event's id and what it
 * is about. Nothing else is ever put in a push — no body, name, position, email or token.
 */
data class PushWakeUp(
    val eventId: String,
    val targetType: String,
    val targetId: String,
    /**
     * Whether the platform should wake a sleeping phone for it. Never sent to the phone. Google lowers
     * the priority of an app whose high-priority messages keep showing nothing, so a wake-up that will
     * not become a notification for this person — their own action, echoed to their own phone — must
     * not spend the priority a request for help depends on (2026-11-24).
     */
    val urgent: Boolean = true
) {
    fun toData(): Map<String, String> = mapOf(
        com.cirava.contract.v1.PushKeys.EVENT_ID to eventId,
        com.cirava.contract.v1.PushKeys.TARGET_TYPE to targetType,
        com.cirava.contract.v1.PushKeys.TARGET_ID to targetId
    )
}

sealed interface PushSendResult {
    data object Sent : PushSendResult
    /** The platform says this address is gone for good: forget the token. */
    data class DeadToken(val reason: String) : PushSendResult
    /** The platform could not take it now (quota, outage, our credentials): worth retrying. */
    data class Unavailable(val reason: String) : PushSendResult
}

/**
 * How long the platform may hold a wake-up for a phone it cannot reach. A call that is no longer ringing
 * is worthless; a request for help, a missed check-in or a message is still news the next morning. Until
 * 2026-11-24 everything was dropped after an hour, so a phone that was off for longer heard nothing until
 * somebody happened to open Cirava.
 */
object PushLifetimes {
    val CALL: java.time.Duration = java.time.Duration.ofSeconds(60)
    val GATHERING_SOON: java.time.Duration = java.time.Duration.ofHours(1)
    val NEWS: java.time.Duration = java.time.Duration.ofHours(24)

    fun of(targetType: String): java.time.Duration = when (targetType) {
        com.cirava.contract.v1.PushKeys.TARGET_CALL -> CALL
        com.cirava.contract.v1.PushKeys.TARGET_GATHERING_SOON -> GATHERING_SOON
        else -> NEWS
    }
}

/** The push platform boundary. The FCM implementation is the only real one; the local one records. */
interface PushSender {
    val name: String
    suspend fun send(token: String, wakeUp: PushWakeUp): PushSendResult
}

/**
 * Local profile only: keeps what would have been sent, per token, so the developer and
 * the device tests can read the exact wake-up a phone would have received without a
 * push platform in the loop. Tokens are keys here and never reach the log.
 */
class LocalPushSender(private val capacity: Int = 500) : PushSender {
    data class Recorded(val token: String, val wakeUp: PushWakeUp, val at: Instant)

    private val log = LoggerFactory.getLogger("cirava.push.local")
    private val sent = ArrayDeque<Recorded>()
    override val name = "local"

    override suspend fun send(token: String, wakeUp: PushWakeUp): PushSendResult {
        synchronized(sent) {
            sent.addLast(Recorded(token, wakeUp, Instant.now()))
            while (sent.size > capacity) sent.removeFirst()
        }
        log.info("push.sink event={} target={}", wakeUp.eventId, wakeUp.targetType)
        return PushSendResult.Sent
    }

    fun sentTo(token: String): List<Recorded> = synchronized(sent) { sent.filter { it.token == token } }
    fun clear() = synchronized(sent) { sent.clear() }
}

/** Staging without a push platform yet: registrations are accepted, wake-ups are counted and dropped, and the boot log says so. */
class DisabledPushSender : PushSender {
    override val name = "none"
    override suspend fun send(token: String, wakeUp: PushWakeUp): PushSendResult = PushSendResult.Sent
}
