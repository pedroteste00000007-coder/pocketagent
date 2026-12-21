package dev.pocketagent.app.core.agent

import dev.pocketagent.app.core.tools.RiskLevel
import dev.pocketagent.app.core.tools.ToolContextFactory
import dev.pocketagent.app.core.tools.ToolRegistry
import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.llm.LlmEvent
import dev.pocketagent.app.data.llm.LlmMessage
import dev.pocketagent.app.data.llm.LlmProviderFactory
import dev.pocketagent.app.data.llm.LlmRequest
import dev.pocketagent.app.data.llm.LlmRole
import dev.pocketagent.app.data.llm.LlmToolCall
import dev.pocketagent.app.data.model.ChatMessage
import dev.pocketagent.app.data.model.DEFAULT_SESSION_TITLE
import dev.pocketagent.app.data.model.MessagePart
import dev.pocketagent.app.data.model.MessageRole
import dev.pocketagent.app.data.model.ToolStatus
import dev.pocketagent.app.data.store.AgentStore
import dev.pocketagent.app.data.store.PermissionStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

enum class RunPhase { THINKING, TOOL }

data class SessionRun(
    val phase: RunPhase = RunPhase.THINKING,
    val awaitingPermission: Boolean = false,
)

data class PendingPermission(
    val id: String,
    val sessionId: String,
    val toolName: String,
    val riskLevel: RiskLevel,
    val input: String,
    val callId: String,
)

enum class PermissionDecision { ONCE, ALWAYS, REJECT }

/**
 * Runs the agent loop for each session:
 * history + system prompt + tool schemas -> provider stream -> persist parts live
 * -> resolve permissions for risky tools -> execute tools -> feed results back
 * -> repeat until a text-only answer, an error, a stop or [maxRounds].
 */
class AgentOrchestrator(
    private val store: AgentStore,
    private val configProvider: suspend () -> AgentConfig,
    private val providerFactory: LlmProviderFactory,
    private val tools: ToolRegistry,
    private val contextFactory: ToolContextFactory,
    private val permissions: PermissionStore,
    private val scope: CoroutineScope,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val maxRounds: Int = DEFAULT_MAX_ROUNDS,
) {

    private val _runs = MutableStateFlow<Map<String, SessionRun>>(emptyMap())
    val runs: StateFlow<Map<String, SessionRun>> = _runs.asStateFlow()

    private val _pendingPermissions = MutableStateFlow<List<PendingPermission>>(emptyList())
    val pendingPermissions: StateFlow<List<PendingPermission>> = _pendingPermissions.asStateFlow()

    private val prettyJson = Json { prettyPrint = true }
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val waiters = ConcurrentHashMap<String, PermissionWaiter>()
    private val sendLock = Mutex()

    private data class PermissionWaiter(
        val sessionId: String,
        val permissionId: String,
        val deferred: CompletableDeferred<PermissionDecision>,
    )

    private data class ParsedArgs(
        val args: JsonObject = JsonObject(emptyMap()),
        val error: String? = null,
    )

    /**
     * Persists the user message and starts a run. Returns null when accepted, or
     * a user-facing error message when rejected (busy, not configured, ...).
     */
    suspend fun send(sessionId: String, text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return "Mensagem vazia."
        val config = configProvider()
        if (!config.isConfigured) return "Provedor não configurado. Abra as configurações."

        return sendLock.withLock {
            if (_runs.value.containsKey(sessionId) || activeJobs.containsKey(sessionId)) {
                return@withLock "O agente ainda está trabalhando nesta sessão."
            }
            val session = store.getSession(sessionId) ?: return@withLock "Sessão não encontrada."
            _runs.update { it + (sessionId to SessionRun(RunPhase.THINKING, false)) }
            try {
                val messageId = store.insertMessage(
                    sessionId = sessionId,
                    role = MessageRole.USER,
                    createdAt = clock(),
                )
                store.upsertPart(messageId, MessagePart.Text(trimmed, 0))
                if (session.title.isBlank() || session.title == DEFAULT_SESSION_TITLE) {
                    store.renameSession(sessionId, deriveTitle(trimmed))
                } else {
                    store.touchSession(sessionId)
                }
            } catch (ce: CancellationException) {
                _runs.update { it - sessionId }
                throw ce
            } catch (t: Throwable) {
                _runs.update { it - sessionId }
                return@withLock "Não foi possível salvar a mensagem: ${t.message ?: t::class.java.simpleName}"
            }

            val job = scope.launch(start = CoroutineStart.LAZY) { runLoop(sessionId, config) }
            activeJobs[sessionId] = job
            job.invokeOnCompletion {
                // If the job never entered runLoop (scope already cancelled),
                // runLoop's finally did not run; clean up here. Otherwise the
                // finally already removed activeJobs and `_runs`, and a new run
                // may even have started, so this must not touch `_runs`.
                if (activeJobs.remove(sessionId, job)) {
                    _runs.update { it - sessionId }
                }
            }
            job.start()
            null
        }
    }

    fun stop(sessionId: String) {
        activeJobs[sessionId]?.cancel()
    }

    fun stopAll() {
        activeJobs.values.toList().forEach { it.cancel() }
    }

    fun replyPermission(permissionId: String, decision: PermissionDecision): Boolean {
        val waiter = waiters.remove(permissionId) ?: return false
        _pendingPermissions.update { list -> list.filterNot { it.id == permissionId } }
        return waiter.deferred.complete(decision)
    }

    // --- loop ----------------------------------------------------------------

    private suspend fun runLoop(sessionId: String, config: AgentConfig) {
        // callId -> (assistantMessageId, current tool part) for tools still in flight.
        val activeTools = LinkedHashMap<String, Pair<String, MessagePart.Tool>>()
        val waitingIds = mutableListOf<String>()
        try {
            runLoopInner(sessionId, config, activeTools, waitingIds)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                activeTools.values.forEach { (messageId, tool) ->
                    runCatching {
                        store.upsertPart(
                            messageId,
                            tool.copy(status = ToolStatus.ERROR, error = INTERRUPTED_MESSAGE, output = null),
                        )
                    }
                }
                waitingIds.forEach { id ->
                    _pendingPermissions.update { list -> list.filterNot { it.id == id } }
                }
            }
            throw ce
        } catch (t: Throwable) {
            runCatching {
                store.insertMessage(
                    sessionId = sessionId,
                    role = MessageRole.ASSISTANT,
                    error = "Erro inesperado no agente: ${t.message ?: t::class.java.simpleName}",
                    createdAt = clock(),
                )
            }
        } finally {
            activeTools.clear()
            activeJobs.remove(sessionId)
            _pendingPermissions.update { list -> list.filterNot { it.sessionId == sessionId } }
            _runs.update { it - sessionId }
        }
    }

    private suspend fun runLoopInner(
        sessionId: String,
        config: AgentConfig,
        activeTools: MutableMap<String, Pair<String, MessagePart.Tool>>,
        waitingIds: MutableList<String>,
    ) {
        val provider = providerFactory.create(config)
        var rounds = 0

        while (true) {
            if (rounds >= maxRounds) {
                store.insertMessage(
                    sessionId = sessionId,
                    role = MessageRole.ASSISTANT,
                    error = "Limite de $maxRounds rodadas atingido.",
                    createdAt = clock(),
                )
                return
            }
            rounds++
            setRun(sessionId, RunPhase.THINKING, awaitingPermission = false)

            val request = LlmRequest(
                systemPrompt = SYSTEM_PROMPT,
                messages = toLlmHistory(store.getMessages(sessionId)),
                tools = tools.specs(),
            )
            val assistantId = store.insertMessage(
                sessionId = sessionId,
                role = MessageRole.ASSISTANT,
                createdAt = clock(),
            )

            val textBuffer = StringBuilder()
            val reasoningBuffer = StringBuilder()
            val toolCalls = mutableListOf<LlmToolCall>()
            val toolParts = LinkedHashMap<String, MessagePart.Tool>()
            var streamError: String? = null

            try {
                provider.stream(config, request).collect { event ->
                    when (event) {
                        is LlmEvent.TextDelta -> {
                            if (event.text.isEmpty()) return@collect
                            textBuffer.append(event.text)
                            store.upsertPart(assistantId, MessagePart.Text(textBuffer.toString(), 0))
                        }

                        is LlmEvent.ReasoningDelta -> {
                            if (event.text.isEmpty()) return@collect
                            reasoningBuffer.append(event.text)
                            store.upsertPart(assistantId, MessagePart.Reasoning(reasoningBuffer.toString(), 0))
                        }

                        is LlmEvent.ToolCall -> {
                            val call = LlmToolCall(
                                id = event.id.ifBlank { "call_${newId()}" },
                                name = event.name,
                                arguments = event.arguments.ifBlank { "{}" },
                            )
                            toolCalls += call
                            val part = MessagePart.Tool(
                                id = call.id,
                                name = call.name,
                                status = ToolStatus.STREAMING,
                                input = prettyArguments(call.arguments),
                            )
                            toolParts[call.id] = part
                            store.upsertPart(assistantId, part)
                        }

                        is LlmEvent.Error -> {
                            streamError = event.message
                            store.updateMessageError(assistantId, event.message)
                        }

                        LlmEvent.Done -> Unit
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                streamError = t.message?.takeIf { it.isNotBlank() }
                    ?: t::class.java.simpleName
                    ?: "Erro no provedor"
                store.updateMessageError(assistantId, streamError)
            }

            if (streamError != null) return
            if (toolCalls.isEmpty()) return

            // Execute tool calls sequentially; each result is persisted on the tool
            // part and replayed to the model as a TOOL message on the next round.
            for (call in toolCalls) {
                var part = toolParts.getValue(call.id)
                val tool = tools.get(call.name)
                if (tool == null) {
                    part = part.copy(status = ToolStatus.ERROR, error = "Ferramenta desconhecida: ${call.name}")
                    toolParts[call.id] = part
                    store.upsertPart(assistantId, part)
                    continue
                }

                part = part.copy(status = ToolStatus.RUNNING)
                toolParts[call.id] = part
                activeTools[call.id] = assistantId to part
                store.upsertPart(assistantId, part)

                val decision = requestPermission(sessionId, call, tool.name, tool.riskLevel, part.input, waitingIds)
                if (decision == PermissionDecision.REJECT) {
                    part = part.copy(status = ToolStatus.ERROR, error = "Permissão negada pelo usuário")
                    toolParts[call.id] = part
                    store.upsertPart(assistantId, part)
                    activeTools.remove(call.id)
                    continue
                }
                if (decision == PermissionDecision.ALWAYS) {
                    permissions.grant(tool.name)
                }

                val parsed = parseArguments(call.arguments)
                if (parsed.error != null) {
                    part = part.copy(status = ToolStatus.ERROR, error = parsed.error, output = null)
                    toolParts[call.id] = part
                    store.upsertPart(assistantId, part)
                    activeTools.remove(call.id)
                    continue
                }

                setRun(sessionId, RunPhase.TOOL, awaitingPermission = false)
                try {
                    val toolContext = contextFactory.create(sessionId, call.id, config)
                    val output = truncateToolOutput(tool.execute(parsed.args, toolContext))
                    part = part.copy(status = ToolStatus.COMPLETED, output = output, error = null)
                    toolParts[call.id] = part
                    store.upsertPart(assistantId, part)
                    activeTools.remove(call.id)
                } catch (ce: CancellationException) {
                    // Keep the entry in activeTools so runLoop marks it as interrupted.
                    throw ce
                } catch (t: Throwable) {
                    val message = t.message?.takeIf { it.isNotBlank() }
                        ?: t::class.java.simpleName
                        ?: "falha na ferramenta"
                    part = part.copy(status = ToolStatus.ERROR, error = message, output = null)
                    toolParts[call.id] = part
                    store.upsertPart(assistantId, part)
                    activeTools.remove(call.id)
                }
            }
            setRun(sessionId, RunPhase.THINKING, awaitingPermission = false)
        }
    }

    private suspend fun requestPermission(
        sessionId: String,
        call: LlmToolCall,
        toolName: String,
        riskLevel: RiskLevel,
        input: String,
        waitingIds: MutableList<String>,
    ): PermissionDecision {
        if (riskLevel == RiskLevel.LOW) return PermissionDecision.ONCE
        if (permissions.alwaysGranted().contains(toolName)) return PermissionDecision.ONCE

        val permissionId = newId()
        val deferred = CompletableDeferred<PermissionDecision>()
        waiters[permissionId] = PermissionWaiter(sessionId, permissionId, deferred)
        waitingIds += permissionId
        _pendingPermissions.update { current ->
            current + PendingPermission(
                id = permissionId,
                sessionId = sessionId,
                toolName = toolName,
                riskLevel = riskLevel,
                input = input,
                callId = call.id,
            )
        }
        setRun(sessionId, RunPhase.TOOL, awaitingPermission = true)
        return try {
            deferred.await()
        } finally {
            waiters.remove(permissionId)
            waitingIds.remove(permissionId)
            _pendingPermissions.update { list -> list.filterNot { it.id == permissionId } }
            setRun(sessionId, RunPhase.TOOL, awaitingPermission = false)
        }
    }

    private fun setRun(sessionId: String, phase: RunPhase, awaitingPermission: Boolean) {
        _runs.update { current ->
            if (!current.containsKey(sessionId)) {
                current
            } else {
                current + (sessionId to SessionRun(phase, awaitingPermission))
            }
        }
    }

    // --- history / args ------------------------------------------------------

    private fun toLlmHistory(messages: List<ChatMessage>): List<LlmMessage> {
        val history = mutableListOf<LlmMessage>()
        messages.forEach { message ->
            when (message.role) {
                MessageRole.USER, MessageRole.SYSTEM -> {
                    val text = message.parts.filterIsInstance<MessagePart.Text>()
                        .joinToString("\n") { it.text }
                        .takeIf { it.isNotBlank() } ?: message.plainText
                    if (text.isNotBlank()) history += LlmMessage(LlmRole.USER, text)
                }

                MessageRole.ASSISTANT -> {
                    val text = message.parts.filterIsInstance<MessagePart.Text>()
                        .joinToString("\n") { it.text }
                        .trim()
                    val toolParts = message.parts.filterIsInstance<MessagePart.Tool>()
                    if (text.isEmpty() && toolParts.isEmpty()) return@forEach
                    history += LlmMessage(
                        role = LlmRole.ASSISTANT,
                        text = text,
                        toolCalls = toolParts.map {
                            LlmToolCall(id = it.id, name = it.name, arguments = it.input.ifBlank { "{}" })
                        },
                    )
                    toolParts.forEach { tool ->
                        val content = when (tool.status) {
                            ToolStatus.COMPLETED -> tool.output.orEmpty().ifEmpty { "(sem saída)" }
                            ToolStatus.ERROR -> "Error: ${tool.error ?: "falha na ferramenta"}"
                            else -> "Error: ferramenta não concluída (${tool.status.name.lowercase()})"
                        }
                        history += LlmMessage(
                            role = LlmRole.TOOL,
                            text = content,
                            toolCallId = tool.id,
                            toolName = tool.name,
                        )
                    }
                }
            }
        }
        // Some providers reject a history that starts with an assistant turn.
        while (history.isNotEmpty() && history.first().role != LlmRole.USER) {
            history.removeAt(0)
        }
        return history
    }

    private fun parseArguments(raw: String): ParsedArgs {
        if (raw.isBlank()) return ParsedArgs(JsonObject(emptyMap()))
        return try {
            when (val element = json.parseToJsonElement(raw)) {
                is JsonObject -> ParsedArgs(args = element)
                else -> ParsedArgs(error = "Argumentos da ferramenta devem ser um objeto JSON.")
            }
        } catch (t: Throwable) {
            ParsedArgs(error = "Argumentos JSON inválidos: ${t.message ?: "erro de sintaxe"}")
        }
    }

    private fun prettyArguments(raw: String): String {
        val element = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return raw
        return runCatching { prettyJson.encodeToString(JsonElement.serializer(), element) }.getOrDefault(raw)
    }

    private fun truncateToolOutput(output: String): String =
        if (output.length > MAX_TOOL_OUTPUT_CHARS) {
            output.take(MAX_TOOL_OUTPUT_CHARS) + "\n… [saída truncada]"
        } else {
            output
        }

    private fun deriveTitle(text: String): String {
        val oneLine = text.replace(Regex("\\s+"), " ").trim()
        if (oneLine.isEmpty()) return DEFAULT_SESSION_TITLE
        return if (oneLine.length <= TITLE_MAX_CHARS) {
            oneLine
        } else {
            oneLine.take(TITLE_MAX_CHARS - 1).trimEnd() + "…"
        }
    }

    companion object {
        const val DEFAULT_MAX_ROUNDS = 16
        const val MAX_TOOL_OUTPUT_CHARS = 20_000
        const val INTERRUPTED_MESSAGE = "Interrompido pelo usuário"
        private const val TITLE_MAX_CHARS = 60

        private val SYSTEM_PROMPT = """
You are PocketAgent, an autonomous AI agent running natively on the user's Android device.

You work inside a configured workspace folder using the provided tools. Rules:
- Answer in the user's language (usually Brazilian Portuguese).
- Use tools whenever you need to inspect or change the workspace, fetch web pages, make HTTP requests, or persist memories. Never invent file contents or tool results.
- Paths are relative to the workspace root. Never assume access outside it.
- Some tools require user approval; if a tool is rejected, adapt and continue with what you can do.
- Prefer small, targeted edits. After changing files, verify the result with fs_read or fs_search when useful.
- Keep final answers concise and report what you actually did, including tool errors that matter.
- Use memory_save for durable facts or preferences the user asks you to remember.
""".trimIndent()
    }
}
