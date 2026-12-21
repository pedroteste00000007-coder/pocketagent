package dev.pocketagent.app.data.db

import androidx.room.withTransaction
import dev.pocketagent.app.data.model.ChatMessage
import dev.pocketagent.app.data.model.DEFAULT_SESSION_TITLE
import dev.pocketagent.app.data.model.MessagePart
import dev.pocketagent.app.data.model.MessageRole
import dev.pocketagent.app.data.model.Session
import dev.pocketagent.app.data.store.AgentStore
import dev.pocketagent.app.data.store.MemoryEntry
import dev.pocketagent.app.data.store.MemoryStore
import dev.pocketagent.app.data.store.PermissionStore
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomAgentStore(
    private val db: AppDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) : AgentStore {

    private val sessions = db.sessionDao()
    private val messages = db.messageDao()

    override fun observeSessions(): Flow<List<Session>> =
        sessions.observeAll().map { list -> list.map { it.toModel() } }

    override fun observeSession(id: String): Flow<Session?> =
        sessions.observe(id).map { it?.toModel() }

    override fun observeMessages(sessionId: String): Flow<List<ChatMessage>> =
        messages.observeForSession(sessionId).map { list -> list.map { it.toModel() } }

    override suspend fun getSession(id: String): Session? = sessions.get(id)?.toModel()

    override suspend fun createSession(): Session {
        val now = clock()
        val session = Session(
            id = newId(),
            title = DEFAULT_SESSION_TITLE,
            createdAt = now,
            updatedAt = now,
        )
        sessions.insert(
            SessionEntity(
                id = session.id,
                title = session.title,
                createdAt = session.createdAt,
                updatedAt = session.updatedAt,
            ),
        )
        return session
    }

    override suspend fun renameSession(id: String, title: String) {
        sessions.updateTitle(id, title, clock())
    }

    override suspend fun touchSession(id: String) {
        sessions.touch(id, clock())
    }

    override suspend fun deleteSession(id: String) {
        sessions.delete(id)
    }

    override suspend fun getMessages(sessionId: String): List<ChatMessage> =
        messages.getForSession(sessionId).map { it.toModel() }

    override suspend fun insertMessage(
        sessionId: String,
        role: MessageRole,
        error: String?,
        createdAt: Long,
    ): String {
        val id = newId()
        db.withTransaction {
            val seq = messages.maxSeq(sessionId) + 1
            messages.insert(
                MessageEntity(
                    id = id,
                    sessionId = sessionId,
                    role = role.name,
                    error = error,
                    seq = seq,
                    createdAt = createdAt,
                ),
            )
            sessions.touch(sessionId, clock())
        }
        return id
    }

    override suspend fun updateMessageError(messageId: String, error: String?) {
        messages.updateError(messageId, error)
    }

    override suspend fun upsertPart(messageId: String, part: MessagePart) {
        val entity = when (part) {
            is MessagePart.Text -> PartEntity(
                id = "$messageId:text:${part.ordinal}",
                messageId = messageId,
                type = "text",
                orderIndex = 1_000 + part.ordinal,
                text = part.text,
                ordinal = part.ordinal,
            )

            is MessagePart.Reasoning -> PartEntity(
                id = "$messageId:reasoning:${part.ordinal}",
                messageId = messageId,
                type = "reasoning",
                orderIndex = part.ordinal,
                text = part.text,
                ordinal = part.ordinal,
            )

            is MessagePart.Tool -> {
                val partId = "$messageId:tool:${part.id}"
                val existing = messages.getPart(partId)
                val orderIndex = existing?.orderIndex ?: (2_000 + messages.countToolParts(messageId))
                PartEntity(
                    id = partId,
                    messageId = messageId,
                    type = "tool",
                    orderIndex = orderIndex,
                    toolId = part.id,
                    toolName = part.name,
                    status = part.status.name,
                    input = part.input,
                    output = part.output,
                    error = part.error,
                )
            }
        }
        messages.upsertPart(entity)
    }
}

class RoomMemoryStore(
    private val dao: MemoryDao,
    private val clock: () -> Long = System::currentTimeMillis,
) : MemoryStore {

    override suspend fun list(): List<MemoryEntry> = dao.getAll().map { it.toModel() }

    override suspend fun get(name: String): MemoryEntry? = dao.get(name)?.toModel()

    override suspend fun save(name: String, content: String): MemoryEntry {
        val entity = MemoryEntity(name = name, content = content, updatedAt = clock())
        dao.upsert(entity)
        return entity.toModel()
    }

    override suspend fun delete(name: String) {
        dao.delete(name)
    }

    override fun observeAll(): Flow<List<MemoryEntry>> =
        dao.observeAll().map { list -> list.map { it.toModel() } }

    private fun MemoryEntity.toModel() = MemoryEntry(name, content, updatedAt)
}

class RoomPermissionStore(
    private val dao: PermissionDao,
    private val clock: () -> Long = System::currentTimeMillis,
) : PermissionStore {

    override suspend fun alwaysGranted(): Set<String> = dao.getAll().toSet()

    override suspend fun grant(toolName: String) {
        dao.grant(AlwaysPermissionEntity(toolName = toolName, grantedAt = clock()))
    }

    override suspend fun revoke(toolName: String) {
        dao.revoke(toolName)
    }

    override fun observeAlwaysGranted(): Flow<Set<String>> =
        dao.observeAll().map { it.toSet() }
}
