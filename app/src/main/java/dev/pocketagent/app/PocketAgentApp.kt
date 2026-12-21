package dev.pocketagent.app

import android.app.Application
import dev.pocketagent.app.core.AppContainer

class PocketAgentApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
