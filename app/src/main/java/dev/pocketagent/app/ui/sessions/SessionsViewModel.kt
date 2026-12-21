package dev.pocketagent.app.ui.sessions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketagent.app.core.agent.AgentOrchestrator
import dev.pocketagent.app.data.model.Session
import dev.pocketagent.app.data.store.AgentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SessionsUiState(
    val loading: Boolean = true,
    val sessions: List<Session> = emptyList(),
    val runningIds: Set<String> = emptySet(),
    val error: String? = null,
    val creating: Boolean = false,
    val createdId: String? = null,
    val deletingId: String? = null,
)

class SessionsViewModel(
    private val store: AgentStore,
    private val orchestrator: AgentOrchestrator,
) : ViewModel() {

    private data class LocalState(
        val error: String? = null,
        val creating: Boolean = false,
        val createdId: String? = null,
        val deletingId: String? = null,
    )

    private val local = MutableStateFlow(LocalState())

    val state: StateFlow<SessionsUiState> = combine(
        store.observeSessions(),
        orchestrator.runs,
        local,
    ) { sessions, runs, localState ->
        SessionsUiState(
            loading = false,
            sessions = sessions,
            runningIds = runs.keys.toSet(),
            error = localState.error,
            creating = localState.creating,
            createdId = localState.createdId,
            deletingId = localState.deletingId,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SessionsUiState())

    fun create() {
        if (local.value.creating) return
        local.update { it.copy(creating = true, error = null) }
        viewModelScope.launch {
            try {
                val session = store.createSession()
                local.update { it.copy(creating = false, createdId = session.id) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                local.update {
                    it.copy(
                        creating = false,
                        error = t.message?.takeIf { msg -> msg.isNotBlank() }
                            ?: "Não foi possível criar a sessão.",
                    )
                }
            }
        }
    }

    fun consumeCreated() = local.update { it.copy(createdId = null) }

    fun delete(id: String) {
        if (local.value.deletingId != null) return
        local.update { it.copy(deletingId = id, error = null) }
        viewModelScope.launch {
            orchestrator.stop(id)
            try {
                store.deleteSession(id)
                local.update { it.copy(deletingId = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                local.update {
                    it.copy(
                        deletingId = null,
                        error = t.message?.takeIf { msg -> msg.isNotBlank() }
                            ?: "Não foi possível excluir a sessão.",
                    )
                }
            }
        }
    }

    fun clearError() = local.update { it.copy(error = null) }
}
