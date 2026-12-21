package dev.pocketagent.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketagent.app.core.friendlyMessage
import dev.pocketagent.app.data.SettingsStore
import dev.pocketagent.app.data.api.ChatMessage
import dev.pocketagent.app.data.api.MessagePart
import dev.pocketagent.app.data.api.MessageRole
import dev.pocketagent.app.data.api.OpenCodeApi
import dev.pocketagent.app.data.api.PermissionPrompt
import dev.pocketagent.app.data.api.ServerConfig
import dev.pocketagent.app.data.api.ToolStatus
import dev.pocketagent.app.data.api.V2Event
import dev.pocketagent.app.data.api.contentToText
import dev.pocketagent.app.data.api.long
import dev.pocketagent.app.data.api.obj
import dev.pocketagent.app.data.api.parsePermission
import dev.pocketagent.app.data.api.str
import dev.pocketagent.app.data.api.stringify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ChatUiState(
    val loading: Boolean = true,
    val messages: List<ChatMessage> = emptyList(),
    val busy: Boolean = false,
    val sending: Boolean = false,
    val connected: Boolean = false,
    val permissions: List<PermissionPrompt> = emptyList(),
    val sessionTitle: String = "",
    val error: String? = null,
    val replyingPermissionId: String? = null,
)

class ChatViewModel(
    private val api: OpenCodeApi,
    private val settings: SettingsStore,
    private val sessionId: String,
) : ViewModel() {

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var config = ServerConfig()
    private var eventsJob: Job? = null
    private var reloadJob: Job? = null

    init {
        viewModelScope.launch {
            config = settings.current()
            if (!config.isConfigured) {
                _state.update { it.copy(loading = false, error = "Servidor não configurado.") }
                return@launch
            }
            refresh(showLoading = true)
            startEvents()
        }
    }

    fun retry() {
        viewModelScope.launch { refresh(showLoading = true) }
    }

    private suspend fun refresh(
        showLoading: Boolean,
        forceIdle: Boolean = false,
        clearError: Boolean = showLoading,
    ) {
        if (showLoading) {
            _state.update { it.copy(loading = true, error = null) }
        }
        try {
            val info = runCatching { api.getSession(config, sessionId) }.getOrNull()
            val messages = api.listMessages(config, sessionId)
            val permissions = runCatching { api.pendingPermissions(config) }
                .getOrDefault(emptyList())
                .filter { it.sessionID == sessionId }
            _state.update {
                it.copy(
                    loading = false,
                    messages = messages,
                    sessionTitle = info?.title?.takeIf(String::isNotBlank) ?: it.sessionTitle,
                    busy = if (forceIdle) false else info?.busy ?: it.busy,
                    permissions = permissions,
                    connected = true,
                    error = if (clearError) null else it.error,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            _state.update { it.copy(loading = false, connected = false, error = t.friendlyMessage()) }
        }
    }

    private fun scheduleReload() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch { refresh(showLoading = false, forceIdle = true) }
    }

    private fun startEvents() {
        if (eventsJob?.isActive == true) return
        eventsJob = viewModelScope.launch {
            var backoff = 1_000L
            var wasConnected = false
            while (isActive) {
                try {
                    api.events(config).collect { event ->
                        wasConnected = true
                        backoff = 1_000L
                        _state.update { it.copy(connected = true) }
                        handleEvent(event)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    _state.update { it.copy(connected = false) }
                }
                if (wasConnected) {
                    wasConnected = false
                    refresh(showLoading = false)
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(10_000L)
            }
        }
    }

    private fun handleEvent(event: V2Event) {
        val data = event.data
        val eventSession = data.str("sessionID")
        when (event.type) {
            "session.text.started" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val ordinal = data.long("ordinal")?.toInt() ?: 0
                ensureAssistant(messageID, event.created) { parts ->
                    if (parts.any { it is MessagePart.Text && it.ordinal == ordinal }) {
                        parts
                    } else {
                        parts + MessagePart.Text("", ordinal)
                    }
                }
            }

            "session.text.delta" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val ordinal = data.long("ordinal")?.toInt() ?: 0
                appendText(messageID, ordinal, data.str("delta").orEmpty(), event.created)
            }

            "session.text.ended" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val ordinal = data.long("ordinal")?.toInt() ?: 0
                setText(messageID, ordinal, data.str("text").orEmpty(), event.created)
            }

            "session.reasoning.started" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val ordinal = data.long("ordinal")?.toInt() ?: 0
                ensureAssistant(messageID, event.created) { parts ->
                    if (parts.any { it is MessagePart.Reasoning && it.ordinal == ordinal }) {
                        parts
                    } else {
                        parts + MessagePart.Reasoning("", ordinal)
                    }
                }
            }

            "session.reasoning.delta" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val ordinal = data.long("ordinal")?.toInt() ?: 0
                appendReasoning(messageID, ordinal, data.str("delta").orEmpty(), event.created)
            }

            "session.reasoning.ended" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val ordinal = data.long("ordinal")?.toInt() ?: 0
                setReasoning(messageID, ordinal, data.str("text").orEmpty(), event.created)
            }

            "session.tool.input.started" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val toolID = data.str("id") ?: return
                val name = data.str("name").orEmpty()
                upsertTool(messageID, toolID, event.created) { existing ->
                    if (existing == null) {
                        MessagePart.Tool(toolID, name, ToolStatus.STREAMING)
                    } else {
                        existing.copy(name = name.ifBlank { existing.name })
                    }
                }
            }

            "session.tool.input.delta" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val toolID = data.str("id") ?: return
                val delta = data.str("delta").orEmpty()
                upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.STREAMING)
                    tool.copy(input = tool.input + delta)
                }
            }

            "session.tool.input.ended" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val toolID = data.str("id") ?: return
                val text = data.str("text").orEmpty()
                upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.STREAMING)
                    tool.copy(input = text)
                }
            }

            "session.tool.called" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val toolID = data.str("id") ?: return
                val input = stringify(data["input"])
                upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.RUNNING)
                    tool.copy(
                        status = ToolStatus.RUNNING,
                        input = input.ifBlank { tool.input },
                    )
                }
            }

            "session.tool.success" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val toolID = data.str("id") ?: return
                val output = contentToText(data["content"])
                upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.COMPLETED)
                    tool.copy(
                        status = ToolStatus.COMPLETED,
                        output = output ?: tool.output,
                        error = null,
                    )
                }
            }

            "session.tool.failed" -> {
                if (eventSession != sessionId) return
                val messageID = data.str("assistantMessageID") ?: return
                val toolID = data.str("id") ?: return
                val error = data.obj("error")?.str("message") ?: "Falha na ferramenta"
                upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.ERROR)
                    tool.copy(status = ToolStatus.ERROR, error = error)
                }
            }

            "session.execution.started" -> {
                if (eventSession != sessionId) return
                _state.update { it.copy(busy = true) }
            }

            "session.execution.succeeded", "session.execution.interrupted" -> {
                if (eventSession != sessionId) return
                _state.update { it.copy(busy = false) }
                scheduleReload()
            }

            "session.execution.failed" -> {
                if (eventSession != sessionId) return
                val message = data.obj("error")?.str("message") ?: "A execução falhou."
                _state.update { it.copy(busy = false, error = message) }
                scheduleReload()
            }

            "session.step.failed" -> {
                if (eventSession != sessionId) return
                val message = data.obj("error")?.str("message") ?: "Um passo da execução falhou."
                _state.update { it.copy(error = message) }
            }

            "session.idle" -> {
                if (eventSession != sessionId) return
                _state.update { it.copy(busy = false) }
                scheduleReload()
            }

            "session.status" -> {
                if (eventSession != sessionId) return
                when (data.obj("status")?.str("type")) {
                    "busy", "retry" -> _state.update { it.copy(busy = true) }
                    "idle" -> _state.update { it.copy(busy = false) }
                }
            }

            "session.renamed" -> {
                if (eventSession != sessionId) return
                val title = data.str("title").orEmpty()
                if (title.isNotBlank()) _state.update { it.copy(sessionTitle = title) }
            }

            "session.deleted" -> {
                if (eventSession != sessionId) return
                _state.update { it.copy(busy = false, error = "Esta sessão foi excluída no servidor.") }
            }

            "permission.asked" -> {
                if (eventSession != sessionId) return
                val prompt = parsePermission(data) ?: return
                _state.update { current ->
                    if (current.permissions.any { it.id == prompt.id }) current
                    else current.copy(permissions = current.permissions + prompt)
                }
            }

            "permission.replied" -> {
                if (eventSession != sessionId) return
                val requestID = data.str("requestID") ?: return
                _state.update { current ->
                    current.copy(permissions = current.permissions.filterNot { it.id == requestID })
                }
            }
        }
    }

    // --- message mutations --------------------------------------------------

    private fun ensureAssistant(
        messageID: String,
        created: Long,
        transform: (List<MessagePart>) -> List<MessagePart>,
    ) {
        _state.update { current ->
            val messages = current.messages.toMutableList()
            val index = messages.indexOfFirst { it.id == messageID }
            if (index >= 0) {
                val message = messages[index]
                messages[index] = message.copy(parts = transform(message.parts))
            } else {
                messages += ChatMessage(
                    id = messageID,
                    role = MessageRole.ASSISTANT,
                    created = created,
                    parts = transform(emptyList()),
                )
            }
            current.copy(messages = messages)
        }
    }

    private fun upsertTool(
        messageID: String,
        toolID: String,
        created: Long,
        transform: (MessagePart.Tool?) -> MessagePart.Tool,
    ) {
        ensureAssistant(messageID, created) { parts ->
            val index = parts.indexOfLast { it is MessagePart.Tool && it.id == toolID }
            if (index >= 0) {
                parts.toMutableList().also { it[index] = transform(it[index] as MessagePart.Tool) }
            } else {
                parts + transform(null)
            }
        }
    }

    private fun appendText(messageID: String, ordinal: Int, delta: String, created: Long) {
        if (delta.isEmpty()) return
        ensureAssistant(messageID, created) { parts ->
            val index = parts.indexOfLast { it is MessagePart.Text && it.ordinal == ordinal }
            if (index >= 0) {
                val part = parts[index] as MessagePart.Text
                parts.toMutableList().also { it[index] = part.copy(text = part.text + delta) }
            } else {
                parts + MessagePart.Text(delta, ordinal)
            }
        }
    }

    private fun setText(messageID: String, ordinal: Int, text: String, created: Long) {
        ensureAssistant(messageID, created) { parts ->
            val index = parts.indexOfLast { it is MessagePart.Text && it.ordinal == ordinal }
            if (index >= 0) {
                parts.toMutableList().also { it[index] = MessagePart.Text(text, ordinal) }
            } else {
                parts + MessagePart.Text(text, ordinal)
            }
        }
    }

    private fun appendReasoning(messageID: String, ordinal: Int, delta: String, created: Long) {
        if (delta.isEmpty()) return
        ensureAssistant(messageID, created) { parts ->
            val index = parts.indexOfLast { it is MessagePart.Reasoning && it.ordinal == ordinal }
            if (index >= 0) {
                val part = parts[index] as MessagePart.Reasoning
                parts.toMutableList().also { it[index] = part.copy(text = part.text + delta) }
            } else {
                parts + MessagePart.Reasoning(delta, ordinal)
            }
        }
    }

    private fun setReasoning(messageID: String, ordinal: Int, text: String, created: Long) {
        ensureAssistant(messageID, created) { parts ->
            val index = parts.indexOfLast { it is MessagePart.Reasoning && it.ordinal == ordinal }
            if (index >= 0) {
                parts.toMutableList().also { it[index] = MessagePart.Reasoning(text, ordinal) }
            } else {
                parts + MessagePart.Reasoning(text, ordinal)
            }
        }
    }

    // --- actions ------------------------------------------------------------

    fun send(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || _state.value.sending) return
        val localID = "local-${System.currentTimeMillis()}"
        val optimistic = ChatMessage(
            id = localID,
            role = MessageRole.USER,
            created = System.currentTimeMillis(),
            parts = listOf(MessagePart.Text(trimmed)),
        )
        _state.update {
            it.copy(
                messages = it.messages + optimistic,
                sending = true,
                busy = true,
                error = null,
            )
        }
        viewModelScope.launch {
            try {
                api.prompt(config, sessionId, trimmed)
                _state.update { it.copy(sending = false) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { current ->
                    current.copy(
                        sending = false,
                        busy = false,
                        error = t.friendlyMessage(),
                        messages = current.messages.filterNot { it.id == localID },
                    )
                }
            }
        }
    }

    fun stop() {
        viewModelScope.launch {
            try {
                api.interrupt(config, sessionId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { it.copy(error = t.friendlyMessage()) }
            }
        }
    }

    fun replyPermission(prompt: PermissionPrompt, decision: String) {
        if (_state.value.replyingPermissionId != null) return
        _state.update { it.copy(replyingPermissionId = prompt.id, error = null) }
        viewModelScope.launch {
            try {
                api.replyPermission(config, prompt.sessionID, prompt.id, decision)
                _state.update { current ->
                    current.copy(
                        replyingPermissionId = null,
                        permissions = current.permissions.filterNot { it.id == prompt.id },
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(replyingPermissionId = null, error = t.friendlyMessage())
                }
            }
        }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }
}
