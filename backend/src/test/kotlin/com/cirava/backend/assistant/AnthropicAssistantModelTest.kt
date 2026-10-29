package com.cirava.backend.assistant

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The Claude adapter against a local stand-in for the Messages API (docs/adr/0049 decision 9).
 *
 * No key exists for this project, so no real call has been made. What this proves instead is the
 * half that is ours: the request the SDK sends for us (model, effort, strict schemas, the cached
 * system block, the replayed tool turn with its reasoning block, the tool results) and how the
 * documented response shapes are read back (tool use, end of turn, refusal, output limit, failure).
 */
class AnthropicAssistantModelTest {

    private data class Seen(val headers: Map<String, String>, val body: JsonObject)

    private val seen = ConcurrentLinkedQueue<Seen>()
    private val replies = ArrayDeque<Pair<Int, String>>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/messages") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            seen += Seen(exchange.requestHeaders.mapKeys { it.key.lowercase() }.mapValues { it.value.joinToString(",") }, Json.parseToJsonElement(body).jsonObject)
            val (status, response) = synchronized(replies) { replies.removeFirst() }
            val bytes = response.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    private val client = AnthropicOkHttpClient.builder()
        .apiKey("test-key-not-real")
        .baseUrl("http://127.0.0.1:${server.address.port}")
        .maxRetries(0)
        .build()
    private val model = AnthropicAssistantModel(client, "claude-opus-5-5")

    @AfterEach
    fun stop() = server.stop(0)

    private fun reply(status: Int = 200, body: String) = synchronized(replies) { replies.addLast(status to body) }

    private fun message(stopReason: String, vararg content: String) = """
        {"id":"msg_test","type":"message","role":"assistant","model":"claude-opus-5-5",
         "content":[${content.joinToString(",")}],
         "stop_reason":"$stopReason","stop_sequence":null,
         "usage":{"input_tokens":12,"output_tokens":7}}
    """.trimIndent()

    private val tools = listOf(
        ToolSpec("member_locations", "Latest locations.", buildJsonObject {
            put("type", "object"); putJsonObject("properties") {}; putJsonArray("required") {}; put("additionalProperties", false)
        }),
        ToolSpec("upcoming_events", "Events ahead.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("days") { put("type", "integer"); put("description", "1 to 31") } }
            putJsonArray("required") { add(JsonPrimitive("days")) }
            put("additionalProperties", false)
        })
    )

    @Test
    fun `a tool turn round-trips, strict tools out, the call parsed, the turn replayed with its reasoning, results returned`() = runBlocking {
        reply(body = message(
            "tool_use",
            """{"type":"thinking","thinking":"","signature":"sig-abc"}""",
            """{"type":"text","text":"Let me check."}""",
            """{"type":"tool_use","id":"toolu_1","name":"upcoming_events","input":{"days":7}}"""
        ))
        reply(body = message("end_turn", """{"type":"text","text":"Nothing is planned this week."}"""))

        val first = model.reply(ModelRequest("SYSTEM", tools, listOf(ModelTurn.Person("What's on this week?"))))
        first as ModelReply.UseTools
        assertEquals("Let me check.", first.text)
        assertEquals(listOf(ToolCall("toolu_1", "upcoming_events", buildJsonObject { put("days", 7) })), first.calls)

        val second = model.reply(ModelRequest("SYSTEM", tools, listOf(
            ModelTurn.Person("What's on this week?"),
            ModelTurn.Calls(first.calls, first.providerState),
            ModelTurn.Results(listOf(ToolOutput("toolu_1", """{"events":[]}""", isError = false)))
        )))
        assertEquals(ModelReply.Final("Nothing is planned this week."), second)

        val (one, two) = seen.toList()
        assertEquals("test-key-not-real", one.headers["x-api-key"])
        assertTrue(one.headers.containsKey("anthropic-version"))

        val body = one.body
        assertEquals("claude-opus-5-5", body["model"]!!.jsonPrimitive.content)
        assertEquals(16000, body["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals("low", body["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        val system = body["system"]!!.jsonArray.single().jsonObject
        assertEquals("SYSTEM", system["text"]!!.jsonPrimitive.content)
        assertEquals("ephemeral", system["cache_control"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        for (key in listOf("temperature", "top_p", "top_k", "tool_choice", "thinking")) assertFalse(body.containsKey(key), "sent $key")
        val sentTools = body["tools"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("member_locations", "upcoming_events"), sentTools.map { it["name"]!!.jsonPrimitive.content })
        for (t in sentTools) {
            assertEquals("true", t["strict"]!!.jsonPrimitive.content)
            assertEquals("false", t["input_schema"]!!.jsonObject["additionalProperties"]!!.jsonPrimitive.content)
            assertEquals("object", t["input_schema"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        }
        val days = sentTools[1]["input_schema"]!!.jsonObject
        assertEquals("integer", days["properties"]!!.jsonObject["days"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("days"), days["required"]!!.jsonArray.map { it.jsonPrimitive.content })

        val messages = two.body["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "user"), messages.map { it["role"]!!.jsonPrimitive.content })
        val replayed = messages[1]["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("thinking", "text", "tool_use"), replayed.map { it["type"]!!.jsonPrimitive.content })
        assertEquals("sig-abc", replayed[0]["signature"]!!.jsonPrimitive.content, "the reasoning block goes back unchanged")
        assertEquals("toolu_1", replayed[2]["id"]!!.jsonPrimitive.content)
        val result = (messages[2]["content"] as JsonArray).single().jsonObject
        assertEquals("tool_result", result["type"]!!.jsonPrimitive.content)
        assertEquals("toolu_1", result["tool_use_id"]!!.jsonPrimitive.content)
        assertEquals("false", result["is_error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a refusal and an output limit are reported as what they are`() = runBlocking {
        reply(body = message("refusal"))
        reply(body = message("max_tokens", """{"type":"text","text":"Ben was"}"""))
        assertEquals(ModelReply.Refused(""), model.reply(ModelRequest("S", tools, listOf(ModelTurn.Person("?")))))
        assertEquals(ModelReply.Truncated("Ben was"), model.reply(ModelRequest("S", tools, listOf(ModelTurn.Person("?")))))
    }

    @Test
    fun `a provider error becomes a provider failure that does not carry the key`() {
        reply(status = 529, body = """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""")
        val e = assertThrows<AssistantProviderException> { runBlocking { model.reply(ModelRequest("S", tools, listOf(ModelTurn.Person("?")))) } }
        assertFalse(e.message!!.contains("test-key-not-real"))
    }

    @Test
    fun `earlier answers go back as plain assistant text`() = runBlocking {
        reply(body = message("end_turn", """{"type":"text","text":"Fine."}"""))
        model.reply(ModelRequest("S", tools, listOf(ModelTurn.Person("Hi"), ModelTurn.Assistant("Hello"), ModelTurn.Person("Where is Ben?"))))
        val messages = seen.single().body["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "user"), messages.map { it["role"]!!.jsonPrimitive.content })
        assertEquals("Hello", messages[1]["content"]!!.jsonPrimitive.content)
    }
}
