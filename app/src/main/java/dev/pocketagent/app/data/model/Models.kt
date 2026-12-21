package dev.pocketagent.app.data.model

const val DEFAULT_SESSION_TITLE = "Nova sessão"

enum class ToolStatus { STREAMING, RUNNING, COMPLETED, ERROR }

enum class MessageRole { USER, ASSISTANT, SYSTEM }

sealed interface MessagePart {
    data class Text(val text: String, val ordinal: Int = 0) : MessagePart
    data class Reasoning(val text: String, val ordinal: Int = 0) : MessagePart
    data class Tool(
        val id: String,
        val name: String,
        val status: ToolStatus,
        val input: String = "",
        val output: String? = null,
        val error: String? = null,
    ) : MessagePart
}

data class ChatMessage(
    val id: String,
    val sessionId: String,
    val role: MessageRole,
    val createdAt: Long,
    val parts: List<MessagePart> = emptyList(),
    val error: String? = null,
) {
    val plainText: String
        get() = parts.filterIsInstance<MessagePart.Text>().joinToString("\n\n") { it.text }
}

data class Session(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
)
