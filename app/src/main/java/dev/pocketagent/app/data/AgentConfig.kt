package dev.pocketagent.app.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class LlmProviderType(
    val id: String,
    val label: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
) {
    OPENAI_COMPATIBLE(
        id = "openai",
        label = "OpenAI compatível",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
    ),
    GEMINI(
        id = "gemini",
        label = "Google Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.0-flash",
    );

    companion object {
        fun fromId(id: String?): LlmProviderType =
            entries.firstOrNull { it.id == id } ?: OPENAI_COMPATIBLE
    }
}

/**
 * Per-provider settings. [baseUrl] and [model] may be blank: the provider's
 * defaults apply. Local endpoints (Ollama, LM Studio, ...) don't need a key.
 */
data class AgentConfig(
    val provider: LlmProviderType = LlmProviderType.OPENAI_COMPATIBLE,
    val apiKey: String = "",
    val baseUrl: String = "",
    val model: String = "",
    val workspaceUri: String = "",
) {
    val effectiveBaseUrl: String
        get() {
            val raw = baseUrl.trim().ifBlank { provider.defaultBaseUrl }
            val withScheme = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
                raw
            } else {
                "https://$raw"
            }
            return withScheme.trimEnd('/')
        }

    val effectiveModel: String
        get() = model.trim().ifBlank { provider.defaultModel }

    val isLocalEndpoint: Boolean
        get() {
            val host = effectiveBaseUrl.toHttpUrlOrNull()?.host ?: return false
            return host == "localhost" ||
                host == "127.0.0.1" ||
                host == "::1" ||
                host == "10.0.2.2"
        }

    val isConfigured: Boolean
        get() = effectiveBaseUrl.toHttpUrlOrNull() != null &&
            effectiveModel.isNotBlank() &&
            (apiKey.isNotBlank() || isLocalEndpoint)
}
