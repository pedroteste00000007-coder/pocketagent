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
                            readSse(body.source()) { event -> trySend(event) }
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

    private fun buildPayload(request: LlmRequest): JsonObject = buildJsonObject {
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
                                put("parameters", spec.parameters)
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

    private fun readSse(source: BufferedSource, emit: (LlmEvent) -> Unit) {
        var callCounter = 0
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val chunk = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
            val error = chunk["error"]
            if (error != null && error !is JsonNull) {
                emit(LlmEvent.Error(errorText(error)))
                return
            }
            val candidates = chunk["candidates"] as? JsonArray ?: continue
            val candidate = candidates.firstOrNull() as? JsonObject ?: continue
            val content = candidate["content"] as? JsonObject ?: continue
            val parts = content["parts"] as? JsonArray ?: continue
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
                val args = function["args"]?.let { element ->
                    (element as? JsonObject)?.toString() ?: element.toString()
                } ?: "{}"
                emit(
                    LlmEvent.ToolCall(
                        id = "gemini_${callCounter++}_${System.nanoTime()}",
                        name = name,
                        arguments = args.ifBlank { "{}" },
                    ),
                )
            }
        }
        emit(LlmEvent.Done)
    }
}
