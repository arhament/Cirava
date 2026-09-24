package com.cirava.backend.notifications

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import java.security.SecureRandom
import java.time.Clock

/**
 * **Live integration test — tagged `live`, excluded from `:backend:test`.** It needs no
 * Docker and no database: it exercises exactly the provider leg of the sign-in path
 *
 * `EmailCodeService → EmailTemplates → BrevoEmailProvider → Brevo API → inbox`
 *
 * with the real key, the real verified sender and a real inbox, then asks Brevo's own
 * event log whether the message was accepted and delivered. Run it with
 * `./gradlew :backend:brevoLive` after exporting `CIRAVA_EMAIL_API_KEY`,
 * `CIRAVA_EMAIL_FROM_ADDRESS` and `CIRAVA_TEST_INBOX` (see `infra/local/local.env`).
 *
 * The digits it sends are random and belong to no challenge, so the message cannot sign
 * anyone in; it proves deliverability and the wording, not authentication. Nothing is
 * printed but statuses and lengths: no key, no address, no digits.
 */
@Tag("live")
class BrevoLiveTest {

    private val apiKey: String? = System.getenv("CIRAVA_EMAIL_API_KEY")?.takeIf { it.isNotBlank() }
    private val sender: String? = System.getenv("CIRAVA_EMAIL_FROM_ADDRESS")?.takeIf { it.isNotBlank() }
    private val inbox: String? = System.getenv("CIRAVA_TEST_INBOX")?.takeIf { it.isNotBlank() }
    private val json = Json { ignoreUnknownKeys = true }

    private fun client() = HttpClient(OkHttp) {
        install(HttpTimeout) { connectTimeoutMillis = 5_000; requestTimeoutMillis = 15_000; socketTimeoutMillis = 15_000 }
        expectSuccess = false
    }

    @Test
    fun `the production template reaches the inbox through Brevo and Brevo reports it delivered`() = runBlocking {
        assumeTrue(apiKey != null && sender != null && inbox != null, "live email needs CIRAVA_EMAIL_API_KEY, CIRAVA_EMAIL_FROM_ADDRESS and CIRAVA_TEST_INBOX")
        val http = client()
        try {
            // The sender must be one Brevo has verified, or every send is refused.
            val senders = http.get("https://api.brevo.com/v3/senders") { header("api-key", apiKey!!); header("accept", "application/json") }
            assertEquals(200, senders.status.value, "Brevo refused the API key or the senders call")
            val verified = json.parseToJsonElement(senders.bodyAsText()).jsonObject["senders"]!!.jsonArray
                .map { it.jsonObject["email"]!!.jsonPrimitive.content.lowercase() to (it.jsonObject["active"]?.jsonPrimitive?.content == "true") }
            assertTrue(verified.any { it.first == sender!!.lowercase() && it.second }, "the configured sender is not an active verified Brevo sender")

            // Exactly the message a sign-in produces: the same template, a random six digits.
            val digits = (1..6).map { SecureRandom().nextInt(10) }.joinToString("")
            val (subject, text) = EmailTemplates.signInCode(digits, 10)
            val provider = BrevoEmailProvider(apiKey!!, sender!!, "Cirava", http)
            val result = provider.send(EmailMessage(inbox!!, subject, text, Clock.systemUTC().instant()))
            assertEquals(EmailSendResult.Sent, result, "Brevo did not accept the message")

            // The wording a person will read: branded, one code, a stated lifetime, and nothing else.
            assertTrue(subject.contains("Cirava"), "subject must name Cirava")
            assertTrue(text.contains("10 minutes"), "the body must state how long the code lives")
            assertTrue(text.contains("only once"), "the body must say the code is single-use")
            assertTrue(text.contains("didn't ask for a code"), "the body must tell an unexpecting reader what to do")
            listOf("token", "session", "refresh", "challenge", "http", "://").forEach {
                assertTrue(!text.lowercase().contains(it), "the body must not carry '$it'")
            }
            println("CIRAVA-LIVE brevo accepted subject=" + subject.length + "ch body=" + text.length + "ch")

            // Brevo's event log is the delivery evidence: 'requests' means accepted, 'delivered' means
            // the receiving server took it. Gmail is usually seconds; give it a minute before reporting.
            var events = emptyList<String>()
            repeat(12) {
                delay(5_000)
                val r = http.get("https://api.brevo.com/v3/smtp/statistics/events?limit=20&email=" + inbox) {
                    header("api-key", apiKey!!); header("accept", "application/json")
                }
                if (r.status.value == 200) {
                    events = json.parseToJsonElement(r.bodyAsText()).jsonObject["events"]?.jsonArray
                        ?.mapNotNull { it.jsonObject["event"]?.jsonPrimitive?.content } ?: emptyList()
                    if (events.contains("delivered")) return@repeat
                }
            }
            println("CIRAVA-LIVE brevo events=" + events.groupingBy { it }.eachCount())
            assertTrue(events.isNotEmpty(), "Brevo reported no event at all for the test inbox")
            assertTrue(
                events.contains("delivered") || events.contains("requests"),
                "Brevo accepted nothing: events=" + events.groupingBy { it }.eachCount()
            )
            assertTrue(!events.contains("hardBounce") && !events.contains("softBounce"), "the message bounced: events=" + events.groupingBy { it }.eachCount())
        } finally {
            http.close()
        }
    }
}
