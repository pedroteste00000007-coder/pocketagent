package dev.pocketagent.app.data.llm

import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.LlmProviderType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiCompatibleProviderTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val provider = OpenAiCompatibleProvider(json, OkHttpClient())
    private val config = AgentConfig(
        provider = LlmProviderType.OPENAI_COMPATIBLE,
        apiKey = "test-key",
        baseUrl = "https://example.test/v1",
        model = "test-model",
    )

    @Test
    fun `sse joins data lines and reassembles fragmented tool calls`() {
        val sse = """
data: {"choices":[{"delta":
data: {"reasoning_content":"penso"}}]}

data: {"choices":[{"delta":{"content":"Olá"}}]}

data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"fs_read","arguments":"{\"path\":"}}]}}]}

data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"a.txt\"}"}}]}}]}

data: [DONE]
""".trimIndent()

        val events = mutableListOf<LlmEvent>()
        provider.readSse(Buffer().writeUtf8(sse)) { events += it }

        assertEquals(LlmEvent.ReasoningDelta("penso"), events[0])
        assertEquals(LlmEvent.TextDelta("Olá"), events[1])
        val tool = events.filterIsInstance<LlmEvent.ToolCall>().single()
        assertEquals("call_1", tool.id)
        assertEquals("fs_read", tool.name)
        assertEquals("""{"path":"a.txt"}""", tool.arguments)
        assertEquals(LlmEvent.Done, events.last())
    }

    @Test
    fun `sse flushes a final event without a trailing blank line`() {
        val sse = """data: {"choices":[{"delta":{"content":"fim"}}]}"""
        val events = mutableListOf<LlmEvent>()
        provider.readSse(Buffer().writeUtf8(sse)) { events += it }

        assertEquals(listOf(LlmEvent.TextDelta("fim"), LlmEvent.Done), events)
    }

    @Test
    fun `non streaming fallback reads text and tool calls`() {
        val body = """
            {"choices":[{"message":{"content":"feito","tool_calls":[
              {"id":"c1","function":{"name":"fs_write","arguments":"{\"path\":\"x.txt\"}"}}
            ]}}]}
        """.trimIndent()

        val events = provider.parseNonStreaming(body)

        assertEquals(LlmEvent.TextDelta("feito"), events[0])
        val tool = events.filterIsInstance<LlmEvent.ToolCall>().single()
        assertEquals("c1", tool.id)
        assertEquals("fs_write", tool.name)
        assertEquals("""{"path":"x.txt"}""", tool.arguments)
        assertEquals(LlmEvent.Done, events.last())
    }

    @Test
    fun `payload serializes tools and assistant tool calls`() {
        val schema = kotlinx.serialization.json.buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") { put("type", "string") }
            }
        }
        val request = LlmRequest(
            systemPrompt = "sys",
            messages = listOf(
                LlmMessage(
                    role = LlmRole.ASSISTANT,
                    text = "",
                    toolCalls = listOf(LlmToolCall("call_1", "fs_read", """{"path":"a.txt"}""")),
                ),
            ),
            tools = listOf(LlmToolSpec("fs_read", "read", schema)),
        )

        val payload = provider.buildPayload(config, request)

        assertEquals("test-model", payload["model"]!!.jsonPrimitive.content)
        val function = payload["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject
        assertEquals("fs_read", function["name"]!!.jsonPrimitive.content)
        assertEquals("read", function["description"]!!.jsonPrimitive.content)
        assertEquals("object", function["parameters"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val assistant = payload["messages"]!!.jsonArray[1].jsonObject
        assertEquals(JsonNull, assistant["content"])
        val call = assistant["tool_calls"]!!.jsonArray[0].jsonObject
        assertEquals("call_1", call["id"]!!.jsonPrimitive.content)
        assertEquals(
            """{"path":"a.txt"}""",
            call["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `provider error is surfaced without done`() {
        val sse = """data: {"error":{"message":"limite atingido"}}"""
        val events = mutableListOf<LlmEvent>()
        provider.readSse(Buffer().writeUtf8(sse)) { events += it }

        assertTrue(events.single() is LlmEvent.Error)
        assertTrue(events.none { it is LlmEvent.Done })
    }
}
