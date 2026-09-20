package com.cirava.backend.notifications

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.content.TextContent
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/** The hosted email provider against a scripted Brevo (docs/adr/0036): the right call, and every answer honest. */
class BrevoEmailProviderTest {
    private val message = EmailMessage("person@example.com", "Your Cirava sign-in code", "Your Cirava sign-in code is 123456.", Instant.parse("2026-09-19T12:00:00Z"))

    private fun brevo(status: HttpStatusCode, body: String, capture: MutableList<Pair<Map<String, String>, String>> = mutableListOf()): Pair<BrevoEmailProvider, MutableList<Pair<Map<String, String>, String>>> {
        val engine = MockEngine { request ->
            assertEquals("api.brevo.com", request.url.host)
            assertEquals("/v3/smtp/email", request.url.encodedPath)
            capture += request.headers.entries().associate { it.key to it.value.joinToString() } to (request.body as TextContent).text
            respond(body, status, headersOf("Content-Type", "application/json"))
        }
        return BrevoEmailProvider("xkeysib-test", "hello@cirava.example", "Cirava", HttpClient(engine) { expectSuccess = false }) to capture
    }

    @Test
    fun `a send carries the key in its header and the message as Brevo expects`() = runBlocking {
        val (provider, calls) = brevo(HttpStatusCode.Created, """{"messageId":"<1@smtp-relay.mailin.fr>"}""")
        assertEquals(EmailSendResult.Sent, provider.send(message))
        val (headers, body) = calls.single()
        assertEquals("xkeysib-test", headers["api-key"])
        val o = Json.parseToJsonElement(body).jsonObject
        assertEquals("hello@cirava.example", o["sender"]!!.jsonObject["email"]!!.jsonPrimitive.content)
        assertEquals("Cirava", o["sender"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("person@example.com", o["to"]!!.jsonArray.single().jsonObject["email"]!!.jsonPrimitive.content)
        assertEquals(message.subject, o["subject"]!!.jsonPrimitive.content)
        assertEquals(message.text, o["textContent"]!!.jsonPrimitive.content)
        assertTrue("htmlContent" !in o.keys, "plain text only: nothing to track, nothing to render wrong")
    }

    @Test
    fun `a refusal is reported with Brevo's code, never as sent`() = runBlocking {
        val (unauthorized, _) = brevo(HttpStatusCode.Unauthorized, """{"code":"unauthorized","message":"Key not found"}""")
        assertEquals(EmailSendResult.Failed("unauthorized"), unauthorized.send(message))
        val (limited, _) = brevo(HttpStatusCode.TooManyRequests, "")
        assertEquals(EmailSendResult.Failed("429"), limited.send(message))
        val down = BrevoEmailProvider("k", "hello@cirava.example", "Cirava", HttpClient(MockEngine { throw java.io.IOException("connection reset") }) { expectSuccess = false })
        assertEquals(EmailSendResult.Failed("transport: IOException"), down.send(message))
    }
}
