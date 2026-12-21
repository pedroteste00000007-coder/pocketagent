package dev.pocketagent.app.ui.connect

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketagent.app.core.friendlyMessage
import dev.pocketagent.app.data.SettingsStore
import dev.pocketagent.app.data.api.DEFAULT_BASE_URL
import dev.pocketagent.app.data.api.OpenCodeApi
import dev.pocketagent.app.data.api.ServerConfig
import dev.pocketagent.app.data.api.ServerInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class ConnectUiState(
    val url: String = "",
    val token: String = "",
    val connecting: Boolean = false,
    val testing: Boolean = false,
    val info: ServerInfo? = null,
    val error: String? = null,
    val done: Boolean = false,
)

class ConnectViewModel(
    private val api: OpenCodeApi,
    private val settings: SettingsStore,
) : ViewModel() {

    private val _state = MutableStateFlow(ConnectUiState())
    val state: StateFlow<ConnectUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val config = settings.current()
            _state.update {
                it.copy(
                    url = config.baseUrl.ifBlank { DEFAULT_BASE_URL },
                    token = config.token,
                )
            }
        }
    }

    fun setUrl(value: String) {
        _state.update { it.copy(url = value, error = null, info = null) }
    }

    fun setToken(value: String) {
        _state.update { it.copy(token = value, error = null, info = null) }
    }

    fun useLocalDefault() {
        _state.update { it.copy(url = DEFAULT_BASE_URL, error = null, info = null) }
    }

    fun connect() {
        val current = _state.value
        if (current.connecting || current.testing) return
        val config = validated() ?: return
        viewModelScope.launch {
            _state.update { it.copy(connecting = true, error = null, info = null) }
            try {
                api.info(config)
                settings.save(config)
                _state.update { it.copy(connecting = false, done = true) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { it.copy(connecting = false, error = t.friendlyMessage()) }
            }
        }
    }

    /** Checks the server without saving the settings. */
    fun testConnection() {
        val current = _state.value
        if (current.connecting || current.testing) return
        val config = validated() ?: return
        viewModelScope.launch {
            _state.update { it.copy(testing = true, error = null, info = null) }
            try {
                val info = api.info(config)
                _state.update { it.copy(testing = false, info = info) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { it.copy(testing = false, error = t.friendlyMessage()) }
            }
        }
    }

    fun consumeDone() {
        _state.update { it.copy(done = false) }
    }

    private fun validated(): ServerConfig? {
        val current = _state.value
        val config = ServerConfig(current.url, current.token)
        if (!config.isConfigured) {
            _state.update { it.copy(error = "Informe a URL do servidor.") }
            return null
        }
        if (config.normalizedBaseUrl.toHttpUrlOrNull() == null) {
            _state.update { it.copy(error = "URL inválida. Exemplo: http://127.0.0.1:4096") }
            return null
        }
        return config
    }
}
