package dev.pocketagent.app.data.llm

import dev.pocketagent.app.TestHttpResponse
import dev.pocketagent.app.TestHttpServer
import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.LlmProviderType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderProbeTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test
    fun `openai probe posts a minimal non streaming completion`() {
        val config = AgentConfig(
            provider = LlmProviderType.OPENAI_COMPATIBLE,
            apiKey = "sk-test",
            baseUrl = "https://example.test/v1",
            model = "gpt-test",
        )

        val request = buildProbeRequest(config)
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        val payload = json.parseToJsonElement(body).jsonObject

        assertEquals("https://example.test/v1/chat/completions", request.url.toString())
        assertEquals("POST", request.method)
        assertEquals("Bearer sk-test", request.header("Authorization"))
        assertEquals("gpt-test", payload["model"]!!.jsonPrimitive.content)
        assertEquals("false", payload["stream"]!!.jsonPrimitive.content)
        assertEquals("1", payload["max_tokens"]!!.jsonPrimitive.content)
        val message = payload["messages"]!!.jsonArray[0].jsonObject
        assertEquals("ping", message["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `gemini probe posts generateContent with api key header`() {
        val config = AgentConfig(
            provider = LlmProviderType.GEMINI,
            apiKey = "gem-key",
            baseUrl = "https://example.test/v1",
            model = "models/gemini-test",
        )

        val request = buildProbeRequest(config)
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        val payload = json.parseToJsonElement(body).jsonObject

        assertEquals(
            "https://example.test/v1/models/gemini-test:generateContent",
            request.url.toString(),
        )
        assertEquals("gem-key", request.header("x-goog-api-key"))
        val part = payload["contents"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray[0].jsonObject
        assertEquals("ping", part["text"]!!.jsonPrimitive.content)
        assertEquals(
            "1",
            payload["generationConfig"]!!.jsonObject["maxOutputTokens"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `probe reports success on 2xx`() = runBlocking {
        val server = TestHttpServer {
            TestHttpResponse(200, """{"choices":[{"message":{"content":"pong"}}]}""")
        }
        try {
            val config = AgentConfig(
                provider = LlmProviderType.OPENAI_COMPATIBLE,
                apiKey = "sk-test",
                baseUrl = "${server.baseUrl}/v1",
                model = "gpt-test",
            )

            val result = ProviderProbe(OkHttpClient()).test(config)

            assertTrue(result.message, result.ok)
            assertTrue(result.message.contains("200"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `probe surfaces provider HTTP error`() = runBlocking {
        val server = TestHttpServer {
            TestHttpResponse(401, """{"error":{"message":"chave inválida"}}""")
        }
        try {
            val config = AgentConfig(
                provider = LlmProviderType.OPENAI_COMPATIBLE,
                apiKey = "sk-bad",
                baseUrl = "${server.baseUrl}/v1",
                model = "gpt-test",
            )

            val result = ProviderProbe(OkHttpClient()).test(config)

            assertFalse(result.ok)
            assertTrue(result.message, result.message.startsWith("HTTP 401"))
            assertTrue(result.message, result.message.contains("chave inválida"))
        } finally {
            server.close()
        }
    }
}
