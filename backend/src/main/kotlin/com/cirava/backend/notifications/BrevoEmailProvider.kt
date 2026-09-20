package com.cirava.backend.notifications

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory

/**
 * Transactional email through Brevo's REST API (docs/adr/0036): the free allowance
 * sends from a verified sender address without a domain, which is what the hosted
 * environment has until a domain is bought. The API key is a secret from the
 * environment; the log carries the status and Brevo's error code, never an address,
 * a subject or a body.
 */
class BrevoEmailProvider(
    private val apiKey: String,
    private val fromAddress: String,
    private val fromName: String,
    private val http: HttpClient,
    private val endpoint: String = "https://api.brevo.com/v3/smtp/email"
) : TransactionalEmailProvider {
    private val log = LoggerFactory.getLogger(BrevoEmailProvider::class.java)
    private val json = Json { ignoreUnknownKeys = true }
    override val name = "brevo"

    override suspend fun send(message: EmailMessage): EmailSendResult {
        val body = buildJsonObject {
            putJsonObject("sender") { put("name", fromName); put("email", fromAddress) }
            putJsonArray("to") { addJsonObject { put("email", message.to) } }
            put("subject", message.subject)
            put("textContent", message.text)
            putJsonArray("tags") { add("cirava-transactional") }
        }
        val response = try {
            http.post(endpoint) {
                header("api-key", apiKey)
                header("accept", "application/json")
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            log.warn("email.brevo transport={}", e::class.simpleName)
            return EmailSendResult.Failed("transport: ${e::class.simpleName}")
        }
        val status = response.status.value
        if (status in 200..299) { log.info("email.brevo status={}", status); return EmailSendResult.Sent }
        val code = runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject["code"]?.jsonPrimitive?.content }.getOrNull()
        log.warn("email.brevo status={} code={}", status, code)
        return EmailSendResult.Failed(code ?: status.toString())
    }
}
