package com.cirava.backend.notifications

import java.time.Instant

/**
 * Carrying a safety message to somebody who is not a Cirava user (Phase 18, 18-C).
 *
 * Modelled on [TransactionalEmailProvider] on purpose — same shape, same sink-for-tests pattern, same
 * rule that the provider is chosen by configuration and never by code. The one deliberate difference
 * is [SmsSendResult], which distinguishes a failure worth retrying from one that never will be,
 * because an emergency message that stops at the first network blip is not much of a safety net and
 * one that retries a wrong number forever is just noise.
 */
data class SmsMessage(
    /** As the owner typed it. Cirava does not normalise numbers; see `EmergencyContact`. */
    val to: String,
    val text: String,
    val sentAt: Instant
) {
    init {
        require(to.isNotBlank()) { "An SMS needs a recipient" }
        require(text.isNotBlank() && text.length <= MAX_TEXT) { "Invalid SMS body" }
    }

    companion object {
        /**
         * One segment of GSM-7 is 160 characters and a concatenated message costs more and arrives
         * less reliably. A safety message that does not fit in one segment is a safety message that
         * was written wrong.
         */
        const val MAX_TEXT = 160
    }
}

sealed interface SmsSendResult {
    /**
     * The provider accepted it. **This is not delivery.** It means responsibility has moved to the
     * carrier, and [providerRef] is the handle a later receipt or callback will use to say what
     * actually happened — which is the only thing that may ever move a row to `Delivered`.
     */
    data class Accepted(val providerRef: String?) : SmsSendResult

    /** Worth trying again: a timeout, a 5xx, a rate limit. The attempt is recorded, not abandoned. */
    data class RetryableFailure(val reason: String) : SmsSendResult

    /**
     * Will never succeed: a malformed number, a blocked recipient, a refused account. Retrying wastes
     * the window in which somebody needed help.
     */
    data class PermanentFailure(val reason: String) : SmsSendResult

    /**
     * No SMS provider is configured on this deployment.
     *
     * Deliberately **not** a failure. A failure reads as "we tried and it did not work"; this means
     * nobody tried, because nothing could. It maps to `AwaitingRemoteCapability`, the status this
     * codebase already uses for exactly this situation in safety deliveries, and the UI must say so
     * rather than implying an attempt.
     */
    data object NoProvider : SmsSendResult
}

interface TransactionalSmsProvider {
    /** A name for logs and diagnostics. Never a credential. */
    val name: String

    suspend fun send(message: SmsMessage): SmsSendResult
}

/** The honest default: no provider, so nothing is sent and nothing pretends otherwise. */
object NoSmsProvider : TransactionalSmsProvider {
    override val name = "none"
    override suspend fun send(message: SmsMessage) = SmsSendResult.NoProvider
}

/**
 * The deterministic sink used by tests, mirroring [LocalSinkEmailProvider].
 *
 * It records what *would* have been sent and answers `Accepted`. That is the honest answer for a
 * sink: a provider accepted it. It never answers `Delivered`, because a sink has no carrier behind
 * it and a test that could fake delivery would hide the one invariant this feature turns on.
 */
class LocalSinkSmsProvider(private val capacity: Int = 100) : TransactionalSmsProvider {
    override val name = "local-sink"

    private val lock = Any()
    private val sent = ArrayDeque<SmsMessage>()

    /** Scripted answers, so a test can exercise a retryable failure without a flaky network. */
    @Volatile
    var nextResult: ((SmsMessage) -> SmsSendResult)? = null

    override suspend fun send(message: SmsMessage): SmsSendResult {
        nextResult?.let { script ->
            val scripted = script(message)
            // A refusal is still an attempt worth seeing in a test's assertions.
            synchronized(lock) { record(message) }
            return scripted
        }
        synchronized(lock) { record(message) }
        return SmsSendResult.Accepted(providerRef = "sink-${message.hashCode()}")
    }

    private fun record(message: SmsMessage) {
        sent.addLast(message)
        while (sent.size > capacity) sent.removeFirst()
    }

    fun all(): List<SmsMessage> = synchronized(lock) { sent.toList() }
    fun to(number: String): List<SmsMessage> = all().filter { it.to == number }
    fun clear() = synchronized(lock) { sent.clear(); nextResult = null }
}
