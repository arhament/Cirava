package com.cirava.backend.assistant

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The Gemini adapter against a local stand-in for `generateContent` (docs/adr/0055).
 *
 * No real call is made here. What this proves is the half that is ours: the request we send (key in
 * a header, system instruction, converted tool schemas, the replayed model turn with its thought
 * signature, function responses with their names and ids) and how the documented response shapes are
 * read back (function calls, a final answer, safety stops, the output limit, a blocked prompt, errors).
 */
class GeminiAssistantModelTest {

    private data class Seen(val path: String, val query: String?, val headers: Map<String, String>, val body: JsonObject)

    private val seen = ConcurrentLinkedQueue<Seen>()
    private val replies = ArrayDeque<Pair<Int, String>>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            seen += Seen(
                exchange.requestURI.path, exchange.requestURI.query,
                exchange.requestHeaders.mapKeys { it.key.lowercase() }.mapValues { it.value.joinToString(",") },
                Json.parseToJsonElement(body).jsonObject
            )
            val (status, response) = synchronized(replies) { replies.removeFirst() }
            val bytes = response.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    private val http = HttpClient(CIO) { install(HttpTimeout); expectSuccess = false }
    private val model = GeminiAssistantModel(
        http, "test-key-not-real", "gemini-3.5-flash-lite",
        baseUrl = "http://127.0.0.1:${server.address.port}", maxRetries = 0
    )

    @AfterEach
    fun stop() { http.close(); server.stop(0) }

    private fun reply(status: Int = 200, body: String) = synchronized(replies) { replies.addLast(status to body) }

    private fun candidate(finishReason: String, vararg parts: String) = """
        {"candidates":[{"content":{"role":"model","parts":[${parts.joinToString(",")}]},"finishReason":"$finishReason","index":0}],
         "usageMetadata":{"promptTokenCount":12,"candidatesTokenCount":7}}
    """.trimIndent()

    private val tools = listOf(
        ToolSpec("member_locations", "Latest locations.", buildJsonObject {
            put("type", "object"); putJsonObject("properties") {}; putJsonArray("required") {}; put("additionalProperties", false)
        }),
        ToolSpec("propose_task", "Proposes a task.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("title") { put("type", "string"); put("description", "Title.") }
                putJsonObject("due") {
                    putJsonArray("type") { add(JsonPrimitive("string")); add(JsonPrimitive("null")) }
                    put("description", "When, or null.")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("title")); add(JsonPrimitive("due")) }
            put("additionalProperties", false)
        })
    )

    @Test
    fun `a tool turn round-trips, the model turn replayed with its signature, results named and returned`() = runBlocking {
        reply(body = candidate(
            "STOP",
            """{"text":"Let me check."}""",
            """{"functionCall":{"name":"member_locations","args":{}},"thoughtSignature":"sig-abc"}""",
            """{"functionCall":{"id":"fc-7","name":"propose_task","args":{"title":"Milk","due":null}}}"""
        ))
        reply(body = candidate("STOP", """{"text":"Everyone is recent. "}""", """{"text":"I proposed the task."}"""))

        val first = model.reply(ModelRequest("SYSTEM", tools, listOf(ModelTurn.Person("Where is everyone?"))))
        first as ModelReply.UseTools
        assertEquals("Let me check.", first.text)
        assertEquals(
            listOf(
                ToolCall("call_0_0", "member_locations", JsonObject(emptyMap())),
                ToolCall("fc-7", "propose_task", buildJsonObject { put("title", "Milk"); put("due", kotlinx.serialization.json.JsonNull) })
            ),
            first.calls
        )

        val second = model.reply(ModelRequest("SYSTEM", tools, listOf(
            ModelTurn.Person("Where is everyone?"),
            ModelTurn.Calls(first.calls, first.providerState),
            ModelTurn.Results(listOf(
                ToolOutput("call_0_0", """{"members":[]}""", isError = false),
                ToolOutput("fc-7", """{"error":"not allowed"}""", isError = true)
            ))
        )))
        assertEquals(ModelReply.Final("Everyone is recent. I proposed the task."), second)

        val (one, two) = seen.toList()
        assertEquals("/v1beta/models/gemini-3.5-flash-lite:generateContent", one.path)
        assertNull(one.query, "the key never goes in the URL")
        assertEquals("test-key-not-real", one.headers["x-goog-api-key"])

        val body = one.body
        assertEquals("SYSTEM", body["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("AUTO", body["toolConfig"]!!.jsonObject["functionCallingConfig"]!!.jsonObject["mode"]!!.jsonPrimitive.content)
        assertEquals(16000, body["generationConfig"]!!.jsonObject["maxOutputTokens"]!!.jsonPrimitive.content.toInt())
        val declarations = body["tools"]!!.jsonArray.single().jsonObject["functionDeclarations"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("member_locations", "propose_task"), declarations.map { it["name"]!!.jsonPrimitive.content })
        assertFalse(declarations[0].containsKey("parameters"), "a tool with no inputs is declared without parameters")
        val params = declarations[1]["parameters"]!!.jsonObject
        assertFalse(params.containsKey("additionalProperties"))
        val due = params["properties"]!!.jsonObject["due"]!!.jsonObject
        assertEquals("string", due["type"]!!.jsonPrimitive.content)
        assertEquals("true", due["nullable"]!!.jsonPrimitive.content)
        assertEquals(listOf("title", "due"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })

        val contents = two.body["contents"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "model", "user"), contents.map { it["role"]!!.jsonPrimitive.content })
        val replayed = contents[1]["parts"]!!.jsonArray.map { it.jsonObject }
        assertEquals("sig-abc", replayed[1]["thoughtSignature"]!!.jsonPrimitive.content, "the model turn goes back unchanged")
        val responses = contents[2]["parts"]!!.jsonArray.map { it.jsonObject["functionResponse"]!!.jsonObject }
        assertEquals("member_locations", responses[0]["name"]!!.jsonPrimitive.content)
        assertFalse(responses[0].containsKey("id"), "an id Gemini did not issue is not sent back")
        assertTrue(responses[0]["response"]!!.jsonObject.containsKey("output"))
        assertEquals("fc-7", responses[1]["id"]!!.jsonPrimitive.content)
        assertEquals("propose_task", responses[1]["name"]!!.jsonPrimitive.content)
        assertEquals("not allowed", responses[1]["response"]!!.jsonObject["error"]!!.jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `call ids are unique across rounds of one question`() = runBlocking {
        reply(body = candidate("STOP", """{"functionCall":{"name":"member_locations","args":{}}}"""))
        reply(body = candidate("STOP", """{"functionCall":{"name":"member_locations","args":{}}}"""))
        val first = model.reply(ModelRequest("S", tools, listOf(ModelTurn.Person("?")))) as ModelReply.UseTools
        assertEquals("call_0_0", first.calls.single().id)
        val next = model.reply(ModelRequest("S", tools, listOf(
            ModelTurn.Person("?"),
            ModelTurn.Calls(first.calls, first.providerState),
            ModelTurn.Results(listOf(ToolOutput("call_0_0", "{}", isError = false)))
        ))) as ModelReply.UseTools
        assertEquals("call_1_0", next.calls.single().id)
    }

    @Test
    fun `safety stops, a blocked prompt and the output limit are reported as what they are`() = runBlocking {
        reply(body = candidate("SAFETY"))
        reply(body = """{"promptFeedback":{"blockReason":"PROHIBITED_CONTENT"}}""")
        reply(body = candidate("MAX_TOKENS", """{"text":"Ben was"}"""))
        val ask = ModelRequest("S", tools, listOf(ModelTurn.Person("?")))
        assertEquals(ModelReply.Refused(""), model.reply(ask))
        assertEquals(ModelReply.Refused(""), model.reply(ask))
        assertEquals(ModelReply.Truncated("Ben was"), model.reply(ask))
    }

    @Test
    fun `a malformed function call is a provider failure, not an answer`() {
        reply(body = candidate("MALFORMED_FUNCTION_CALL"))
        assertThrows<AssistantProviderException> { runBlocking { model.reply(ModelRequest("S", tools, listOf(ModelTurn.Person("?")))) } }
    }

    @Test
    fun `a provider error names Google's status and never carries the key`() {
        reply(status = 429, body = """{"error":{"code":429,"message":"Quota exceeded for test-key-not-real","status":"RESOURCE_EXHAUSTED"}}""")
        val e = assertThrows<AssistantProviderException> { runBlocking { model.reply(ModelRequest("S", tools, listOf(ModelTurn.Person("?")))) } }
        assertEquals("Gemini HTTP 429 RESOURCE_EXHAUSTED", e.message)
        assertFalse(e.message!!.contains("test-key-not-real"))
    }

    @Test
    fun `a rate limit is retried before it fails`() = runBlocking {
        val patient = GeminiAssistantModel(
            http, "k", "gemini-3.5-flash-lite",
            baseUrl = "http://127.0.0.1:${server.address.port}", maxRetries = 2, retryDelay = Duration.ofMillis(1)
        )
        reply(status = 503, body = """{"error":{"code":503,"status":"UNAVAILABLE"}}""")
        reply(body = candidate("STOP", """{"text":"Fine."}"""))
        assertEquals(ModelReply.Final("Fine."), patient.reply(ModelRequest("S", tools, listOf(ModelTurn.Person("?")))))
        assertEquals(2, seen.size)
    }

    @Test
    fun `earlier answers go back as model text`() = runBlocking {
        reply(body = candidate("STOP", """{"text":"Fine."}"""))
        model.reply(ModelRequest("S", tools, listOf(ModelTurn.Person("Hi"), ModelTurn.Assistant("Hello"), ModelTurn.Person("Where is Ben?"))))
        val contents = seen.single().body["contents"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "model", "user"), contents.map { it["role"]!!.jsonPrimitive.content })
        assertEquals("Hello", contents[1]["parts"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
    }
}
