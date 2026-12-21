package dev.pocketagent.app.data.llm

import dev.pocketagent.app.data.AgentConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

sealed interface LlmEvent {
    data class TextDelta(val text: String) : LlmEvent
    data class ReasoningDelta(val text: String) : LlmEvent
    data class ToolCall(val id: String, val name: String, val arguments: String) : LlmEvent
    data object Done : LlmEvent
    data class Error(val message: String) : LlmEvent
}

enum class LlmRole { USER, ASSISTANT, TOOL, SYSTEM }

data class LlmToolCall(
    val id: String,
    val name: String,
    val arguments: String,
)

data class LlmMessage(
    val role: LlmRole,
    val text: String = "",
    val toolCalls: List<LlmToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
)

data class LlmToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

data class LlmRequest(
    val systemPrompt: String,
    val messages: List<LlmMessage>,
    val tools: List<LlmToolSpec> = emptyList(),
)

interface LlmProvider {
    fun stream(config: AgentConfig, request: LlmRequest): Flow<LlmEvent>
}

fun interface LlmProviderFactory {
    fun create(config: AgentConfig): LlmProvider
}

// --- shared HTTP helpers ----------------------------------------------------

internal val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

internal fun defaultLlmHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    // A stream can stay quiet between deltas; the stream itself never times out.
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .retryOnConnectionFailure(true)
    .build()

internal fun httpErrorMessage(code: Int, body: String): String {
    val detail = body.trim().let { if (it.length > 400) it.take(400) + "…" else it }
    return if (detail.isEmpty()) "HTTP $code" else "HTTP $code: $detail"
}

internal fun errorText(element: JsonElement?): String {
    if (element == null || element is JsonNull) return "Erro desconhecido"
    val message = (element as? JsonObject)
        ?.let { it["message"] as? JsonPrimitive }
        ?.contentOrNull
        ?: (element as? JsonObject)
            ?.let { it["error"] as? JsonObject }
            ?.let { it["message"] as? JsonPrimitive }
            ?.contentOrNull
        ?: (element as? JsonPrimitive)?.contentOrNull
        ?: element.toString()
    return message.take(600)
}

internal fun JsonObject.textOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

internal fun parseArgsObject(text: String): JsonObject =
    runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        ?: JsonObject(emptyMap())

internal fun JsonArray?.objects(): List<JsonObject> = this?.mapNotNull { it as? JsonObject }.orEmpty()
