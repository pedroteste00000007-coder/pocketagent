package dev.pocketagent.app.core

import android.content.Context
import dev.pocketagent.app.core.agent.AgentOrchestrator
import dev.pocketagent.app.core.tools.AndroidWorkspaceProvider
import dev.pocketagent.app.core.tools.FsTools
import dev.pocketagent.app.core.tools.MemoryTools
import dev.pocketagent.app.core.tools.ToolContext
import dev.pocketagent.app.core.tools.ToolContextFactory
import dev.pocketagent.app.core.tools.ToolRegistry
import dev.pocketagent.app.core.tools.WebTools
import dev.pocketagent.app.data.SettingsStore
import dev.pocketagent.app.data.db.AppDatabase
import dev.pocketagent.app.data.db.RoomAgentStore
import dev.pocketagent.app.data.db.RoomMemoryStore
import dev.pocketagent.app.data.db.RoomPermissionStore
import dev.pocketagent.app.data.llm.NetworkLlmProviderFactory
import dev.pocketagent.app.data.store.AgentStore
import dev.pocketagent.app.data.store.MemoryStore
import dev.pocketagent.app.data.store.PermissionStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

class AppContainer(context: Context) {

    val appContext: Context = context.applicationContext

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    // Streaming calls must not time out while the model is silent between deltas.
    private val llmClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    val settings = SettingsStore(appContext)

    private val database = AppDatabase.create(appContext)
    val agentStore: AgentStore = RoomAgentStore(database)
    val memoryStore: MemoryStore = RoomMemoryStore(database.memoryDao())
    val permissionStore: PermissionStore = RoomPermissionStore(database.permissionDao())

    private val workspaceProvider = AndroidWorkspaceProvider(appContext)

    val toolRegistry = ToolRegistry(FsTools.all() + WebTools.all() + MemoryTools.all())

    private val toolContextFactory = ToolContextFactory { sessionId, callId, config ->
        ToolContext(
            sessionId = sessionId,
            callId = callId,
            workspace = workspaceProvider.workspace(config),
            memory = memoryStore,
            httpClient = httpClient,
            json = json,
        )
    }

    val orchestrator = AgentOrchestrator(
        store = agentStore,
        configProvider = { settings.current() },
        providerFactory = NetworkLlmProviderFactory(json, llmClient),
        tools = toolRegistry,
        contextFactory = toolContextFactory,
        permissions = permissionStore,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        json = json,
    )
}
