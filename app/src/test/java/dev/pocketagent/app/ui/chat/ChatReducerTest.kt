package dev.pocketagent.app.ui.chat

import dev.pocketagent.app.data.api.MessagePart
import dev.pocketagent.app.data.api.MessageRole
import dev.pocketagent.app.data.api.ToolStatus
import dev.pocketagent.app.data.api.V2Event
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatReducerTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun event(
        type: String,
        data: String,
        id: String = "evt_1",
        created: Long = 1L,
    ) = V2Event(
        id = id,
        created = created,
        type = type,
        data = json.parseToJsonElement(data).jsonObject,
    )

    private fun ChatContent.apply(event: V2Event, session: String = SESSION): ChatContent =
        reduceChatEvent(this, event, session)?.content ?: this

    @Test
    fun `text deltas accumulate in one assistant message`() {
        var content = ChatContent()
        content = content.apply(event("session.text.started", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":0}"""))
        content = content.apply(event("session.text.delta", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":0,"delta":"Olá"}"""))
        content = content.apply(event("session.text.delta", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":0,"delta":" mundo"}"""))

        val message = content.messages.single()
        assertEquals(MessageRole.ASSISTANT, message.role)
        val text = message.parts.filterIsInstance<MessagePart.Text>().single()
        assertEquals("Olá mundo", text.text)
        assertEquals(0, text.ordinal)

        content = content.apply(event("session.text.ended", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":0,"text":"Olá mundo!"}"""))
        assertEquals("Olá mundo!", (content.messages.single().parts.single() as MessagePart.Text).text)
    }

    @Test
    fun `distinct ordinals stay distinct parts`() {
        var content = ChatContent()
        content = content.apply(event("session.text.delta", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":0,"delta":"a"}"""))
        content = content.apply(event("session.text.delta", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":1,"delta":"b"}"""))
        content = content.apply(event("session.text.delta", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":0,"delta":"!"}"""))

        val texts = content.messages.single().parts.filterIsInstance<MessagePart.Text>()
        assertEquals(listOf(0, 1), texts.map { it.ordinal })
        assertEquals(listOf("a!", "b"), texts.map { it.text })
    }

    @Test
    fun `reasoning streams separately from text`() {
        var content = ChatContent()
        content = content.apply(event("session.reasoning.started", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":2}"""))
        content = content.apply(event("session.reasoning.delta", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":2,"delta":"pensando"}"""))
        content = content.apply(event("session.text.delta", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","ordinal":0,"delta":"resposta"}"""))

        val parts = content.messages.single().parts
        val reasoning = parts.filterIsInstance<MessagePart.Reasoning>().single()
        assertEquals(2, reasoning.ordinal)
        assertEquals("pensando", reasoning.text)
        assertEquals("resposta", parts.filterIsInstance<MessagePart.Text>().single().text)
    }

    @Test
    fun `tool lifecycle updates one tool part`() {
        var content = ChatContent()
        content = content.apply(event("session.tool.input.started", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","id":"tool_1","name":"bash"}"""))
        content = content.apply(event("session.tool.called", """{"sessionID":"$SESSION","assistantMessageID":"msg_1","id":"tool_1","input":{"command":"ls"}}"""))
        content = content.apply(
            event(
                "session.tool.success",
                """{"sessionID":"$SESSION","assistantMessageID":"msg_1","id":"tool_1","content":[{"type":"text","text":"arquivo.txt"}]}""",
            ),
        )

        val tool = content.messages.single().parts.filterIsInstance<MessagePart.Tool>().single()
        assertEquals("bash", tool.name)
        assertEquals(ToolStatus.COMPLETED, tool.status)
        assertTrue(tool.input.contains("ls"))
        assertEquals("arquivo.txt", tool.output)
        assertNull(tool.error)
    }

    @Test
    fun `tool failure records the error`() {
        var content = ChatContent()
        content = content.apply(
            event(
                "session.tool.failed",
                """{"sessionID":"$SESSION","assistantMessageID":"msg_1","id":"tool_1","error":{"message":"permissão negada"}}""",
            ),
        )
        val tool = content.messages.single().parts.filterIsInstance<MessagePart.Tool>().single()
        assertEquals(ToolStatus.ERROR, tool.status)
        assertEquals("permissão negada", tool.error)
    }

    @Test
    fun `execution events drive busy and reload`() {
        val started = reduceChatEvent(ChatContent(), event("session.execution.started", """{"sessionID":"$SESSION"}"""), SESSION)!!
        assertTrue(started.content.busy)
        assertFalse(started.reload)

        val succeeded = reduceChatEvent(started.content, event("session.execution.succeeded", """{"sessionID":"$SESSION"}"""), SESSION)!!
        assertFalse(succeeded.content.busy)
        assertTrue(succeeded.reload)

        val idle = reduceChatEvent(ChatContent(busy = true), event("session.idle", """{"sessionID":"$SESSION"}"""), SESSION)!!
        assertFalse(idle.content.busy)
        assertTrue(idle.reload)

        val failed = reduceChatEvent(
            ChatContent(busy = true),
            event("session.execution.failed", """{"sessionID":"$SESSION","error":{"message":"falhou"}}"""),
            SESSION,
        )!!
        assertFalse(failed.content.busy)
        assertTrue(failed.reload)
        assertEquals("falhou", failed.content.error)
    }

    @Test
    fun `status event maps busy and idle`() {
        val busy = ChatContent().apply(event("session.status", """{"sessionID":"$SESSION","status":{"type":"busy"}}"""))
        assertTrue(busy.busy)
        val retry = ChatContent().apply(event("session.status", """{"sessionID":"$SESSION","status":{"type":"retry"}}"""))
        assertTrue(retry.busy)
        val idle = ChatContent(busy = true).apply(event("session.status", """{"sessionID":"$SESSION","status":{"type":"idle"}}"""))
        assertFalse(idle.busy)
    }

    @Test
    fun `events from another session are ignored`() {
        val result = reduceChatEvent(
            ChatContent(),
            event("session.text.delta", """{"sessionID":"ses_outra","assistantMessageID":"m","ordinal":0,"delta":"x"}"""),
            SESSION,
        )
        assertNull(result)
    }

    @Test
    fun `permission asked is deduplicated and replied removes it`() {
        var content = ChatContent()
        val asked = """{"id":"per_1","sessionID":"$SESSION","action":"bash","resources":["ls"]}"""
        content = content.apply(event("permission.asked", asked))
        content = content.apply(event("permission.asked", asked))
        assertEquals(listOf("per_1"), content.permissions.map { it.id })

        content = content.apply(event("permission.replied", """{"sessionID":"$SESSION","requestID":"per_1"}"""))
        assertTrue(content.permissions.isEmpty())
    }

    @Test
    fun `renamed and deleted update title and error`() {
        val renamed = ChatContent().apply(event("session.renamed", """{"sessionID":"$SESSION","title":"Novo nome"}"""))
        assertEquals("Novo nome", renamed.sessionTitle)

        val deleted = ChatContent(busy = true).apply(event("session.deleted", """{"sessionID":"$SESSION"}"""))
        assertFalse(deleted.busy)
        assertEquals("Esta sessão foi excluída no servidor.", deleted.error)
    }

    private companion object {
        const val SESSION = "ses_1"
    }
}
