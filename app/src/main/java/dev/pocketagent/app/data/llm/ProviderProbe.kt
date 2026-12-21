package dev.pocketagent.app.data.llm

import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.LlmProviderType
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class ProbeResult(
    val ok: Boolean,
    val message: String,
)

/**
 * Minimal one-shot request used by the Settings screen to validate the
 * provider URL, model and API key without streaming or tools.
 */
class ProviderProbe(private val client: OkHttpClient) {

    suspend fun test(config: AgentConfig): ProbeResult = withContext(Dispatchers.IO) {
        if (!config.isConfigured) {
            return@withContext ProbeResult(false, "Preencha URL, modelo e API key antes de testar.")
        }
        val request = try {
            buildProbeRequest(config)
        } catch (t: Throwable) {
            return@withContext ProbeResult(false, t.message ?: "URL base inválida.")
        }
        val probeClient = client.newBuilder()
            .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        try {
            probeClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    ProbeResult(true, "Conexão OK (HTTP ${response.code}).")
                } else {
                    ProbeResult(false, httpErrorMessage(response.code, body))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ProbeResult(false, "Falha de rede: ${t.message ?: t::class.java.simpleName}")
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 20L
    }
}

internal fun buildProbeRequest(config: AgentConfig): Request {
    val base = config.effectiveBaseUrl.toHttpUrlOrNull()
        ?: throw IllegalArgumentException("URL base inválida: ${config.effectiveBaseUrl}")
    val builder = Request.Builder().header("Accept", "application/json")
    when (config.provider) {
        LlmProviderType.OPENAI_COMPATIBLE -> {
            val url = base.newBuilder().addPathSegments("chat/completions").build()
            val payload = buildJsonObject {
                put("model", config.effectiveModel)
                putJsonArray("messages") {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", "ping")
                    })
                }
                put("max_tokens", 1)
                put("stream", false)
            }
            builder
                .url(url)
                .header("Content-Type", "application/json; charset=utf-8")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            if (config.apiKey.isNotBlank()) {
                builder.header("Authorization", "Bearer ${config.apiKey.trim()}")
            }
        }

        LlmProviderType.GEMINI -> {
            val model = config.effectiveModel.removePrefix("models/")
            val url = base.newBuilder().addPathSegments("models/$model:generateContent").build()
            val payload = buildJsonObject {
                putJsonArray("contents") {
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            add(buildJsonObject { put("text", "ping") })
                        }
                    })
                }
                putJsonObject("generationConfig") {
                    put("maxOutputTokens", 1)
                }
            }
            builder
                .url(url)
                .header("x-goog-api-key", config.apiKey.trim())
                .header("Content-Type", "application/json; charset=utf-8")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        }
    }
    return builder.build()
}
