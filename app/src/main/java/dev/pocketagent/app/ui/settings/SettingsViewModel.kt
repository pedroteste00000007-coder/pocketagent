package dev.pocketagent.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.LlmProviderType
import dev.pocketagent.app.data.SettingsStore
import dev.pocketagent.app.data.llm.ProviderProbe
import dev.pocketagent.app.data.store.MemoryEntry
import dev.pocketagent.app.data.store.MemoryStore
import dev.pocketagent.app.data.store.PermissionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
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
    val testing: Boolean = false,
    val testOk: Boolean? = null,
    val testMessage: String? = null,
    val alwaysPermissions: List<String> = emptyList(),
    val memories: List<MemoryEntry> = emptyList(),
    val error: String? = null,
    val done: Boolean = false,
)

class SettingsViewModel(
    private val settings: SettingsStore,
    private val memoryStore: MemoryStore,
    private val permissionStore: PermissionStore,
    private val probe: ProviderProbe,
) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    private var testJob: Job? = null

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
        viewModelScope.launch {
            permissionStore.observeAlwaysGranted()
                .catch { t ->
                    _state.update {
                        it.copy(error = t.message ?: "Não foi possível carregar as permissões.")
                    }
                }
                .collect { granted ->
                    _state.update { it.copy(alwaysPermissions = granted.sorted()) }
                }
        }
        viewModelScope.launch {
            memoryStore.observeAll()
                .catch { t ->
                    _state.update {
                        it.copy(error = t.message ?: "Não foi possível carregar as memórias.")
                    }
                }
                .collect { entries ->
                    _state.update { it.copy(memories = entries) }
                }
        }
    }

    fun setApiKey(value: String) {
        clearTestResult()
        _state.update { it.copy(apiKey = value, error = null) }
    }

    fun setBaseUrl(value: String) {
        clearTestResult()
        _state.update { it.copy(baseUrl = value, error = null) }
    }

    fun setModel(value: String) {
        clearTestResult()
        _state.update { it.copy(model = value, error = null) }
    }

    fun setWorkspaceUri(uri: String?) {
        _state.update { it.copy(workspaceUri = uri.orEmpty(), error = null) }
    }

    fun selectProvider(type: LlmProviderType) {
        val current = _state.value
        if (type == current.provider || current.switching || current.saving) return
        clearTestResult()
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
        clearTestResult()
        _state.update {
            it.copy(baseUrl = type.defaultBaseUrl, model = type.defaultModel, error = null)
        }
    }

    fun test() {
        val current = _state.value
        if (current.testing || current.saving || current.switching || current.loading) return
        val config = current.toConfig()
        if (config.effectiveBaseUrl.toHttpUrlOrNull() == null) {
            _state.update {
                it.copy(
                    testOk = false,
                    testMessage = "URL base inválida. Exemplo: ${current.provider.defaultBaseUrl}",
                )
            }
            return
        }
        if (!config.isConfigured) {
            _state.update { it.copy(testOk = false, testMessage = "Informe a API key do provedor.") }
            return
        }
        testJob?.cancel()
        testJob = viewModelScope.launch {
            _state.update { it.copy(testing = true, testOk = null, testMessage = null, error = null) }
            try {
                val result = probe.test(config)
                _state.update {
                    it.copy(testing = false, testOk = result.ok, testMessage = result.message)
                }
            } catch (ce: CancellationException) {
                _state.update { it.copy(testing = false) }
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        testing = false,
                        testOk = false,
                        testMessage = t.message ?: "Não foi possível testar a conexão.",
                    )
                }
            }
        }
    }

    fun save() {
        val current = _state.value
        if (current.saving || current.switching || current.testing || current.loading) return
        val config = current.toConfig()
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

    fun revokePermission(toolName: String) {
        viewModelScope.launch {
            try {
                permissionStore.revoke(toolName)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(error = t.message ?: "Não foi possível revogar a permissão.")
                }
            }
        }
    }

    fun deleteMemory(name: String) {
        viewModelScope.launch {
            try {
                memoryStore.delete(name)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(error = t.message ?: "Não foi possível apagar a memória.")
                }
            }
        }
    }

    fun consumeDone() = _state.update { it.copy(done = false) }

    fun clearError() = _state.update { it.copy(error = null) }

    private fun clearTestResult() {
        testJob?.cancel()
        testJob = null
        _state.update { it.copy(testOk = null, testMessage = null) }
    }
}

private fun SettingsUiState.toConfig(): AgentConfig = AgentConfig(
    provider = provider,
    apiKey = apiKey.trim(),
    baseUrl = baseUrl.trim().ifBlank { provider.defaultBaseUrl },
    model = model.trim().ifBlank { provider.defaultModel },
    workspaceUri = workspaceUri.trim(),
)
