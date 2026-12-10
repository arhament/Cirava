package com.cirava.backend.assistant

import kotlinx.serialization.json.JsonObject

/**
 * The language model behind the assistant, seen only through what the tool loop needs
 * (docs/adr/0049 decision 9). Production is [AnthropicAssistantModel] or [GeminiAssistantModel]
 * (docs/adr/0055); tests script one.
 *
 * Nothing here can reach a Cirava service: the model asks for a tool by name, and
 * [AssistantService] decides whether and how it runs.
 */
interface AssistantModel {
    /** The provider's model id, reported to the phone with every answer. */
    val id: String

    /** One model turn. Throws [AssistantProviderException] when the provider could not answer. */
    suspend fun reply(request: ModelRequest): ModelReply
}

data class ToolSpec(val name: String, val description: String, val inputSchema: JsonObject)

data class ToolCall(val id: String, val name: String, val input: JsonObject)

/** [content] is JSON text the model reads; [isError] marks a refusal or failure as one. */
data class ToolOutput(val callId: String, val content: String, val isError: Boolean)

data class ModelRequest(val system: String, val tools: List<ToolSpec>, val turns: List<ModelTurn>)

sealed interface ModelTurn {
    /** The person's words. */
    data class Person(val text: String) : ModelTurn

    /** An earlier answer, as the phone sent it back: text only, re-checked by fresh tool calls. */
    data class Assistant(val text: String) : ModelTurn

    /**
     * The model's own tool-calling turn within this question. [providerState] is the provider's
     * record of that turn, replayed unchanged (it may carry reasoning the provider requires back).
     */
    data class Calls(val calls: List<ToolCall>, val providerState: Any) : ModelTurn

    data class Results(val outputs: List<ToolOutput>) : ModelTurn
}

sealed interface ModelReply {
    data class Final(val text: String) : ModelReply
    data class UseTools(val text: String, val calls: List<ToolCall>, val providerState: Any) : ModelReply

    /** The provider declined. [text] is whatever it wrote before declining, possibly empty. */
    data class Refused(val text: String) : ModelReply

    /** Stopped at the output limit before finishing. */
    data class Truncated(val text: String) : ModelReply
}

/** The provider failed (network, rate limit, overload, a rejected request). The message is safe to log. */
class AssistantProviderException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
