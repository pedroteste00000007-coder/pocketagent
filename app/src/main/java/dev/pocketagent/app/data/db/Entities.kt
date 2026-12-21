package dev.pocketagent.app.data.db

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import dev.pocketagent.app.data.model.ChatMessage
import dev.pocketagent.app.data.model.MessagePart
import dev.pocketagent.app.data.model.MessageRole
import dev.pocketagent.app.data.model.Session
import dev.pocketagent.app.data.model.ToolStatus

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("sessionId")],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val role: String,
    val error: String? = null,
    val seq: Long,
    val createdAt: Long,
)

@Entity(
    tableName = "parts",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("messageId")],
)
data class PartEntity(
    @PrimaryKey val id: String,
    val messageId: String,
    val type: String,
    val orderIndex: Int,
    val text: String = "",
    val ordinal: Int = 0,
    val toolId: String = "",
    val toolName: String = "",
    val status: String = "",
    val input: String = "",
    val output: String? = null,
    val error: String? = null,
)

@Entity(tableName = "memories")
data class MemoryEntity(
    @PrimaryKey val name: String,
    val content: String,
    val updatedAt: Long,
)

@Entity(tableName = "always_permissions")
data class AlwaysPermissionEntity(
    @PrimaryKey val toolName: String,
    val grantedAt: Long,
)

data class MessageWithParts(
    @Embedded val message: MessageEntity,
    @Relation(parentColumn = "id", entityColumn = "messageId")
    val parts: List<PartEntity>,
) {
    fun toModel(): ChatMessage = ChatMessage(
        id = message.id,
        sessionId = message.sessionId,
        role = runCatching { MessageRole.valueOf(message.role) }.getOrDefault(MessageRole.ASSISTANT),
        createdAt = message.createdAt,
        parts = parts.sortedWith(compareBy({ it.orderIndex }, { it.id })).map { it.toModel() },
        error = message.error,
    )
}

fun PartEntity.toModel(): MessagePart = when (type) {
    "text" -> MessagePart.Text(text = text, ordinal = ordinal)
    "reasoning" -> MessagePart.Reasoning(text = text, ordinal = ordinal)
    "tool" -> MessagePart.Tool(
        id = toolId,
        name = toolName,
        status = runCatching { ToolStatus.valueOf(status) }.getOrDefault(ToolStatus.RUNNING),
        input = input,
        output = output,
        error = error,
    )
    else -> MessagePart.Text(text = text, ordinal = ordinal)
}

fun SessionEntity.toModel(): Session = Session(
    id = id,
    title = title,
    createdAt = createdAt,
    updatedAt = updatedAt,
)
