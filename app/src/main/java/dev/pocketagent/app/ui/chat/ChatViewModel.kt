package dev.pocketagent.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketagent.app.core.friendlyMessage
import dev.pocketagent.app.data.SettingsStore
import dev.pocketagent.app.data.api.ApiException
import dev.pocketagent.app.data.api.ChatMessage
import dev.pocketagent.app.data.api.MessagePart
import dev.pocketagent.app.data.api.MessageRole
import dev.pocketagent.app.data.api.OpenCodeApi
import dev.pocketagent.app.data.api.PermissionPrompt
import dev.pocketagent.app.data.api.ServerConfig
import dev.pocketagent.app.data.api.SessionSummary
import dev.pocketagent.app.data.api.V2Event
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val LOCAL_MESSAGE_PREFIX = "local-"

data class ChatUiState(
    val loading: Boolean = true,
    val messages: List<ChatMessage> = emptyList(),
    val busy: Boolean = false,
    val sending: Boolean = false,
    val connected: Boolean = false,
    val permissions: List<PermissionPrompt> = emptyList(),
    val sessionTitle: String = "",
    val draft: String = "",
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
    private var lastEventId: String? = null
    private val refreshMutex = Mutex()

    init {
        viewModelScope.launch {
            config = settings.current()
            if (!config.isConfigured) {
                _state.update { it.copy(loading = false, error = "Servidor não configurado.") }
                return@launch
            }
            refresh(showLoading = true)
        }
    }

    fun retry() {
        viewModelScope.launch {
            val fresh = settings.current()
            val configChanged = fresh != config
            config = fresh
            if (!config.isConfigured) {
                stopEvents()
                _state.update {
                    it.copy(loading = false, connected = false, error = "Servidor não configurado.")
                }
                return@launch
            }
            if (configChanged) lastEventId = null
            refresh(showLoading = true)
            if (eventsJob?.isActive != true || configChanged) restartEvents()
        }
    }

    private suspend fun refresh(
        showLoading: Boolean,
        forceIdle: Boolean = false,
        clearError: Boolean = showLoading,
    ) = refreshMutex.withLock {
        if (showLoading) {
            _state.update { it.copy(loading = true, error = null) }
        }
        try {
            val info = ignoreFailure<SessionSummary?>({ api.getSession(config, sessionId) }, null)
            val messages = api.listMessages(config, sessionId)
            val permissions = ignoreFailure({ api.pendingPermissions(config) }, emptyList())
                .filter { it.sessionID == sessionId }
            _state.update { current ->
                current.copy(
                    loading = false,
                    messages = mergeLocalMessages(messages, current.messages),
                    sessionTitle = info?.title?.takeIf(String::isNotBlank) ?: current.sessionTitle,
                    busy = when {
                        // A prompt of our own is still in flight; an idle event from
                        // the previous execution must not flip this back.
                        current.sending -> true
                        forceIdle -> false
                        else -> info?.busy ?: current.busy
                    },
                    permissions = permissions,
                    connected = true,
                    error = if (clearError) null else current.error,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            _state.update { it.copy(loading = false, connected = false, error = t.friendlyMessage()) }
        }
    }

    /** Keeps optimistic user messages until the server lists them. */
    private fun mergeLocalMessages(
        server: List<ChatMessage>,
        current: List<ChatMessage>,
    ): List<ChatMessage> {
        val pending = current.filter { it.id.startsWith(LOCAL_MESSAGE_PREFIX) }
        if (pending.isEmpty()) return server
        val serverTexts = server.asSequence()
            .filter { it.role == MessageRole.USER }
            .map { it.plainText.trim() }
            .toSet()
        val stillPending = pending.filter { it.plainText.trim() !in serverTexts }
        return if (stillPending.isEmpty()) server else server + stillPending
    }

    private fun scheduleReload() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch { refresh(showLoading = false, forceIdle = true) }
    }

    // --- SSE ----------------------------------------------------------------

    fun startEvents() {
        if (eventsJob?.isActive == true) return
        eventsJob = viewModelScope.launch {
            if (!config.isConfigured) config = settings.current()
            if (!config.isConfigured) {
                _state.update { it.copy(connected = false, error = "Servidor não configurado.") }
                return@launch
            }
            var backoff = 1_000L
            var wasConnected = false
            while (isActive) {
                try {
                    api.events(config, lastEventId).collect { event ->
                        wasConnected = true
                        backoff = 1_000L
                        if (event.id.isNotBlank()) lastEventId = event.id
                        _state.update { it.copy(connected = true) }
                        applyEvent(event)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    _state.update { it.copy(connected = false) }
                    val fatal = sseFailureMessage(t)
                    if (fatal != null) {
                        // 401/403/404 will not fix themselves; surface it and wait
                        // for an explicit retry instead of looping forever.
                        _state.update { it.copy(error = fatal) }
                        return@launch
                    }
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

    fun stopEvents() {
        eventsJob?.cancel()
        eventsJob = null
    }

    private fun restartEvents() {
        stopEvents()
        startEvents()
    }

    private fun sseFailureMessage(t: Throwable): String? {
        val status = (t as? ApiException)?.status ?: return null
        return when (status) {
            401, 403 -> "O servidor recusou os eventos (HTTP $status). Verifique a senha em Configurações."
            404 -> "O servidor não expõe /api/event (HTTP 404). Verifique a versão do opencode."
            else -> null
        }
    }

    private fun applyEvent(event: V2Event) {
        val current = _state.value
        val reduction = reduceChatEvent(
            ChatContent(
                messages = current.messages,
                busy = current.busy,
                permissions = current.permissions,
                sessionTitle = current.sessionTitle,
                error = current.error,
            ),
            event,
            sessionId,
        ) ?: return
        val content = reduction.content
        _state.update {
            it.copy(
                messages = content.messages,
                busy = if (it.sending) true else content.busy,
                permissions = content.permissions,
                sessionTitle = content.sessionTitle,
                error = content.error,
            )
        }
        if (reduction.reload) scheduleReload()
    }

    // --- actions ------------------------------------------------------------

    fun updateDraft(value: String) {
        _state.update { it.copy(draft = value) }
    }

    fun send() {
        val text = _state.value.draft.trim()
        if (text.isEmpty() || _state.value.sending) return
        val localID = LOCAL_MESSAGE_PREFIX + System.currentTimeMillis()
        val optimistic = ChatMessage(
            id = localID,
            role = MessageRole.USER,
            created = System.currentTimeMillis(),
            parts = listOf(MessagePart.Text(text)),
        )
        val wasBusy = _state.value.busy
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
                api.prompt(config, sessionId, text)
                _state.update { current ->
                    current.copy(
                        sending = false,
                        // Clear only if the field still holds what was sent.
                        draft = if (current.draft.trim() == text) "" else current.draft,
                    )
                }
                // Canonicalise the optimistic message once the server lists it.
                refresh(showLoading = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { current ->
                    current.copy(
                        sending = false,
                        busy = wasBusy,
                        error = t.friendlyMessage(),
                        messages = current.messages.filterNot { it.id == localID },
                        // Draft is untouched, so the user can retry.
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

    private suspend fun <T> ignoreFailure(block: suspend () -> T, fallback: T): T =
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            fallback
        }
}
