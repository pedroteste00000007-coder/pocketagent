package dev.pocketagent.app.data.llm

import com.sun.net.httpserver.HttpServer
import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.LlmProviderType
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ProviderProbeTest {

    private lateinit var server: HttpServer
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    private fun baseUrl(): String = "http://127.0.0.1:${server.address.port}/v1"

    @Test
    fun `openai probe posts a minimal non streaming completion`() {
        val config = AgentConfig(
            provider = LlmProviderType.OPENAI_COMPATIBLE,
            apiKey = "sk-test",
            baseUrl = baseUrl(),
            model = "gpt-test",
        )

        val request = buildProbeRequest(config)
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        val payload = json.parseToJsonElement(body).jsonObject

        assertEquals("http://127.0.0.1:${server.address.port}/v1/chat/completions", request.url.toString())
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
            baseUrl = baseUrl(),
            model = "models/gemini-test",
        )

        val request = buildProbeRequest(config)
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        val payload = json.parseToJsonElement(body).jsonObject

        assertEquals(
            "http://127.0.0.1:${server.address.port}/v1/models/gemini-test:generateContent",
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
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.readBytes()
            val response = """{"choices":[{"message":{"content":"pong"}}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        val config = AgentConfig(
            provider = LlmProviderType.OPENAI_COMPATIBLE,
            apiKey = "sk-test",
            baseUrl = baseUrl(),
            model = "gpt-test",
        )

        val result = ProviderProbe(OkHttpClient()).test(config)

        assertTrue(result.message, result.ok)
        assertTrue(result.message.contains("200"))
    }

    @Test
    fun `probe surfaces provider HTTP error`() = runBlocking {
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.readBytes()
            val response = """{"error":{"message":"chave inválida"}}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(401, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        val config = AgentConfig(
            provider = LlmProviderType.OPENAI_COMPATIBLE,
            apiKey = "sk-bad",
            baseUrl = baseUrl(),
            model = "gpt-test",
        )

        val result = ProviderProbe(OkHttpClient()).test(config)

        assertFalse(result.ok)
        assertTrue(result.message, result.message.startsWith("HTTP 401"))
        assertTrue(result.message, result.message.contains("chave inválida"))
    }
}
