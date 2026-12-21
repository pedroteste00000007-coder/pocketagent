package dev.pocketagent.app.core

import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.llm.LlmEvent
import dev.pocketagent.app.data.llm.LlmProvider
import dev.pocketagent.app.data.llm.LlmRequest
import dev.pocketagent.app.data.model.ChatMessage
import dev.pocketagent.app.data.model.MessagePart
import dev.pocketagent.app.data.model.MessageRole
import dev.pocketagent.app.data.model.Session
import dev.pocketagent.app.data.store.AgentStore
import dev.pocketagent.app.data.store.MemoryEntry
import dev.pocketagent.app.data.store.MemoryStore
import dev.pocketagent.app.data.store.PermissionStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/** In-memory [AgentStore] for JVM unit tests: StateFlows emulate Room's observables. */
internal class InMemoryAgentStore(
    private val clock: () -> Long = System::currentTimeMillis,
) : AgentStore {

    private var nextId = 0
    private val sessions = MutableStateFlow<Map<String, Session>>(emptyMap())
    private val messages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())

    var partWrites = 0
        private set

    override fun observeSessions(): Flow<List<Session>> =
        sessions.map { map -> map.values.sortedByDescending { it.updatedAt } }

    override fun observeSession(id: String): Flow<Session?> = sessions.map { it[id] }

    override fun observeMessages(sessionId: String): Flow<List<ChatMessage>> =
        messages.map { it[sessionId].orEmpty() }

    override suspend fun getSession(id: String): Session? = sessions.value[id]

    override suspend fun createSession(): Session {
        val now = clock()
        val session = Session(
            id = "s${++nextId}",
            title = "Nova sessão",
            createdAt = now,
            updatedAt = now,
        )
        sessions.value = sessions.value + (session.id to session)
        return session
    }

    override suspend fun renameSession(id: String, title: String) {
        val current = sessions.value[id] ?: return
        sessions.value = sessions.value + (id to current.copy(title = title, updatedAt = clock()))
    }

    override suspend fun touchSession(id: String) {
        val current = sessions.value[id] ?: return
        sessions.value = sessions.value + (id to current.copy(updatedAt = clock()))
    }

    override suspend fun deleteSession(id: String) {
        sessions.value = sessions.value - id
        messages.value = messages.value - id
    }

    override suspend fun getMessages(sessionId: String): List<ChatMessage> =
        messages.value[sessionId].orEmpty()

    override suspend fun insertMessage(
        sessionId: String,
        role: MessageRole,
        error: String?,
        createdAt: Long,
    ): String {
        val id = "m${++nextId}"
        val message = ChatMessage(
            id = id,
            sessionId = sessionId,
            role = role,
            createdAt = createdAt,
            error = error,
        )
        messages.value = messages.value + (sessionId to (messages.value[sessionId].orEmpty() + message))
        return id
    }

    override suspend fun updateMessageError(messageId: String, error: String?) {
        messages.value = messages.value.mapValues { (_, list) ->
            list.map { if (it.id == messageId) it.copy(error = error) else it }
        }
    }

    override suspend fun upsertPart(messageId: String, part: MessagePart) {
        partWrites++
        messages.value = messages.value.mapValues { (_, list) ->
            list.map { message ->
                if (message.id != messageId) return@map message
                val index = message.parts.indexOfFirst { samePart(it, part) }
                val updated = if (index >= 0) {
                    message.parts.toMutableList().also { it[index] = part }
                } else {
                    message.parts + part
                }
                message.copy(parts = updated)
            }
        }
    }

    private fun samePart(a: MessagePart, b: MessagePart): Boolean = when {
        a is MessagePart.Text && b is MessagePart.Text -> a.ordinal == b.ordinal
        a is MessagePart.Reasoning && b is MessagePart.Reasoning -> a.ordinal == b.ordinal
        a is MessagePart.Tool && b is MessagePart.Tool -> a.id == b.id
        else -> false
    }
}

/** Scripted provider: each `stream` call consumes the next event list and records the request. */
internal class ScriptedProvider(
    private val responses: List<List<LlmEvent>>,
) : LlmProvider {

    val requests = mutableListOf<LlmRequest>()
    val configs = mutableListOf<AgentConfig>()
    private var callIndex = 0

    override fun stream(config: AgentConfig, request: LlmRequest): Flow<LlmEvent> = flow {
        requests += request
        configs += config
        val events = responses.getOrNull(callIndex).orEmpty()
        callIndex++
        events.forEach { emit(it) }
    }
}

internal class InMemoryMemoryStore : MemoryStore {
    private val entries = MutableStateFlow<Map<String, MemoryEntry>>(emptyMap())

    override suspend fun list(): List<MemoryEntry> =
        entries.value.values.sortedBy { it.name.lowercase() }

    override suspend fun get(name: String): MemoryEntry? = entries.value[name]

    override suspend fun save(name: String, content: String): MemoryEntry {
        val entry = MemoryEntry(name = name, content = content, updatedAt = System.currentTimeMillis())
        entries.value = entries.value + (name to entry)
        return entry
    }

    override suspend fun delete(name: String) {
        entries.value = entries.value - name
    }

    override fun observeAll(): Flow<List<MemoryEntry>> =
        entries.map { map -> map.values.sortedBy { it.name.lowercase() } }
}

internal class InMemoryPermissionStore : PermissionStore {
    private val granted = MutableStateFlow<Set<String>>(emptySet())

    override suspend fun alwaysGranted(): Set<String> = granted.value

    override suspend fun grant(toolName: String) {
        granted.value = granted.value + toolName
    }

    override suspend fun revoke(toolName: String) {
        granted.value = granted.value - toolName
    }

    override fun observeAlwaysGranted(): Flow<Set<String>> = granted
}
