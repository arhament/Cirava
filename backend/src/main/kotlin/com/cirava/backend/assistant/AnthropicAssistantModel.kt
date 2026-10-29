package com.cirava.backend.assistant

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicException
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.MessageParam
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.Tool
import com.anthropic.models.messages.ToolResultBlockParam
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.time.Duration

/**
 * Claude, through Anthropic's official Java SDK (docs/adr/0049 decision 9).
 *
 * The loop is [AssistantService]'s, not the SDK's tool runner, because every call must be authorized
 * and audited by Cirava between the model asking and anything running. This class only translates one
 * turn each way.
 *
 * Request shape: the system prompt and tool list are identical for every question, and the system
 * block carries the cache breakpoint, so the stable prefix can be cached where it is long enough to
 * qualify. Tools are strict, so their input always matches the schema; `tool_choice` stays automatic
 * (forced choice is refused by this model family). The model thinks adaptively by default; the
 * assistant turn that asked for tools is replayed unchanged ([Message.toParam]), as the API requires.
 */
class AnthropicAssistantModel(
    private val client: AnthropicClient,
    override val id: String,
    private val maxTokens: Long = 16_000L
) : AssistantModel {

    override suspend fun reply(request: ModelRequest): ModelReply = withContext(Dispatchers.IO) {
        val params = MessageCreateParams.builder()
            .model(id)
            .maxTokens(maxTokens)
            // Short conversational answers over a handful of reads: low effort is the right default.
            .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
            .systemOfTextBlockParams(listOf(
                TextBlockParam.builder().text(request.system).cacheControl(CacheControlEphemeral.builder().build()).build()
            ))
            .apply { request.tools.forEach { addTool(it.toSdk()) } }
            .messages(request.turns.map { it.toParam() })
            .build()
        val message = try {
            client.messages().create(params)
        } catch (e: AnthropicException) {
            // The SDK's message names the status and type; it never contains the request body.
            throw AssistantProviderException("${e.javaClass.simpleName}: ${e.message?.take(200)}", e)
        }
        message.toReply()
    }

    private fun Message.toReply(): ModelReply {
        val text = content().mapNotNull { block -> block.text().map { it.text() }.orElse(null) }.joinToString("\n").trim()
        val calls = content().mapNotNull { block ->
            block.toolUse().map { use -> ToolCall(use.id(), use.name(), parseInput(use._input())) }.orElse(null)
        }
        return when (stopReason().map { it.toString() }.orElse("")) {
            "tool_use" -> if (calls.isEmpty()) ModelReply.Final(text) else ModelReply.UseTools(text, calls, toParam())
            "refusal" -> ModelReply.Refused(text)
            "max_tokens" -> ModelReply.Truncated(text)
            else -> ModelReply.Final(text)
        }
    }

    private fun ModelTurn.toParam(): MessageParam = when (this) {
        is ModelTurn.Person -> MessageParam.builder().role(MessageParam.Role.USER).content(text).build()
        is ModelTurn.Assistant -> MessageParam.builder().role(MessageParam.Role.ASSISTANT).content(text).build()
        is ModelTurn.Calls -> providerState as? MessageParam ?: error("a tool turn not produced by this provider")
        is ModelTurn.Results -> MessageParam.builder().role(MessageParam.Role.USER).contentOfBlockParams(
            outputs.map { out ->
                ContentBlockParam.ofToolResult(ToolResultBlockParam.builder().toolUseId(out.callId).content(out.content).isError(out.isError).build())
            }
        ).build()
    }

    private fun ToolSpec.toSdk(): Tool {
        val properties = Tool.InputSchema.Properties.builder()
        inputSchema["properties"]?.jsonObject?.forEach { (name, schema) -> properties.putAdditionalProperty(name, JsonValue.from(plain(schema))) }
        val required = (inputSchema["required"] as? JsonArray)?.map { (it as JsonPrimitive).content } ?: emptyList()
        return Tool.builder()
            .name(name)
            .description(description)
            .inputSchema(
                Tool.InputSchema.builder()
                    .properties(properties.build())
                    .required(required)
                    .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                    .build()
            )
            .strict(true)
            .build()
    }

    private fun parseInput(value: JsonValue): JsonObject =
        runCatching { Json.parseToJsonElement(mapper.writeValueAsString(value)) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())

    companion object {
        private val mapper = ObjectMapper()

        /** A configured client. The key comes from the backend's environment only and never leaves it. */
        fun create(apiKey: String, model: String, baseUrl: String? = null): AnthropicAssistantModel {
            val client = AnthropicOkHttpClient.builder()
                .apiKey(apiKey)
                .timeout(Duration.ofSeconds(60))
                .maxRetries(2)
                .apply { if (baseUrl != null) baseUrl(baseUrl) }
                .build()
            return AnthropicAssistantModel(client, model)
        }

        /** kotlinx JSON to the plain maps and lists [JsonValue.from] accepts. */
        private fun plain(e: JsonElement): Any? = when (e) {
            is JsonNull -> null
            is JsonObject -> e.mapValuesTo(LinkedHashMap()) { plain(it.value) }
            is JsonArray -> e.map { plain(it) }
            is JsonPrimitive -> when {
                e.isString -> e.content
                e.booleanOrNull != null -> e.booleanOrNull
                e.longOrNull != null -> e.longOrNull
                else -> e.doubleOrNull
            }
        }
    }
}
