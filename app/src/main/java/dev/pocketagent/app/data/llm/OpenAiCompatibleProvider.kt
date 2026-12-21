package dev.pocketagent.app.data.llm

import dev.pocketagent.app.data.AgentConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource

/**
 * OpenAI `/chat/completions` with SSE streaming. Covers OpenAI, OpenRouter,
 * DeepSeek, Groq and any other OpenAI-compatible endpoint via [AgentConfig.baseUrl].
 */
class OpenAiCompatibleProvider(
    private val json: Json,
    private val client: OkHttpClient = defaultLlmHttpClient(),
) : LlmProvider {

    override fun stream(config: AgentConfig, request: LlmRequest): Flow<LlmEvent> = callbackFlow {
        val httpRequest = runCatching { buildHttpRequest(config, request) }.getOrElse { t ->
            trySend(LlmEvent.Error(t.message ?: "URL base inválida: ${config.effectiveBaseUrl}"))
            close()
            return@callbackFlow
        }
        val call = client.newCall(httpRequest)
        val worker = launch(Dispatchers.IO) {
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        trySend(
                            LlmEvent.Error(
                                httpErrorMessage(response.code, response.body?.string().orEmpty()),
                            ),
                        )
                    } else {
                        val body = response.body
                        if (body == null) {
                            trySend(LlmEvent.Error("Resposta sem corpo"))
                        } else {
                            val contentType = response.header("Content-Type").orEmpty()
                            if (contentType.contains("text/event-stream", ignoreCase = true)) {
                                readSse(body.source()) { event -> trySend(event) }
                            } else {
                                parseNonStreaming(body.string()).forEach { event -> trySend(event) }
                            }
                        }
                    }
                }
                close()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                trySend(LlmEvent.Error(t.message ?: t::class.java.simpleName ?: "Falha de rede"))
                close()
            }
        }
        awaitClose {
            call.cancel()
            worker.cancel()
        }
    }.buffer(Channel.UNLIMITED)

    private fun buildHttpRequest(config: AgentConfig, request: LlmRequest): Request {
        val url = config.effectiveBaseUrl.toHttpUrl().newBuilder()
            .addPathSegments("chat/completions")
            .build()
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .post(buildPayload(config, request).toString().toRequestBody(JSON_MEDIA_TYPE))
        if (config.apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }
        return builder.build()
    }

    internal fun buildPayload(config: AgentConfig, request: LlmRequest): JsonObject = buildJsonObject {
        put("model", config.effectiveModel)
        put("stream", true)
        putJsonArray("messages") {
            if (request.systemPrompt.isNotBlank()) {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", request.systemPrompt)
                })
            }
            request.messages.forEach { add(toJsonMessage(it)) }
        }
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                request.tools.forEach { spec ->
                    add(buildJsonObject {
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", spec.name)
                            put("description", spec.description)
                            put("parameters", spec.parameters)
                        }
                    })
                }
            }
        }
    }

    private fun toJsonMessage(message: LlmMessage): JsonObject = buildJsonObject {
        when (message.role) {
            LlmRole.USER, LlmRole.SYSTEM -> {
                put("role", "user")
                put("content", message.text)
            }

            LlmRole.ASSISTANT -> {
                put("role", "assistant")
                if (message.text.isBlank() && message.toolCalls.isNotEmpty()) {
                    put("content", JsonNull)
                } else {
                    put("content", message.text)
                }
                if (message.toolCalls.isNotEmpty()) {
                    putJsonArray("tool_calls") {
                        message.toolCalls.forEach { call ->
                            add(buildJsonObject {
                                put("id", call.id)
                                put("type", "function")
                                putJsonObject("function") {
                                    put("name", call.name)
                                    put("arguments", call.arguments)
                                }
                            })
                        }
                    }
                }
            }

            LlmRole.TOOL -> {
                put("role", "tool")
                put("tool_call_id", message.toolCallId.orEmpty())
                put("content", message.text)
            }
        }
    }

    internal fun readSse(source: BufferedSource, emit: (LlmEvent) -> Unit) {
        val pending = sortedMapOf<Int, ToolCallBuilder>()
        var failed = false

        source.forEachSseEvent { data ->
            if (data == "[DONE]") {
                return@forEachSseEvent false
            }
            val chunk = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull()
            if (chunk == null) {
                return@forEachSseEvent true
            }
            val error = chunk["error"]
            if (error != null && error !is JsonNull) {
                emit(LlmEvent.Error(errorText(error)))
                failed = true
                return@forEachSseEvent false
            }
            val choices = chunk["choices"] as? JsonArray ?: return@forEachSseEvent true
            val delta = (choices.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject
                ?: return@forEachSseEvent true

            val reasoning = delta.textOrNull("reasoning_content") ?: delta.textOrNull("reasoning")
            if (!reasoning.isNullOrEmpty()) emit(LlmEvent.ReasoningDelta(reasoning))

            val content = delta.textOrNull("content")
            if (!content.isNullOrEmpty()) emit(LlmEvent.TextDelta(content))

            val toolCalls = delta["tool_calls"] as? JsonArray
            toolCalls?.forEachIndexed { position, element ->
                val obj = element as? JsonObject ?: return@forEachIndexed
                val index = (obj["index"] as? JsonPrimitive)?.intOrNull ?: position
                val entry = pending.getOrPut(index) { ToolCallBuilder() }
                (obj["id"] as? JsonPrimitive)?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?.let { entry.id = it }
                val function = obj["function"] as? JsonObject
                function?.textOrNull("name")?.takeIf { it.isNotBlank() }?.let { entry.name = it }
                function?.textOrNull("arguments")?.let { entry.arguments.append(it) }
            }
            true
        }
        if (failed) return

        pending.values.forEachIndexed { position, entry ->
            if (entry.name.isNotBlank()) {
                val id = entry.id.ifBlank { "call_${System.nanoTime()}_$position" }
                emit(
                    LlmEvent.ToolCall(
                        id = id,
                        name = entry.name,
                        arguments = entry.arguments.toString().ifBlank { "{}" },
                    ),
                )
            }
        }
        emit(LlmEvent.Done)
    }

    /** Fallback for gateways that ignore `stream: true` and return one JSON body. */
    internal fun parseNonStreaming(body: String): List<LlmEvent> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return listOf(LlmEvent.Error("Resposta inválida do provedor"))
        root["error"]?.let { if (it !is JsonNull) return listOf(LlmEvent.Error(errorText(it))) }
        val message = ((root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)
            ?.get("message") as? JsonObject
            ?: return listOf(LlmEvent.Error("Resposta sem choices"))
        val events = mutableListOf<LlmEvent>()
        val reasoning = message.textOrNull("reasoning_content") ?: message.textOrNull("reasoning")
        if (!reasoning.isNullOrEmpty()) events += LlmEvent.ReasoningDelta(reasoning)
        val content = message.textOrNull("content")
        if (!content.isNullOrEmpty()) events += LlmEvent.TextDelta(content)
        (message["tool_calls"] as? JsonArray).objects().forEachIndexed { index, call ->
            val function = call["function"] as? JsonObject ?: return@forEachIndexed
            val name = function.textOrNull("name") ?: return@forEachIndexed
            val id = call.textOrNull("id")?.takeIf { it.isNotBlank() }
                ?: "call_${System.nanoTime()}_$index"
            events += LlmEvent.ToolCall(id, name, function.textOrNull("arguments") ?: "{}")
        }
        events += LlmEvent.Done
        return events
    }

    private class ToolCallBuilder {
        var id: String = ""
        var name: String = ""
        val arguments: StringBuilder = StringBuilder()
    }
}
