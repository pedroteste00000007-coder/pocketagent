package dev.pocketagent.app.core.agent

import dev.pocketagent.app.core.InMemoryAgentStore
import dev.pocketagent.app.core.InMemoryMemoryStore
import dev.pocketagent.app.core.InMemoryPermissionStore
import dev.pocketagent.app.core.ScriptedProvider
import dev.pocketagent.app.core.tools.AgentTool
import dev.pocketagent.app.core.tools.FsTools
import dev.pocketagent.app.core.tools.LocalWorkspace
import dev.pocketagent.app.core.tools.RiskLevel
import dev.pocketagent.app.core.tools.ToolContext
import dev.pocketagent.app.core.tools.ToolContextFactory
import dev.pocketagent.app.core.tools.ToolRegistry
import dev.pocketagent.app.core.tools.Workspace
import dev.pocketagent.app.core.tools.objectSchema
import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.LlmProviderType
import dev.pocketagent.app.data.llm.LlmEvent
import dev.pocketagent.app.data.llm.LlmProviderFactory
import dev.pocketagent.app.data.llm.LlmRole
import dev.pocketagent.app.data.model.MessagePart
import dev.pocketagent.app.data.model.MessageRole
import dev.pocketagent.app.data.model.ToolStatus
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private class BlockingTool : AgentTool {
    override val name = "blocking_tool"
    override val description = "Suspends until the run is cancelled."
    override val jsonSchema: JsonObject = objectSchema(emptyMap())
    override val riskLevel = RiskLevel.LOW

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        awaitCancellation()
    }
}

class AgentOrchestratorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val httpClient = OkHttpClient()
    private val config = AgentConfig(
        provider = LlmProviderType.OPENAI_COMPATIBLE,
        apiKey = "test-key",
        baseUrl = "https://example.test/v1",
        model = "test-model",
    )

    private inner class Harness(
        responses: List<List<LlmEvent>>,
        extraTools: List<AgentTool> = emptyList(),
        scope: CoroutineScope,
        maxContextChars: Int = AgentOrchestrator.DEFAULT_MAX_CONTEXT_CHARS,
    ) {
        val workspaceRoot: File = tempFolder.newFolder()
        val provider = ScriptedProvider(responses)
        val store = InMemoryAgentStore()
        val memory = InMemoryMemoryStore()
        val permissions = InMemoryPermissionStore()
        val workspace: Workspace = LocalWorkspace(workspaceRoot)
        val orchestrator = AgentOrchestrator(
            store = store,
            configProvider = { config },
            providerFactory = LlmProviderFactory { provider },
            tools = ToolRegistry(FsTools.all() + extraTools),
            contextFactory = ToolContextFactory { sessionId, callId, _ ->
                ToolContext(
                    sessionId = sessionId,
                    callId = callId,
                    workspace = workspace,
                    memory = memory,
                    httpClient = httpClient,
                    json = json,
                )
            },
            permissions = permissions,
            scope = scope,
            json = json,
            maxContextChars = maxContextChars,
        )
    }

    private suspend fun AgentOrchestrator.awaitIdle(sessionId: String) {
        runs.first { sessionId !in it }
    }

    private suspend fun AgentOrchestrator.awaitPending(sessionId: String): PendingPermission =
        pendingPermissions.first { list -> list.any { it.sessionId == sessionId } }
            .first { it.sessionId == sessionId }

    private fun List<MessagePart>.singleTool(): MessagePart.Tool =
        filterIsInstance<MessagePart.Tool>().single()

    @Test
    fun `text response streams and finishes the run`() = runTest {
        val harness = Harness(
            responses = listOf(listOf(LlmEvent.TextDelta("Olá"), LlmEvent.TextDelta("!"), LlmEvent.Done)),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "Oi agente"))
        harness.orchestrator.awaitIdle(session.id)

        val messages = harness.store.getMessages(session.id)
        assertEquals(2, messages.size)
        assertEquals(MessageRole.USER, messages[0].role)
        assertEquals("Oi agente", messages[0].plainText)
        assertEquals(MessageRole.ASSISTANT, messages[1].role)
        assertEquals("Olá!", messages[1].plainText)
        assertNull(messages[1].error)
        assertEquals("Oi agente", harness.store.getSession(session.id)?.title)

        val request = harness.provider.requests.single()
        assertEquals(config, harness.provider.configs.single())
        assertTrue(request.systemPrompt.isNotBlank())
        assertTrue(request.tools.any { it.name == "fs_read" })
        assertTrue(request.tools.any { it.name == "fs_write" })
        assertEquals(LlmRole.USER, request.messages.last().role)
        assertEquals("Oi agente", request.messages.last().text)
        assertTrue(harness.orchestrator.runs.value.isEmpty())
    }

    @Test
    fun `low risk tool executes without asking and result is replayed`() = runTest {
        val harness = Harness(
            responses = listOf(
                listOf(
                    LlmEvent.ToolCall("call-1", "fs_read", """{"path":"dados.txt"}"""),
                    LlmEvent.Done,
                ),
                listOf(LlmEvent.TextDelta("Feito."), LlmEvent.Done),
            ),
            scope = backgroundScope,
        )
        File(harness.workspaceRoot, "dados.txt").writeText("conteúdo do arquivo")
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "Leia dados.txt"))
        harness.orchestrator.awaitIdle(session.id)

        assertTrue(harness.orchestrator.pendingPermissions.value.isEmpty())
        val messages = harness.store.getMessages(session.id)
        assertEquals(3, messages.size)
        val tool = messages.flatMap { it.parts }.singleTool()
        assertEquals("fs_read", tool.name)
        assertEquals("call-1", tool.id)
        assertEquals(ToolStatus.COMPLETED, tool.status)
        assertTrue(tool.output.orEmpty().contains("conteúdo do arquivo"))
        assertEquals("Feito.", messages.last().plainText)

        assertEquals(2, harness.provider.requests.size)
        val second = harness.provider.requests[1].messages
        val assistantCall = second.first { it.role == LlmRole.ASSISTANT && it.toolCalls.isNotEmpty() }
        assertTrue(assistantCall.toolCalls.any { it.id == "call-1" && it.name == "fs_read" })
        val toolResult = second.first { it.role == LlmRole.TOOL }
        assertEquals("call-1", toolResult.toolCallId)
        assertEquals("fs_read", toolResult.toolName)
        assertTrue(toolResult.text.contains("conteúdo do arquivo"))
    }

    @Test
    fun `write tool waits for permission and runs once approved`() = runTest {
        val harness = Harness(
            responses = listOf(
                listOf(
                    LlmEvent.ToolCall(
                        "call-w",
                        "fs_write",
                        """{"path":"sub/saida.txt","content":"olá mundo"}""",
                    ),
                    LlmEvent.Done,
                ),
                listOf(LlmEvent.TextDelta("Arquivo salvo."), LlmEvent.Done),
            ),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "Crie o arquivo"))
        val pending = harness.orchestrator.awaitPending(session.id)
        assertEquals("fs_write", pending.toolName)
        assertEquals(RiskLevel.WRITE, pending.riskLevel)
        assertTrue(pending.input.contains("sub/saida.txt"))
        assertTrue(harness.orchestrator.runs.value[session.id]?.awaitingPermission == true)
        assertFalse(File(harness.workspaceRoot, "sub/saida.txt").exists())

        assertTrue(harness.orchestrator.replyPermission(pending.id, PermissionDecision.ONCE))
        harness.orchestrator.awaitIdle(session.id)

        assertEquals("olá mundo", File(harness.workspaceRoot, "sub/saida.txt").readText())
        assertTrue(harness.permissions.alwaysGranted().isEmpty())
        assertTrue(harness.orchestrator.pendingPermissions.value.isEmpty())
        val messages = harness.store.getMessages(session.id)
        val tool = messages.flatMap { it.parts }.singleTool()
        assertEquals(ToolStatus.COMPLETED, tool.status)
        assertEquals("Arquivo salvo.", messages.last().plainText)
    }

    @Test
    fun `always decision grants the tool for later runs`() = runTest {
        val harness = Harness(
            responses = listOf(
                listOf(
                    LlmEvent.ToolCall("call-1", "fs_write", """{"path":"a.txt","content":"um"}"""),
                    LlmEvent.Done,
                ),
                listOf(LlmEvent.TextDelta("um feito"), LlmEvent.Done),
                listOf(
                    LlmEvent.ToolCall("call-2", "fs_write", """{"path":"a.txt","content":"dois"}"""),
                    LlmEvent.Done,
                ),
                listOf(LlmEvent.TextDelta("dois feito"), LlmEvent.Done),
            ),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "primeiro"))
        val pending = harness.orchestrator.awaitPending(session.id)
        assertTrue(harness.orchestrator.replyPermission(pending.id, PermissionDecision.ALWAYS))
        harness.orchestrator.awaitIdle(session.id)
        assertEquals("um", File(harness.workspaceRoot, "a.txt").readText())
        assertEquals(setOf("fs_write"), harness.permissions.alwaysGranted())

        assertNull(harness.orchestrator.send(session.id, "segundo"))
        harness.orchestrator.awaitIdle(session.id)
        assertEquals("dois", File(harness.workspaceRoot, "a.txt").readText())
        assertTrue(harness.orchestrator.pendingPermissions.value.isEmpty())
        assertEquals(4, harness.provider.requests.size)
        val tools = harness.store.getMessages(session.id).flatMap { it.parts }
            .filterIsInstance<MessagePart.Tool>()
        assertEquals(2, tools.size)
        assertTrue(tools.all { it.status == ToolStatus.COMPLETED })
    }

    @Test
    fun `rejected tool is reported to the model and the loop continues`() = runTest {
        val harness = Harness(
            responses = listOf(
                listOf(
                    LlmEvent.ToolCall("call-r", "fs_write", """{"path":"negado.txt","content":"x"}"""),
                    LlmEvent.Done,
                ),
                listOf(LlmEvent.TextDelta("Tudo bem, não escrevi."), LlmEvent.Done),
            ),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "escreva"))
        val pending = harness.orchestrator.awaitPending(session.id)
        assertTrue(harness.orchestrator.replyPermission(pending.id, PermissionDecision.REJECT))
        harness.orchestrator.awaitIdle(session.id)

        assertFalse(File(harness.workspaceRoot, "negado.txt").exists())
        val messages = harness.store.getMessages(session.id)
        val tool = messages.flatMap { it.parts }.singleTool()
        assertEquals(ToolStatus.ERROR, tool.status)
        assertEquals("Permissão negada pelo usuário", tool.error)
        assertEquals("Tudo bem, não escrevi.", messages.last().plainText)
        assertEquals(2, harness.provider.requests.size)
        val toolResult = harness.provider.requests[1].messages.first { it.role == LlmRole.TOOL }
        assertTrue(toolResult.text.contains("Permissão negada pelo usuário"))
    }

    @Test
    fun `unknown tool is reported without breaking the loop`() = runTest {
        val harness = Harness(
            responses = listOf(
                listOf(LlmEvent.ToolCall("call-u", "nao_existe", "{}"), LlmEvent.Done),
                listOf(LlmEvent.TextDelta("Sem essa ferramenta."), LlmEvent.Done),
            ),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "use a ferramenta"))
        harness.orchestrator.awaitIdle(session.id)

        val messages = harness.store.getMessages(session.id)
        val tool = messages.flatMap { it.parts }.singleTool()
        assertEquals(ToolStatus.ERROR, tool.status)
        assertTrue(tool.error.orEmpty().contains("Ferramenta desconhecida"))
        assertEquals("Sem essa ferramenta.", messages.last().plainText)
    }

    @Test
    fun `stop during tool execution marks the tool as interrupted`() = runTest {
        val harness = Harness(
            responses = listOf(
                listOf(LlmEvent.ToolCall("call-s", "blocking_tool", "{}"), LlmEvent.Done),
                listOf(LlmEvent.TextDelta("não deveria"), LlmEvent.Done),
            ),
            extraTools = listOf(BlockingTool()),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "rode"))
        harness.orchestrator.runs.first { it[session.id]?.phase == RunPhase.TOOL }
        harness.orchestrator.stop(session.id)
        harness.orchestrator.awaitIdle(session.id)

        val tool = harness.store.getMessages(session.id).flatMap { it.parts }.singleTool()
        assertEquals(ToolStatus.ERROR, tool.status)
        assertEquals(AgentOrchestrator.INTERRUPTED_MESSAGE, tool.error)
        assertEquals(1, harness.provider.requests.size)
    }

    @Test
    fun `stop while awaiting permission clears prompts and interrupts the tool`() = runTest {
        val harness = Harness(
            responses = listOf(
                listOf(
                    LlmEvent.ToolCall("call-p", "fs_write", """{"path":"x.txt","content":"x"}"""),
                    LlmEvent.Done,
                ),
                listOf(LlmEvent.TextDelta("não deveria"), LlmEvent.Done),
            ),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "escreva"))
        harness.orchestrator.awaitPending(session.id)
        harness.orchestrator.stop(session.id)
        harness.orchestrator.awaitIdle(session.id)

        assertTrue(harness.orchestrator.pendingPermissions.value.isEmpty())
        assertFalse(File(harness.workspaceRoot, "x.txt").exists())
        val tool = harness.store.getMessages(session.id).flatMap { it.parts }.singleTool()
        assertEquals(ToolStatus.ERROR, tool.status)
        assertEquals(AgentOrchestrator.INTERRUPTED_MESSAGE, tool.error)
        assertFalse(harness.orchestrator.replyPermission("expirada", PermissionDecision.ONCE))
        assertEquals(1, harness.provider.requests.size)
    }

    @Test
    fun `provider error is stored on the assistant message and ends the run`() = runTest {
        val harness = Harness(
            responses = listOf(listOf(LlmEvent.Error("HTTP 401: chave inválida"), LlmEvent.Done)),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "oi"))
        harness.orchestrator.awaitIdle(session.id)

        val messages = harness.store.getMessages(session.id)
        assertEquals(2, messages.size)
        assertEquals(MessageRole.ASSISTANT, messages.last().role)
        assertEquals("HTTP 401: chave inválida", messages.last().error)
        assertTrue(messages.last().parts.isEmpty())
        assertTrue(harness.orchestrator.runs.value.isEmpty())
    }

    @Test
    fun `streaming batches part writes and persists the full text`() = runTest {
        val deltas = List(80) { LlmEvent.TextDelta("x") }
        val harness = Harness(
            responses = listOf(deltas + LlmEvent.Done),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "várias partes"))
        harness.orchestrator.awaitIdle(session.id)

        val messages = harness.store.getMessages(session.id)
        assertEquals("x".repeat(80), messages.last().plainText)
        assertTrue("partWrites=${harness.store.partWrites}", harness.store.partWrites in 1 until 80)
    }

    @Test
    fun `streamed text is flushed before a tool call part is stored`() = runTest {
        val harness = Harness(
            responses = listOf(
                listOf(
                    LlmEvent.TextDelta("Vou ler."),
                    LlmEvent.ToolCall("call-f", "fs_read", """{"path":"a.txt"}"""),
                    LlmEvent.Done,
                ),
                listOf(LlmEvent.TextDelta("Pronto."), LlmEvent.Done),
            ),
            scope = backgroundScope,
        )
        File(harness.workspaceRoot, "a.txt").writeText("conteúdo")
        val session = harness.store.createSession()

        assertNull(harness.orchestrator.send(session.id, "leia"))
        harness.orchestrator.awaitIdle(session.id)

        val assistant = harness.store.getMessages(session.id)[1]
        assertEquals("Vou ler.", assistant.plainText)
        assertEquals(ToolStatus.COMPLETED, assistant.parts.singleTool().status)
        assertEquals("Pronto.", harness.store.getMessages(session.id).last().plainText)
    }

    @Test
    fun `history replays tool calls with normalized JSON object arguments`() = runTest {
        val harness = Harness(
            responses = listOf(listOf(LlmEvent.TextDelta("ok"), LlmEvent.Done)),
            scope = backgroundScope,
        )
        val session = harness.store.createSession()
        val userId = harness.store.insertMessage(
            sessionId = session.id,
            role = MessageRole.USER,
            error = null,
            createdAt = 1,
        )
        harness.store.upsertPart(userId, MessagePart.Text("pergunta antiga", 0))
        val assistantId = harness.store.insertMessage(
            sessionId = session.id,
            role = MessageRole.ASSISTANT,
            error = null,
            createdAt = 2,
        )
        harness.store.upsertPart(assistantId, MessagePart.Text("vou ler", 0))
        harness.store.upsertPart(
            assistantId,
            MessagePart.Tool(
                id = "call-bad",
                name = "fs_read",
                status = ToolStatus.COMPLETED,
                input = "{isso não é json",
                output = "resultado",
            ),
        )

        assertNull(harness.orchestrator.send(session.id, "nova"))
        harness.orchestrator.awaitIdle(session.id)

        val request = harness.provider.requests.single()
        val assistant = request.messages.first { it.role == LlmRole.ASSISTANT }
        assertEquals("{}", assistant.toolCalls.single().arguments)
        val tool = request.messages.first { it.role == LlmRole.TOOL }
        assertEquals("call-bad", tool.toolCallId)
        assertEquals("resultado", tool.text)
        assertEquals("nova", request.messages.last().text)
    }

    @Test
    fun `context budget drops old turns and clamps the surviving turn`() = runTest {
        val budget = 600
        val harness = Harness(
            responses = listOf(
                listOf(
                    LlmEvent.ToolCall("call-big", "fs_read", """{"path":"grande.txt"}"""),
                    LlmEvent.Done,
                ),
                listOf(LlmEvent.TextDelta("li tudo"), LlmEvent.Done),
            ),
            scope = backgroundScope,
            maxContextChars = budget,
        )
        File(harness.workspaceRoot, "grande.txt").writeText("z".repeat(10_000))
        val session = harness.store.createSession()
        repeat(3) { index ->
            val user = harness.store.insertMessage(
                sessionId = session.id,
                role = MessageRole.USER,
                error = null,
                createdAt = index * 2L,
            )
            harness.store.upsertPart(user, MessagePart.Text("pergunta $index " + "a".repeat(900), 0))
            val assistant = harness.store.insertMessage(
                sessionId = session.id,
                role = MessageRole.ASSISTANT,
                error = null,
                createdAt = index * 2L + 1,
            )
            harness.store.upsertPart(assistant, MessagePart.Text("resposta $index " + "b".repeat(900), 0))
        }

        assertNull(harness.orchestrator.send(session.id, "leia grande.txt"))
        harness.orchestrator.awaitIdle(session.id)

        val requests = harness.provider.requests
        assertEquals(2, requests.size)
        val first = requests[0].messages
        assertEquals(1, first.size)
        assertEquals("leia grande.txt", first.single().text)

        val second = requests[1].messages
        val total = second.sumOf { message ->
            message.text.length + message.toolCalls.sumOf { it.id.length + it.name.length + it.arguments.length } +
                (message.toolName?.length ?: 0) + (message.toolCallId?.length ?: 0)
        }
        assertTrue("total=$total", total <= budget + 64)
        val toolMessage = second.last()
        assertEquals(LlmRole.TOOL, toolMessage.role)
        assertEquals(budget, toolMessage.text.length)
        val assistantCall = second.first { it.role == LlmRole.ASSISTANT }.toolCalls.single()
        assertEquals("{}", assistantCall.arguments)
    }
}
