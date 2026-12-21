package dev.pocketagent.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.LlmProviderType
import dev.pocketagent.app.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class SettingsUiState(
    val provider: LlmProviderType = LlmProviderType.OPENAI_COMPATIBLE,
    val apiKey: String = "",
    val baseUrl: String = LlmProviderType.OPENAI_COMPATIBLE.defaultBaseUrl,
    val model: String = LlmProviderType.OPENAI_COMPATIBLE.defaultModel,
    val workspaceUri: String = "",
    val loading: Boolean = true,
    val saving: Boolean = false,
    val switching: Boolean = false,
    val error: String? = null,
    val done: Boolean = false,
)

class SettingsViewModel(private val settings: SettingsStore) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                val selected = settings.current().provider
                val config = settings.forProvider(selected)
                _state.update {
                    it.copy(
                        provider = config.provider,
                        apiKey = config.apiKey,
                        baseUrl = config.baseUrl.ifBlank { config.provider.defaultBaseUrl },
                        model = config.model.ifBlank { config.provider.defaultModel },
                        workspaceUri = config.workspaceUri,
                        loading = false,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(loading = false, error = t.message ?: "Não foi possível carregar as configurações.")
                }
            }
        }
    }

    fun setApiKey(value: String) = _state.update { it.copy(apiKey = value, error = null) }

    fun setBaseUrl(value: String) = _state.update { it.copy(baseUrl = value, error = null) }

    fun setModel(value: String) = _state.update { it.copy(model = value, error = null) }

    fun setWorkspaceUri(uri: String?) = _state.update { it.copy(workspaceUri = uri.orEmpty(), error = null) }

    fun selectProvider(type: LlmProviderType) {
        val current = _state.value
        if (type == current.provider || current.switching || current.saving) return
        viewModelScope.launch {
            _state.update { it.copy(switching = true, error = null) }
            try {
                val saved = settings.forProvider(type)
                _state.update {
                    it.copy(
                        provider = type,
                        apiKey = saved.apiKey,
                        baseUrl = saved.baseUrl.ifBlank { type.defaultBaseUrl },
                        model = saved.model.ifBlank { type.defaultModel },
                        switching = false,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(switching = false, error = t.message ?: "Não foi possível trocar de provedor.")
                }
            }
        }
    }

    fun resetDefaults() {
        val type = _state.value.provider
        _state.update {
            it.copy(baseUrl = type.defaultBaseUrl, model = type.defaultModel, error = null)
        }
    }

    fun save() {
        val current = _state.value
        if (current.saving || current.switching || current.loading) return
        val config = AgentConfig(
            provider = current.provider,
            apiKey = current.apiKey.trim(),
            baseUrl = current.baseUrl.trim().ifBlank { current.provider.defaultBaseUrl },
            model = current.model.trim().ifBlank { current.provider.defaultModel },
            workspaceUri = current.workspaceUri.trim(),
        )
        if (config.effectiveBaseUrl.toHttpUrlOrNull() == null) {
            _state.update {
                it.copy(error = "URL base inválida. Exemplo: ${current.provider.defaultBaseUrl}")
            }
            return
        }
        if (!config.isConfigured) {
            _state.update { it.copy(error = "Informe a API key do provedor.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(saving = true, error = null) }
            try {
                settings.save(config)
                _state.update { it.copy(saving = false, done = true) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(saving = false, error = t.message ?: "Não foi possível salvar as configurações.")
                }
            }
        }
    }

    fun consumeDone() = _state.update { it.copy(done = false) }

    fun clearError() = _state.update { it.copy(error = null) }
}
