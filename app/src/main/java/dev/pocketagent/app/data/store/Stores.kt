package dev.pocketagent.app.data.store

import dev.pocketagent.app.data.model.ChatMessage
import dev.pocketagent.app.data.model.MessagePart
import dev.pocketagent.app.data.model.MessageRole
import dev.pocketagent.app.data.model.Session
import kotlinx.coroutines.flow.Flow

interface AgentStore {
    fun observeSessions(): Flow<List<Session>>
    fun observeSession(id: String): Flow<Session?>
    fun observeMessages(sessionId: String): Flow<List<ChatMessage>>

    suspend fun getSession(id: String): Session?
    suspend fun createSession(): Session
    suspend fun renameSession(id: String, title: String)
    suspend fun touchSession(id: String)
    suspend fun deleteSession(id: String)

    suspend fun getMessages(sessionId: String): List<ChatMessage>
    suspend fun insertMessage(
        sessionId: String,
        role: MessageRole,
        error: String? = null,
        createdAt: Long,
    ): String
    suspend fun updateMessageError(messageId: String, error: String?)
    suspend fun upsertPart(messageId: String, part: MessagePart)
}

data class MemoryEntry(
    val name: String,
    val content: String,
    val updatedAt: Long,
)

interface MemoryStore {
    suspend fun list(): List<MemoryEntry>
    suspend fun get(name: String): MemoryEntry?
    suspend fun save(name: String, content: String): MemoryEntry
    suspend fun delete(name: String)
    fun observeAll(): Flow<List<MemoryEntry>>
}

interface PermissionStore {
    suspend fun alwaysGranted(): Set<String>
    suspend fun grant(toolName: String)
    suspend fun revoke(toolName: String)
    fun observeAlwaysGranted(): Flow<Set<String>>
}
