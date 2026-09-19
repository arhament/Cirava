package com.cirava.backend.notifications

import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.ArrayDeque

/**
 * Transactional email (docs/adr/0033): the one way a verification code reaches a
 * person. The provider is a boundary so the free-tier service chosen in 11e is a
 * configuration change; locally the sink keeps messages in memory for the developer
 * and the device tests, and the log never carries a code.
 */
data class EmailMessage(val to: String, val subject: String, val text: String, val sentAt: Instant)

sealed interface EmailSendResult {
    data object Sent : EmailSendResult
    data class Failed(val reason: String) : EmailSendResult
}

interface TransactionalEmailProvider {
    val name: String
    suspend fun send(message: EmailMessage): EmailSendResult
}

/** Local profile only: holds the last [capacity] messages so a code can be read without a mailbox. */
class LocalSinkEmailProvider(private val capacity: Int = 100) : TransactionalEmailProvider {
    private val log = LoggerFactory.getLogger("cirava.email.local")
    private val messages = ArrayDeque<EmailMessage>()
    override val name = "local"

    override suspend fun send(message: EmailMessage): EmailSendResult {
        synchronized(messages) {
            messages.addLast(message)
            while (messages.size > capacity) messages.removeFirst()
        }
        // The address and the body stay out of the log; only the fact of a send.
        log.info("email.sink subject={}", message.subject)
        return EmailSendResult.Sent
    }

    fun messagesFor(address: String): List<EmailMessage> = synchronized(messages) { messages.filter { it.to == address } }
    fun clear() = synchronized(messages) { messages.clear() }
}

object EmailTemplates {
    fun signInCode(code: String, minutes: Long): Pair<String, String> =
        "Your Cirava sign-in code" to
            "Your Cirava sign-in code is $code. It works for $minutes minutes and only once.\n\n" +
            "If you didn't ask for a code, you can ignore this email — nobody can sign in without it."
}
