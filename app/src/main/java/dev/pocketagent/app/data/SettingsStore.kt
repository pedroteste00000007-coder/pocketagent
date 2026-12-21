package dev.pocketagent.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pocketagent_settings",
)

class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val cipher = SecretCipher()

    private object Keys {
        val PROVIDER = stringPreferencesKey("agent_provider")
        val WORKSPACE = stringPreferencesKey("agent_workspace_uri")

        fun apiKey(type: LlmProviderType) = stringPreferencesKey("agent_api_key_${type.id}")
        fun baseUrl(type: LlmProviderType) = stringPreferencesKey("agent_base_url_${type.id}")
        fun model(type: LlmProviderType) = stringPreferencesKey("agent_model_${type.id}")
    }

    val config: Flow<AgentConfig> = appContext.settingsDataStore.data.map(::toConfig)

    suspend fun current(): AgentConfig = toConfig(appContext.settingsDataStore.data.first())

    /** Loads the saved values for [type], with defaults filled in for the form. */
    suspend fun forProvider(type: LlmProviderType): AgentConfig {
        val prefs = appContext.settingsDataStore.data.first()
        return AgentConfig(
            provider = type,
            apiKey = readApiKey(prefs, type),
            baseUrl = prefs[Keys.baseUrl(type)].orEmpty().trim().ifBlank { type.defaultBaseUrl },
            model = prefs[Keys.model(type)].orEmpty().trim().ifBlank { type.defaultModel },
            workspaceUri = prefs[Keys.WORKSPACE].orEmpty(),
        )
    }

    suspend fun save(config: AgentConfig) {
        val apiKey = config.apiKey.trim()
        val encrypted = if (apiKey.isEmpty()) "" else cipher.encrypt(apiKey)
        appContext.settingsDataStore.edit { prefs ->
            prefs[Keys.PROVIDER] = config.provider.id
            prefs[Keys.apiKey(config.provider)] = encrypted
            prefs[Keys.baseUrl(config.provider)] = config.baseUrl.trim()
            prefs[Keys.model(config.provider)] = config.model.trim()
            prefs[Keys.WORKSPACE] = config.workspaceUri.trim()
        }
    }

    private fun toConfig(prefs: Preferences): AgentConfig {
        val provider = LlmProviderType.fromId(prefs[Keys.PROVIDER])
        return AgentConfig(
            provider = provider,
            apiKey = readApiKey(prefs, provider),
            baseUrl = prefs[Keys.baseUrl(provider)].orEmpty(),
            model = prefs[Keys.model(provider)].orEmpty(),
            workspaceUri = prefs[Keys.WORKSPACE].orEmpty(),
        )
    }

    private fun readApiKey(prefs: Preferences, type: LlmProviderType): String {
        val encrypted = prefs[Keys.apiKey(type)].orEmpty()
        return if (encrypted.isEmpty()) "" else cipher.decrypt(encrypted)
    }
}
