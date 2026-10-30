package com.cirava.backend.notifications

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URLDecoder
import java.time.Instant
import java.util.Base64

/** Twilio's Messages API as the provider must speak it, against a server the test controls. */
class TwilioSmsProviderTest {
    private val message = SmsMessage("+923001234567", "Sana asked for help in Cirava.", Instant.EPOCH)
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private fun provider(status: HttpStatusCode, body: String, seen: MutableList<Pair<String, String>> = mutableListOf(), from: String = "+15005550006") =
        TwilioSmsProvider("AC_test", "token_test", from, HttpClient(MockEngine { request ->
            seen += request.url.encodedPath to String(request.body.toByteArray())
            seen += "auth" to (request.headers[HttpHeaders.Authorization] ?: "")
            respond(body, status, json)
        }))

    @Test
    fun aMessageIsPostedToTheAccount_withBasicAuth_andTwilioSidIsTheReference() = runBlocking {
        val seen = mutableListOf<Pair<String, String>>()
        val result = provider(HttpStatusCode.Created, """{"sid":"SM123","status":"queued"}""", seen).send(message)
        assertEquals(SmsSendResult.Accepted("SM123"), result)
        assertEquals("/2010-04-01/Accounts/AC_test/Messages.json", seen[0].first)
        val form = URLDecoder.decode(seen[0].second, "UTF-8")
        assertTrue(form.contains("To=+923001234567") && form.contains("From=+15005550006") && form.contains("Body=Sana asked for help in Cirava."))
        assertEquals("Basic " + Base64.getEncoder().encodeToString("AC_test:token_test".toByteArray()), seen[1].second)
    }

    @Test
    fun aMessagingServiceSid_isSentAsMessagingServiceSid() = runBlocking {
        val seen = mutableListOf<Pair<String, String>>()
        provider(HttpStatusCode.Created, """{"sid":"SM1"}""", seen, from = "MG0123").send(message)
        assertTrue(URLDecoder.decode(seen[0].second, "UTF-8").contains("MessagingServiceSid=MG0123"))
    }

    @Test
    fun aBadNumber_isPermanent_whileOutagesAndCredentialsAreRetried() = runBlocking {
        assertEquals(SmsSendResult.PermanentFailure("twilio 21211"), provider(HttpStatusCode.BadRequest, """{"code":21211,"message":"Invalid To"}""").send(message))
        assertEquals(SmsSendResult.PermanentFailure("twilio 21610"), provider(HttpStatusCode.BadRequest, """{"code":21610}""").send(message))
        assertTrue(provider(HttpStatusCode.TooManyRequests, """{"code":20429}""").send(message) is SmsSendResult.RetryableFailure)
        assertTrue(provider(HttpStatusCode.ServiceUnavailable, "").send(message) is SmsSendResult.RetryableFailure)
        assertTrue(provider(HttpStatusCode.Unauthorized, """{"code":20003}""").send(message) is SmsSendResult.RetryableFailure)
    }

    @Test
    fun theTokenNeverAppearsInTheProvidersDescription() {
        assertFalse(TwilioSmsProvider("AC_test", "secret-token", "+1", HttpClient(MockEngine { respond("") })).toString().contains("secret-token"))
    }
}
