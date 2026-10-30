package com.cirava.backend.notifications

import io.ktor.client.HttpClient
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory

/**
 * SMS to emergency contacts who don't use Cirava, through Twilio's Messages API (2010-04-01).
 * Configured by the environment only (`CIRAVA_SMS_PROVIDER=twilio`, `TWILIO_ACCOUNT_SID`,
 * `TWILIO_AUTH_TOKEN`, `TWILIO_FROM`); the token is a backend secret and never logged.
 *
 * "Accepted" means Twilio took responsibility, never that the phone received it (see
 * [SmsSendResult.Accepted]). A number Twilio says is invalid or has opted out is a permanent
 * failure; Twilio being slow, rate-limited or refusing our credentials is retried, because an
 * emergency message must not be abandoned over something the operator can fix.
 */
class TwilioSmsProvider(
    private val accountSid: String,
    private val authToken: String,
    /** A sending number (+E.164) or a Messaging Service SID (`MG…`). */
    private val from: String,
    private val http: HttpClient,
    private val baseUrl: String = "https://api.twilio.com"
) : TransactionalSmsProvider {
    private val log = LoggerFactory.getLogger(TwilioSmsProvider::class.java)
    private val json = Json { ignoreUnknownKeys = true }
    override val name = "twilio"

    override fun toString() = "TwilioSmsProvider(accountSid=$accountSid, from=$from, authToken=<redacted>)"

    override suspend fun send(message: SmsMessage): SmsSendResult {
        val response = try {
            http.submitForm("$baseUrl/2010-04-01/Accounts/$accountSid/Messages.json", parameters {
                append("To", message.to)
                append(if (from.startsWith("MG")) "MessagingServiceSid" else "From", from)
                append("Body", message.text)
            }) { basicAuth(accountSid, authToken) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SmsSendResult.RetryableFailure("transport: ${e::class.simpleName}")
        }
        val status = response.status.value
        val body = runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull()
        if (status in 200..299) return SmsSendResult.Accepted(body?.get("sid")?.jsonPrimitive?.contentOrNull)
        val code = body?.get("code")?.jsonPrimitive?.intOrNull
        // Status and Twilio's code only: never the number, never the text.
        log.info("sms.twilio status={} code={}", status, code)
        return when {
            code in PERMANENT_CODES -> SmsSendResult.PermanentFailure("twilio $code")
            status == 429 || status >= 500 -> SmsSendResult.RetryableFailure("twilio $status")
            status == 401 || status == 403 -> SmsSendResult.RetryableFailure("twilio credentials ($status)")
            status == 400 -> SmsSendResult.PermanentFailure("twilio ${code ?: status}")
            else -> SmsSendResult.RetryableFailure("twilio $status")
        }
    }

    companion object {
        /**
         * Twilio error codes that no retry will fix: invalid "To" number (21211), not a mobile number
         * (21614), unsubscribed recipient (21610), unreachable region (21408), blocked (21612).
         */
        val PERMANENT_CODES = setOf(21211, 21408, 21610, 21612, 21614)
    }
}
