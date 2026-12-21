package dev.pocketagent.app.data.llm

import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.LlmProviderType
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

class NetworkLlmProviderFactory(
    private val json: Json,
    private val client: OkHttpClient = defaultLlmHttpClient(),
) : LlmProviderFactory {

    private val openAi by lazy { OpenAiCompatibleProvider(json, client) }
    private val gemini by lazy { GeminiProvider(json, client) }

    override fun create(config: AgentConfig): LlmProvider = when (config.provider) {
        LlmProviderType.OPENAI_COMPATIBLE -> openAi
        LlmProviderType.GEMINI -> gemini
    }
}
