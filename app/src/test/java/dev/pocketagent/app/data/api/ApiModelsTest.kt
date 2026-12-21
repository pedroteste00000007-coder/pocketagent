package dev.pocketagent.app.data.api

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiModelsTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private fun obj(raw: String) = json.parseToJsonElement(raw).jsonObject

    @Test
    fun `parseSession derives busy from time`() {
        val busy = parseSession(
            obj("""{"id":"ses_1","title":"Trabalho","time":{"created":10,"updated":20,"busy":30,"idle":25}}"""),
        )
        assertNotNull(busy)
        assertTrue(busy!!.busy)
        assertEquals("Trabalho", busy.title)
        assertEquals(20L, busy.updated)

        val idle = parseSession(
            obj("""{"id":"ses_2","time":{"created":10,"updated":20,"busy":30,"idle":40}}"""),
        )
        assertFalse(idle!!.busy)
    }

    @Test
    fun `parseSessions reads data array and skips invalid nodes`() {
        val sessions = parseSessions(
            obj("""{"data":[{"id":"ses_1","title":"a","time":{"created":1}},{"title":"sem id"},{"id":"ses_2","title":"b","time":{"created":2,"busy":3}}]}"""),
        )
        assertEquals(listOf("ses_1", "ses_2"), sessions.map { it.id })
        assertTrue(sessions[1].busy)
    }

    @Test
    fun `assistant parts get sequential ordinals per type`() {
        val messages = parseMessages(
            obj(
                """
                {"data":[{"id":"msg_1","type":"assistant","time":{"created":1},"content":[
                  {"type":"text","text":"a"},
                  {"type":"reasoning","text":"r1"},
                  {"type":"text","text":"b"},
                  {"type":"reasoning","text":"r2"},
                  {"type":"tool","id":"t1","name":"bash","state":{"status":"completed","input":{"cmd":"ls"},"content":[{"type":"text","text":"ok"}]}}
                ]}]}
                """.trimIndent(),
            ),
        )

        val parts = messages.single().parts
        val texts = parts.filterIsInstance<MessagePart.Text>()
        val reasoning = parts.filterIsInstance<MessagePart.Reasoning>()
        val tool = parts.filterIsInstance<MessagePart.Tool>().single()

        assertEquals(listOf(0, 1), texts.map { it.ordinal })
        assertEquals(listOf("a", "b"), texts.map { it.text })
        assertEquals(listOf(0, 1), reasoning.map { it.ordinal })
        assertEquals(listOf("r1", "r2"), reasoning.map { it.text })
        assertEquals(ToolStatus.COMPLETED, tool.status)
        assertEquals("ok", tool.output)
    }

    @Test
    fun `parseMessage reads user text and system roles`() {
        val user = parseMessage(obj("""{"id":"u1","type":"user","time":{"created":5},"text":"oi"}"""))
        assertEquals(MessageRole.USER, user!!.role)
        assertEquals("oi", user.plainText)

        val system = parseMessage(obj("""{"id":"s1","type":"synthetic","text":"resumo"}"""))
        assertEquals(MessageRole.SYSTEM, system!!.role)
        assertEquals("resumo", system.plainText)

        assertNull(parseMessage(obj("""{"id":"x","type":"unknown"}""")))
    }

    @Test
    fun `parseEvent accepts raw json`() {
        val event = parseEvent(
            """{"id":"evt_1","created":123,"type":"session.idle","data":{"sessionID":"ses_1"}}""",
            json,
        )
        assertNotNull(event)
        assertEquals("evt_1", event!!.id)
        assertEquals("session.idle", event.type)
        assertEquals("ses_1", event.data.str("sessionID"))
    }

    @Test
    fun `parseEvent accepts a quoted json payload`() {
        val inner = """{"id":"evt_2","created":456,"type":"session.text.delta","data":{"sessionID":"ses_1","delta":"x"}}"""
        val quoted = json.encodeToString(inner)
        val event = parseEvent(quoted, json)
        assertNotNull(event)
        assertEquals("evt_2", event!!.id)
        assertEquals("session.text.delta", event.type)
        assertEquals("x", event.data.str("delta"))
    }

    @Test
    fun `parseEvent rejects garbage`() {
        assertNull(parseEvent("", json))
        assertNull(parseEvent("not json", json))
        assertNull(parseEvent("""{"data":{}}""", json))
    }

    @Test
    fun `parsePermission reads resources and message`() {
        val prompt = parsePermission(
            obj("""{"id":"per_1","sessionID":"ses_1","action":"bash","resources":["ls","pwd"],"message":"rodar?"}"""),
        )
        assertNotNull(prompt)
        assertEquals("per_1", prompt!!.id)
        assertEquals(listOf("ls", "pwd"), prompt.resources)
        assertEquals("rodar?", prompt.message)
    }

    @Test
    fun `contentToText joins text parts`() {
        val content = json.parseToJsonElement(
            """[{"type":"text","text":"linha 1"},{"type":"file","uri":"file:///a"},{"type":"text","text":"linha 2"}]""",
        )
        assertEquals("linha 1\n[arquivo] file:///a\nlinha 2", contentToText(content))
        assertNull(contentToText(json.parseToJsonElement("[]")))
    }
}
