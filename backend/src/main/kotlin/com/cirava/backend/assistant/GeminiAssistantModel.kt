package com.cirava.backend.assistant

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Duration

/**
 * Google Gemini, through the Gemini API's `generateContent` REST endpoint (docs/adr/0055).
 *
 * Like [AnthropicAssistantModel], this only translates one turn each way: the tool loop, the
 * authorization of every call and the audit stay in [AssistantService]. It uses the backend's own
 * Ktor client rather than Google's SDK, so the request and response shapes are plain JSON this
 * file owns and its tests check.
 *
 * - The key goes in the `x-goog-api-key` header, never the URL, so it cannot reach an access log.
 * - Tool schemas are converted to the OpenAPI subset Gemini accepts (no `additionalProperties`,
 *   `["string","null"]` becomes `nullable`); a tool with no inputs is declared without parameters.
 * - The model's tool-calling turn is replayed exactly as received, so any `thoughtSignature` on its
 *   parts goes back unchanged, as Gemini requires for thinking models.
 * - A function call without an `id` gets one local to the question; one with an `id` has it echoed
 *   in the matching `functionResponse`.
 */
class GeminiAssistantModel(
    private val http: HttpClient,
    private val apiKey: String,
    override val id: String,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val maxOutputTokens: Int = 16_000,
    private val maxRetries: Int = 2,
    private val retryDelay: Duration = Duration.ofSeconds(1),
    private val requestTimeout: Duration = Duration.ofSeconds(60)
) : AssistantModel {

    /** The model's tool-calling turn: its content as Gemini sent it, and which call ids Gemini itself issued. */
    private data class CallTurn(val content: JsonObject, val names: Map<String, String>, val providerIds: Set<String>)

    override suspend fun reply(request: ModelRequest): ModelReply {
        val body = buildBody(request)
        val text = send(body)
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse {
            throw AssistantProviderException("Gemini returned a body that is not JSON")
        }
        return root.toReply(round = request.turns.count { it is ModelTurn.Calls })
    }

    private suspend fun send(body: JsonObject): String {
        var attempt = 0
        while (true) {
            val (status, text) = try {
                val response = http.post("${baseUrl.trimEnd('/')}/v1beta/models/$id:generateContent") {
                    header("x-goog-api-key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                    timeout {
                        requestTimeoutMillis = requestTimeout.toMillis()
                        socketTimeoutMillis = requestTimeout.toMillis()
                    }
                }
                response.status.value to response.bodyAsText()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt < maxRetries) { attempt++; delay(retryDelay.toMillis() * attempt); continue }
                // The exception's class only: a message could quote the request.
                throw AssistantProviderException("Gemini request failed: ${e.javaClass.simpleName}", e)
            }
            if (status in 200..299) return text
            if (status in RETRYABLE && attempt < maxRetries) { attempt++; delay(retryDelay.toMillis() * attempt); continue }
            // Google's error status names the problem (RESOURCE_EXHAUSTED, PERMISSION_DENIED); its message is not logged.
            val reason = runCatching {
                (Json.parseToJsonElement(text).jsonObject["error"] as? JsonObject)?.get("status")?.let { (it as JsonPrimitive).content }
            }.getOrNull()
            throw AssistantProviderException("Gemini HTTP $status${reason?.let { " $it" } ?: ""}")
        }
    }

    private fun buildBody(request: ModelRequest): JsonObject {
        val callTurns = request.turns.filterIsInstance<ModelTurn.Calls>().map {
            it.providerState as? CallTurn ?: error("a tool turn not produced by this provider")
        }
        val names = callTurns.flatMap { it.names.entries }.associate { it.key to it.value }
        val providerIds = callTurns.flatMap { it.providerIds }.toSet()
        return buildJsonObject {
            putJsonObject("systemInstruction") { putJsonArray("parts") { addJsonObject { put("text", request.system) } } }
            putJsonArray("contents") {
                for (turn in request.turns) add(turn.toContent(names, providerIds))
            }
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    addJsonObject { put("functionDeclarations", JsonArray(request.tools.map { it.toDeclaration() })) }
                }
                putJsonObject("toolConfig") { putJsonObject("functionCallingConfig") { put("mode", "AUTO") } }
            }
            putJsonObject("generationConfig") { put("maxOutputTokens", maxOutputTokens) }
        }
    }

    private fun ModelTurn.toContent(names: Map<String, String>, providerIds: Set<String>): JsonObject = when (this) {
        is ModelTurn.Person -> textContent("user", text)
        is ModelTurn.Assistant -> textContent("model", text)
        is ModelTurn.Calls -> (providerState as CallTurn).content
        is ModelTurn.Results -> buildJsonObject {
            put("role", "user")
            putJsonArray("parts") {
                for (out in outputs) addJsonObject {
                    putJsonObject("functionResponse") {
                        if (out.callId in providerIds) put("id", out.callId)
                        put("name", names[out.callId] ?: error("a result for a call this question never made"))
                        // Gemini's convention: the function's result under "output", a failure under "error".
                        putJsonObject("response") { put(if (out.isError) "error" else "output", parseOrText(out.content)) }
                    }
                }
            }
        }
    }

    private fun JsonObject.toReply(round: Int): ModelReply {
        val candidate = (this["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
        if (candidate == null) {
            // No candidate at all: the prompt itself was blocked, or the response is not one we know.
            if ((this["promptFeedback"] as? JsonObject)?.get("blockReason") != null) return ModelReply.Refused("")
            throw AssistantProviderException("Gemini returned no candidate")
        }
        val content = candidate["content"] as? JsonObject
        val parts = (content?.get("parts") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val text = parts
            .filter { (it["thought"] as? JsonPrimitive)?.contentOrNull != "true" }
            .mapNotNull { (it["text"] as? JsonPrimitive)?.contentOrNull }
            .joinToString("").trim()

        val issued = mutableSetOf<String>()
        val calls = parts.mapNotNull { it["functionCall"] as? JsonObject }.mapIndexed { i, call ->
            val providerId = (call["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val callId = providerId?.also { issued += it } ?: "call_${round}_$i"
            ToolCall(callId, (call["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(), call["args"] as? JsonObject ?: JsonObject(emptyMap()))
        }

        val finish = (candidate["finishReason"] as? JsonPrimitive)?.contentOrNull
        return when {
            finish == "MAX_TOKENS" -> ModelReply.Truncated(text)
            finish in REFUSALS -> ModelReply.Refused(text)
            finish in BROKEN_CALLS -> throw AssistantProviderException("Gemini finish reason $finish")
            calls.isNotEmpty() -> ModelReply.UseTools(
                text, calls, CallTurn(content!!, calls.associate { it.id to it.name }, issued)
            )
            finish == null || finish == "STOP" -> ModelReply.Final(text)
            // OTHER, or a reason added after this was written: say it failed rather than show an empty answer.
            else -> throw AssistantProviderException("Gemini finish reason $finish")
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"

        /** Rate limit, internal error, unavailable, deadline: worth another try. Everything else is final. */
        private val RETRYABLE = setOf(429, 500, 503, 504)

        /** Gemini stopped for content reasons: shown as a refusal, never as an answer. */
        private val REFUSALS = setOf("SAFETY", "RECITATION", "LANGUAGE", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY")

        /** The model tried to call a tool and got it wrong: a provider failure, not an answer. */
        private val BROKEN_CALLS = setOf("MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL", "TOO_MANY_TOOL_CALLS")

        /** Schema keywords Gemini's function declarations accept (its OpenAPI subset). Anything else is dropped. */
        private val SCHEMA_KEYS = setOf(
            "type", "format", "title", "description", "nullable", "enum", "items", "properties", "required",
            "minItems", "maxItems", "minimum", "maximum", "minLength", "maxLength", "pattern", "anyOf", "propertyOrdering"
        )

        /** A configured model on the backend's shared outbound client. The key comes from the environment only. */
        fun create(http: HttpClient, apiKey: String, model: String, baseUrl: String = DEFAULT_BASE_URL) =
            GeminiAssistantModel(http, apiKey, model, baseUrl)

        private fun textContent(role: String, text: String) = buildJsonObject {
            put("role", role)
            putJsonArray("parts") { addJsonObject { put("text", text) } }
        }

        private fun parseOrText(content: String): JsonElement =
            runCatching { Json.parseToJsonElement(content) }.getOrElse { JsonPrimitive(content) }

        private fun ToolSpec.toDeclaration(): JsonObject = buildJsonObject {
            put("name", name)
            put("description", description)
            // Gemini refuses an OBJECT schema with no properties, so a tool without inputs has no parameters.
            val properties = inputSchema["properties"] as? JsonObject
            if (properties != null && properties.isNotEmpty()) put("parameters", geminiSchema(inputSchema))
        }

        /** JSON Schema as this app writes it, to Gemini's subset. Internal so the tests can check it directly. */
        internal fun geminiSchema(schema: JsonObject): JsonObject = buildJsonObject {
            for ((key, value) in schema) {
                if (key !in SCHEMA_KEYS) continue
                when (key) {
                    "type" -> when (value) {
                        // ["string", "null"]: Gemini has one type and a nullable flag.
                        is JsonArray -> {
                            val types = value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                            types.firstOrNull { it != "null" }?.let { put("type", it) }
                            if ("null" in types) put("nullable", true)
                        }
                        else -> put("type", value)
                    }
                    "properties" -> putJsonObject("properties") {
                        (value as? JsonObject)?.forEach { (name, sub) -> (sub as? JsonObject)?.let { put(name, geminiSchema(it)) } }
                    }
                    "items" -> (value as? JsonObject)?.let { put("items", geminiSchema(it)) }
                    "anyOf" -> put("anyOf", buildJsonArray { (value as? JsonArray)?.forEach { (it as? JsonObject)?.let { s -> add(geminiSchema(s)) } } })
                    else -> if (value !is JsonNull) put(key, value)
                }
            }
        }
    }
}
