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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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
 * Google Gemini `streamGenerateContent?alt=sse`. Tool calls arrive as
 * `functionCall` parts; `thought: true` parts map to [LlmEvent.ReasoningDelta].
 */
class GeminiProvider(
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
        val model = config.effectiveModel.removePrefix("models/")
        val url = config.effectiveBaseUrl.toHttpUrl().newBuilder()
            .addPathSegments("models/$model:streamGenerateContent")
            .addQueryParameter("alt", "sse")
            .build()
        return Request.Builder()
            .url(url)
            .header("x-goog-api-key", config.apiKey.trim())
            .header("Accept", "text/event-stream")
            .post(buildPayload(request).toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    internal fun buildPayload(request: LlmRequest): JsonObject = buildJsonObject {
        if (request.systemPrompt.isNotBlank()) {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") {
                    add(buildJsonObject { put("text", request.systemPrompt) })
                }
            }
        }
        putJsonArray("contents") {
            buildContents(request.messages).forEach { add(it) }
        }
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                add(buildJsonObject {
                    putJsonArray("functionDeclarations") {
                        request.tools.forEach { spec ->
                            add(buildJsonObject {
                                put("name", spec.name)
                                put("description", spec.description)
                                // Gemini v1beta rejects additionalProperties inside parameters.
                                put("parameters", sanitizeGeminiParameters(spec.parameters))
                            })
                        }
                    }
                })
            }
        }
    }

    private fun buildContents(messages: List<LlmMessage>): List<JsonObject> {
        val contents = mutableListOf<JsonObject>()
        val pendingToolParts = mutableListOf<JsonObject>()

        fun flushToolParts() {
            if (pendingToolParts.isEmpty()) return
            contents += buildJsonObject {
                put("role", "user")
                putJsonArray("parts") { pendingToolParts.forEach { add(it) } }
            }
            pendingToolParts.clear()
        }

        messages.forEach { message ->
            when (message.role) {
                LlmRole.TOOL -> {
                    pendingToolParts += buildJsonObject {
                        putJsonObject("functionResponse") {
                            put("name", message.toolName.orEmpty())
                            putJsonObject("response") {
                                put("result", message.text)
                            }
                        }
                    }
                }

                LlmRole.USER, LlmRole.SYSTEM -> {
                    flushToolParts()
                    if (message.text.isNotBlank()) {
                        contents += buildJsonObject {
                            put("role", "user")
                            putJsonArray("parts") {
                                add(buildJsonObject { put("text", message.text) })
                            }
                        }
                    }
                }

                LlmRole.ASSISTANT -> {
                    flushToolParts()
                    val parts = buildList {
                        if (message.text.isNotBlank()) {
                            add(buildJsonObject { put("text", message.text) })
                        }
                        message.toolCalls.forEach { call ->
                            add(buildJsonObject {
                                putJsonObject("functionCall") {
                                    put("name", call.name)
                                    put("args", parseArgsObject(call.arguments))
                                }
                            })
                        }
                    }
                    if (parts.isNotEmpty()) {
                        contents += buildJsonObject {
                            put("role", "model")
                            putJsonArray("parts") { parts.forEach { add(it) } }
                        }
                    }
                }
            }
        }
        flushToolParts()
        return contents
    }

    internal fun readSse(source: BufferedSource, emit: (LlmEvent) -> Unit) {
        var callCounter = 0
        var failed = false
        source.forEachSseEvent { data ->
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
            callCounter = emitParts(chunk, emit, callCounter)
            true
        }
        if (!failed) emit(LlmEvent.Done)
    }

    /**
     * Handles gateways that ignore `alt=sse` and answer with a plain
     * `generateContent` object or the non-SSE array of chunks.
     */
    internal fun parseNonStreaming(body: String): List<LlmEvent> {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull()
            ?: return listOf(LlmEvent.Error("Resposta inválida do provedor"))
        val chunks = when (root) {
            is JsonArray -> root.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(root)
            else -> emptyList()
        }
        if (chunks.isEmpty()) return listOf(LlmEvent.Error("Resposta inválida do provedor"))

        val events = mutableListOf<LlmEvent>()
        var callCounter = 0
        for (chunk in chunks) {
            val error = chunk["error"]
            if (error != null && error !is JsonNull) {
                events += LlmEvent.Error(errorText(error))
                return events
            }
            callCounter = emitParts(chunk, { events += it }, callCounter)
        }
        if (events.none { it is LlmEvent.TextDelta || it is LlmEvent.ReasoningDelta || it is LlmEvent.ToolCall }) {
            return listOf(LlmEvent.Error("Resposta sem conteúdo do provedor"))
        }
        events += LlmEvent.Done
        return events
    }

    private fun emitParts(
        chunk: JsonObject,
        emit: (LlmEvent) -> Unit,
        startCounter: Int,
    ): Int {
        var counter = startCounter
        val candidates = chunk["candidates"] as? JsonArray ?: return counter
        val candidate = candidates.firstOrNull() as? JsonObject ?: return counter
        val content = candidate["content"] as? JsonObject ?: return counter
        val parts = content["parts"] as? JsonArray ?: return counter
        parts.forEach { element ->
            val part = element as? JsonObject ?: return@forEach
            val text = (part["text"] as? JsonPrimitive)?.contentOrNull
            if (text != null) {
                if (text.isEmpty()) return@forEach
                val thought = (part["thought"] as? JsonPrimitive)?.booleanOrNull == true
                emit(if (thought) LlmEvent.ReasoningDelta(text) else LlmEvent.TextDelta(text))
                return@forEach
            }
            val function = part["functionCall"] as? JsonObject ?: return@forEach
            val name = function.textOrNull("name").orEmpty()
            if (name.isBlank()) return@forEach
            val args = function["args"]?.let { value ->
                (value as? JsonObject)?.toString() ?: value.toString()
            } ?: "{}"
            emit(
                LlmEvent.ToolCall(
                    id = "gemini_${counter++}_${System.nanoTime()}",
                    name = name,
                    arguments = args.ifBlank { "{}" },
                ),
            )
        }
        return counter
    }
}

/**
 * Gemini rejects JSON Schema keywords it doesn't implement; `additionalProperties`
 * is the one that breaks tool declarations with HTTP 400. Removed recursively,
 * including nested `properties`, `items`, `oneOf` and friends.
 */
internal fun sanitizeGeminiParameters(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(
        element.entries
            .filterNot { it.key == "additionalProperties" }
            .associate { (key, value) -> key to sanitizeGeminiParameters(value) },
    )
    is JsonArray -> JsonArray(element.map(::sanitizeGeminiParameters))
    else -> element
}
