package dev.pocketagent.app.core

import android.content.Context
import dev.pocketagent.app.data.SettingsStore
import dev.pocketagent.app.data.api.OpenCodeApi
import kotlinx.serialization.json.Json

class AppContainer(context: Context) {
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    val settings = SettingsStore(context)
    val api = OpenCodeApi(json)
}
