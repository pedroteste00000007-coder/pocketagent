package dev.pocketagent.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.pocketagent.app.data.api.ServerConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pocketagent_settings",
)

class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val cipher = TokenCipher()

    private object Keys {
        val BASE_URL = stringPreferencesKey("base_url")
        val TOKEN_ENCRYPTED = stringPreferencesKey("token_encrypted")
        val TOKEN_LEGACY = stringPreferencesKey("token")
    }

    val config: Flow<ServerConfig> = appContext.settingsDataStore.data.map { prefs ->
        ServerConfig(
            baseUrl = prefs[Keys.BASE_URL].orEmpty(),
            token = readToken(prefs),
        )
    }

    private fun readToken(prefs: Preferences): String {
        val encrypted = prefs[Keys.TOKEN_ENCRYPTED]
        if (encrypted != null) return cipher.decrypt(encrypted)
        // Legacy plaintext value, migrated by current() before it is used.
        return prefs[Keys.TOKEN_LEGACY].orEmpty()
    }

    suspend fun current(): ServerConfig {
        val prefs = appContext.settingsDataStore.data.first()
        val encrypted = prefs[Keys.TOKEN_ENCRYPTED]
        if (encrypted != null) {
            return ServerConfig(
                baseUrl = prefs[Keys.BASE_URL].orEmpty(),
                token = cipher.decrypt(encrypted),
            )
        }

        val legacy = prefs[Keys.TOKEN_LEGACY].orEmpty()
        if (legacy.isNotEmpty()) {
            // Best effort: if the keystore is unavailable, keep the legacy value
            // so the user is not locked out; the next save encrypts it.
            runCatching { cipher.encrypt(legacy) }.getOrNull()?.let { stored ->
                appContext.settingsDataStore.edit { mutable ->
                    mutable[Keys.TOKEN_ENCRYPTED] = stored
                    mutable.remove(Keys.TOKEN_LEGACY)
                }
            }
        }
        return ServerConfig(
            baseUrl = prefs[Keys.BASE_URL].orEmpty(),
            token = legacy,
        )
    }

    suspend fun save(config: ServerConfig) {
        val token = config.token.trim()
        val encrypted = if (token.isEmpty()) "" else cipher.encrypt(token)
        appContext.settingsDataStore.edit { prefs ->
            prefs[Keys.BASE_URL] = config.normalizedBaseUrl
            prefs[Keys.TOKEN_ENCRYPTED] = encrypted
            prefs.remove(Keys.TOKEN_LEGACY)
        }
    }
}
