package dev.pocketagent.app.ui.chat

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketagent.app.core.agent.AgentForegroundService
import dev.pocketagent.app.core.agent.AgentOrchestrator
import dev.pocketagent.app.core.agent.PendingPermission
import dev.pocketagent.app.core.agent.PermissionDecision
import dev.pocketagent.app.core.agent.RunPhase
import dev.pocketagent.app.data.model.ChatMessage
import dev.pocketagent.app.data.store.AgentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class ChatUiState(
    val loading: Boolean = true,
    val messages: List<ChatMessage> = emptyList(),
    val sessionTitle: String = "",
    val draft: String = "",
    val sending: Boolean = false,
    val busy: Boolean = false,
    val phase: RunPhase? = null,
    val awaitingPermission: Boolean = false,
    val permissions: List<PendingPermission> = emptyList(),
    val error: String? = null,
    val replyingPermissionId: String? = null,
) {
    val inputEnabled: Boolean get() = !sending && !busy
}

class ChatViewModel(
    private val orchestrator: AgentOrchestrator,
    store: AgentStore,
    private val sessionId: String,
    private val appContext: Context,
) : ViewModel() {

    private data class LocalState(
        val draft: String = "",
        val sending: Boolean = false,
        val error: String? = null,
        val replyingPermissionId: String? = null,
    )

    private val local = MutableStateFlow(LocalState())

    val state: StateFlow<ChatUiState> = combine(
        store.observeSession(sessionId),
        store.observeMessages(sessionId),
        orchestrator.runs,
        orchestrator.pendingPermissions,
        local,
    ) { session, messages, runs, pending, localState ->
        val run = runs[sessionId]
        ChatUiState(
            loading = false,
            messages = messages,
            sessionTitle = session?.title.orEmpty(),
            draft = localState.draft,
            sending = localState.sending,
            busy = run != null,
            phase = run?.phase,
            awaitingPermission = run?.awaitingPermission == true,
            permissions = pending.filter { it.sessionId == sessionId },
            error = localState.error,
            replyingPermissionId = localState.replyingPermissionId,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatUiState())

    fun updateDraft(value: String) = local.update { it.copy(draft = value) }

    fun clearError() = local.update { it.copy(error = null) }

    fun send() {
        val current = local.value
        if (current.sending) return
        val text = current.draft.trim()
        if (text.isEmpty()) return
        val originalDraft = current.draft
        local.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            val result = try {
                orchestrator.send(sessionId, text)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                t.message?.takeIf { it.isNotBlank() } ?: "Não foi possível enviar a mensagem."
            }
            if (result == null) {
                // Only clear the draft if the user hasn't typed something new meanwhile.
                local.update { state ->
                    val nextDraft = if (state.draft == originalDraft) "" else state.draft
                    state.copy(sending = false, draft = nextDraft)
                }
                runCatching { AgentForegroundService.start(appContext) }
            } else {
                local.update { it.copy(sending = false, error = result) }
            }
        }
    }

    fun stop() = orchestrator.stop(sessionId)

    fun replyPermission(permission: PendingPermission, decision: PermissionDecision) {
        if (local.value.replyingPermissionId != null) return
        local.update { it.copy(replyingPermissionId = permission.id, error = null) }
        viewModelScope.launch {
            val resolved = withTimeoutOrNull(3_000L) {
                val queued = orchestrator.replyPermission(permission.id, decision)
                if (!queued) return@withTimeoutOrNull true
                // Wait until the orchestrator's requestPermission finally block drops
                // the prompt, so the spinner clears when the decision actually landed.
                orchestrator.pendingPermissions.first { list -> list.none { it.id == permission.id } }
                true
            } != null
            local.update {
                it.copy(
                    replyingPermissionId = null,
                    error = if (resolved) it.error else "Esta solicitação de permissão expirou.",
                )
            }
        }
    }
}
