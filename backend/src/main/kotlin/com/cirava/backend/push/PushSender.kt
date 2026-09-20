package com.cirava.backend.push

import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.ArrayDeque

/**
 * A wake-up for one phone (docs/adr/0035 §2, docs/adr/0036): the event's id and what it
 * is about. Nothing else is ever put in a push — no body, name, position, email or token.
 */
data class PushWakeUp(val eventId: String, val targetType: String, val targetId: String) {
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
