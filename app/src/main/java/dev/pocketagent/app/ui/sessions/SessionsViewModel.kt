package dev.pocketagent.app.ui.sessions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketagent.app.core.friendlyMessage
import dev.pocketagent.app.data.SettingsStore
import dev.pocketagent.app.data.api.OpenCodeApi
import dev.pocketagent.app.data.api.SessionSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SessionsUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val sessions: List<SessionSummary> = emptyList(),
    val error: String? = null,
    val serverVersion: String? = null,
    val creating: Boolean = false,
    val createdId: String? = null,
    val deletingId: String? = null,
)

class SessionsViewModel(
    private val api: OpenCodeApi,
    private val settings: SettingsStore,
) : ViewModel() {

    private val _state = MutableStateFlow(SessionsUiState())
    val state: StateFlow<SessionsUiState> = _state.asStateFlow()

    private var loadJob: Job? = null

    // Loading is driven by ON_RESUME in SessionsScreen so that the first entry
    // and every return (from Settings or from a chat) run a single load.
    fun load() {
        if (loadJob?.isActive == true) return
        loadJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    loading = it.sessions.isEmpty(),
                    refreshing = it.sessions.isNotEmpty(),
                    error = null,
                )
            }
            try {
                val config = settings.current()
                check(config.isConfigured) { "Servidor não configurado. Toque na engrenagem." }
                val info = api.info(config)
                val sessions = api.listSessions(config)
                _state.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        sessions = sessions,
                        serverVersion = info.version,
                        error = null,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(loading = false, refreshing = false, error = t.friendlyMessage())
                }
            }
        }
    }

    fun create() {
        if (_state.value.creating) return
        viewModelScope.launch {
            _state.update { it.copy(creating = true, error = null) }
            try {
                val config = settings.current()
                val session = api.createSession(config)
                _state.update {
                    it.copy(
                        creating = false,
                        sessions = listOf(session) + it.sessions,
                        createdId = session.id,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { it.copy(creating = false, error = t.friendlyMessage()) }
            }
        }
    }

    fun delete(sessionID: String) {
        if (_state.value.deletingId != null) return
        viewModelScope.launch {
            _state.update { it.copy(deletingId = sessionID, error = null) }
            try {
                val config = settings.current()
                api.deleteSession(config, sessionID)
                _state.update {
                    it.copy(
                        deletingId = null,
                        sessions = it.sessions.filterNot { session -> session.id == sessionID },
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { it.copy(deletingId = null, error = t.friendlyMessage()) }
            }
        }
    }

    fun consumeCreated() {
        _state.update { it.copy(createdId = null) }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }
}
