package dev.pocketagent.app.data.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiProviderTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val provider = GeminiProvider(json, OkHttpClient())

    @Test
    fun `tool parameters drop additionalProperties recursively`() {
        val schema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonObject("properties") {
                putJsonObject("path") {
                    put("type", "string")
                    put("additionalProperties", false)
                }
                putJsonObject("options") {
                    put("type", "array")
                    putJsonObject("items") {
                        put("type", "object")
                        put("additionalProperties", true)
                        putJsonObject("properties") {
                            putJsonObject("nested") {
                                put("type", "string")
                                put("additionalProperties", false)
                            }
                        }
                    }
                }
            }
        }
        val request = LlmRequest(
            systemPrompt = "sys",
            messages = emptyList(),
            tools = listOf(LlmToolSpec("fs_read", "read a file", schema)),
        )

        val payload = provider.buildPayload(request)
        val parameters = payload["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!
            .jsonArray[0].jsonObject["parameters"]!!

        assertFalse(parameters.containsKeyRecursively("additionalProperties"))
        assertEquals("object", parameters.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `sse joins multiple data lines and flushes at eof`() {
        val sse = """
data: {"candidates":[{"content":{"parts":[
data: {"text":"Olá"}]}}]}

data: {"candidates":[{"content":{"parts":[{"text":" mundo","thought":true}]}}]}

data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"fs_read","args":{"path":"a.txt"}}}]}}]}
""".trimIndent()

        val events = mutableListOf<LlmEvent>()
        provider.readSse(Buffer().writeUtf8(sse)) { events += it }

        assertEquals(
            listOf(LlmEvent.TextDelta("Olá"), LlmEvent.ReasoningDelta(" mundo")),
            events.take(2),
        )
        val tool = events.filterIsInstance<LlmEvent.ToolCall>().single()
        assertEquals("fs_read", tool.name)
        assertTrue(tool.arguments.contains("\"a.txt\""))
        assertEquals(LlmEvent.Done, events.last())
    }

    @Test
    fun `sse ignores comments and blank payloads`() {
        val sse = """
: keep-alive

data:

data: {"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}

"""
        val events = mutableListOf<LlmEvent>()
        provider.readSse(Buffer().writeUtf8(sse)) { events += it }

        assertEquals(listOf(LlmEvent.TextDelta("ok"), LlmEvent.Done), events)
    }

    @Test
    fun `non streaming fallback parses object and array`() {
        val single = provider.parseNonStreaming(
            """{"candidates":[{"content":{"parts":[{"text":"um"}]}}]}""",
        )
        assertEquals(LlmEvent.TextDelta("um"), single.first())
        assertEquals(LlmEvent.Done, single.last())

        val array = provider.parseNonStreaming(
            """[{"candidates":[{"content":{"parts":[{"text":"a"}]}}]},""" +
                """{"candidates":[{"content":{"parts":[{"text":"b","thought":true}]}}]}]""",
        )
        assertEquals(
            listOf(LlmEvent.TextDelta("a"), LlmEvent.ReasoningDelta("b"), LlmEvent.Done),
            array,
        )
    }

    @Test
    fun `provider error is surfaced and stops the stream`() {
        val sse = """data: {"error":{"message":"chave inválida"}}"""
        val events = mutableListOf<LlmEvent>()
        provider.readSse(Buffer().writeUtf8(sse)) { events += it }

        val error = events.filterIsInstance<LlmEvent.Error>().single()
        assertTrue(error.message.contains("chave inválida"))
        assertTrue(events.none { it is LlmEvent.Done })
    }
}

private fun JsonElement.containsKeyRecursively(key: String): Boolean = when (this) {
    is JsonObject -> containsKey(key) || values.any { it.containsKeyRecursively(key) }
    is JsonArray -> any { it.containsKeyRecursively(key) }
    else -> false
}
