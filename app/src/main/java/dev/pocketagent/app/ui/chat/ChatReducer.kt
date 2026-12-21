package dev.pocketagent.app.ui.chat

import dev.pocketagent.app.data.api.ChatMessage
import dev.pocketagent.app.data.api.MessagePart
import dev.pocketagent.app.data.api.MessageRole
import dev.pocketagent.app.data.api.PermissionPrompt
import dev.pocketagent.app.data.api.ToolStatus
import dev.pocketagent.app.data.api.V2Event
import dev.pocketagent.app.data.api.contentToText
import dev.pocketagent.app.data.api.long
import dev.pocketagent.app.data.api.obj
import dev.pocketagent.app.data.api.parsePermission
import dev.pocketagent.app.data.api.str
import dev.pocketagent.app.data.api.stringify

/** Chat state the SSE reducer is allowed to touch. */
internal data class ChatContent(
    val messages: List<ChatMessage> = emptyList(),
    val busy: Boolean = false,
    val permissions: List<PermissionPrompt> = emptyList(),
    val sessionTitle: String = "",
    val error: String? = null,
)

internal data class ChatReduction(
    val content: ChatContent,
    val reload: Boolean = false,
)

/**
 * Pure event reducer: returns null when the event does not belong to [sessionId].
 * [reload] asks the caller to resynchronise messages from the REST API.
 */
internal fun reduceChatEvent(
    current: ChatContent,
    event: V2Event,
    sessionId: String,
): ChatReduction? {
    val data = event.data
    if (data.str("sessionID") != sessionId) return null

    return when (event.type) {
        "session.text.started" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val ordinal = data.long("ordinal")?.toInt() ?: 0
            ChatReduction(
                current.ensureAssistant(messageID, event.created) { parts ->
                    if (parts.any { it is MessagePart.Text && it.ordinal == ordinal }) {
                        parts
                    } else {
                        parts + MessagePart.Text("", ordinal)
                    }
                },
            )
        }

        "session.text.delta" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val ordinal = data.long("ordinal")?.toInt() ?: 0
            ChatReduction(
                current.appendText(
                    messageID,
                    ordinal,
                    data.str("delta").orEmpty(),
                    event.created,
                ),
            )
        }

        "session.text.ended" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val ordinal = data.long("ordinal")?.toInt() ?: 0
            ChatReduction(
                current.setText(messageID, ordinal, data.str("text").orEmpty(), event.created),
            )
        }

        "session.reasoning.started" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val ordinal = data.long("ordinal")?.toInt() ?: 0
            ChatReduction(
                current.ensureAssistant(messageID, event.created) { parts ->
                    if (parts.any { it is MessagePart.Reasoning && it.ordinal == ordinal }) {
                        parts
                    } else {
                        parts + MessagePart.Reasoning("", ordinal)
                    }
                },
            )
        }

        "session.reasoning.delta" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val ordinal = data.long("ordinal")?.toInt() ?: 0
            ChatReduction(
                current.appendReasoning(
                    messageID,
                    ordinal,
                    data.str("delta").orEmpty(),
                    event.created,
                ),
            )
        }

        "session.reasoning.ended" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val ordinal = data.long("ordinal")?.toInt() ?: 0
            ChatReduction(
                current.setReasoning(
                    messageID,
                    ordinal,
                    data.str("text").orEmpty(),
                    event.created,
                ),
            )
        }

        "session.tool.input.started" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val toolID = data.str("id") ?: return null
            val name = data.str("name").orEmpty()
            ChatReduction(
                current.upsertTool(messageID, toolID, event.created) { existing ->
                    if (existing == null) {
                        MessagePart.Tool(toolID, name, ToolStatus.STREAMING)
                    } else {
                        existing.copy(name = name.ifBlank { existing.name })
                    }
                },
            )
        }

        "session.tool.input.delta" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val toolID = data.str("id") ?: return null
            val delta = data.str("delta").orEmpty()
            ChatReduction(
                current.upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.STREAMING)
                    tool.copy(input = tool.input + delta)
                },
            )
        }

        "session.tool.input.ended" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val toolID = data.str("id") ?: return null
            val text = data.str("text").orEmpty()
            ChatReduction(
                current.upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.STREAMING)
                    tool.copy(input = text)
                },
            )
        }

        "session.tool.called" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val toolID = data.str("id") ?: return null
            val input = stringify(data["input"])
            ChatReduction(
                current.upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.RUNNING)
                    tool.copy(
                        status = ToolStatus.RUNNING,
                        input = input.ifBlank { tool.input },
                    )
                },
            )
        }

        "session.tool.success" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val toolID = data.str("id") ?: return null
            val output = contentToText(data["content"])
            ChatReduction(
                current.upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.COMPLETED)
                    tool.copy(
                        status = ToolStatus.COMPLETED,
                        output = output ?: tool.output,
                        error = null,
                    )
                },
            )
        }

        "session.tool.failed" -> {
            val messageID = data.str("assistantMessageID") ?: return null
            val toolID = data.str("id") ?: return null
            val error = data.obj("error")?.str("message") ?: "Falha na ferramenta"
            ChatReduction(
                current.upsertTool(messageID, toolID, event.created) { existing ->
                    val tool = existing ?: MessagePart.Tool(toolID, "", ToolStatus.ERROR)
                    tool.copy(status = ToolStatus.ERROR, error = error)
                },
            )
        }

        "session.execution.started" -> ChatReduction(current.copy(busy = true))

        "session.execution.succeeded", "session.execution.interrupted" ->
            ChatReduction(current.copy(busy = false), reload = true)

        "session.execution.failed" -> {
            val message = data.obj("error")?.str("message") ?: "A execução falhou."
            ChatReduction(current.copy(busy = false, error = message), reload = true)
        }

        "session.step.failed" -> {
            val message = data.obj("error")?.str("message") ?: "Um passo da execução falhou."
            ChatReduction(current.copy(error = message))
        }

        "session.idle" -> ChatReduction(current.copy(busy = false), reload = true)

        "session.status" -> when (data.obj("status")?.str("type")) {
            "busy", "retry" -> ChatReduction(current.copy(busy = true))
            "idle" -> ChatReduction(current.copy(busy = false))
            else -> null
        }

        "session.renamed" -> {
            val title = data.str("title").orEmpty()
            if (title.isBlank()) null else ChatReduction(current.copy(sessionTitle = title))
        }

        "session.deleted" -> ChatReduction(
            current.copy(busy = false, error = "Esta sessão foi excluída no servidor."),
        )

        "permission.asked" -> {
            val prompt = parsePermission(data) ?: return null
            if (current.permissions.any { it.id == prompt.id }) {
                ChatReduction(current)
            } else {
                ChatReduction(current.copy(permissions = current.permissions + prompt))
            }
        }

        "permission.replied" -> {
            val requestID = data.str("requestID") ?: return null
            ChatReduction(
                current.copy(permissions = current.permissions.filterNot { it.id == requestID }),
            )
        }

        else -> null
    }
}

// --- message mutations ------------------------------------------------------

private fun ChatContent.ensureAssistant(
    messageID: String,
    created: Long,
    transform: (List<MessagePart>) -> List<MessagePart>,
): ChatContent {
    val messages = messages.toMutableList()
    val index = messages.indexOfFirst { it.id == messageID }
    if (index >= 0) {
        val message = messages[index]
        messages[index] = message.copy(parts = transform(message.parts))
    } else {
        messages += ChatMessage(
            id = messageID,
            role = MessageRole.ASSISTANT,
            created = created,
            parts = transform(emptyList()),
        )
    }
    return copy(messages = messages)
}

private fun ChatContent.upsertTool(
    messageID: String,
    toolID: String,
    created: Long,
    transform: (MessagePart.Tool?) -> MessagePart.Tool,
): ChatContent = ensureAssistant(messageID, created) { parts ->
    val index = parts.indexOfLast { it is MessagePart.Tool && it.id == toolID }
    if (index >= 0) {
        parts.toMutableList().also { it[index] = transform(it[index] as MessagePart.Tool) }
    } else {
        parts + transform(null)
    }
}

private fun ChatContent.appendText(
    messageID: String,
    ordinal: Int,
    delta: String,
    created: Long,
): ChatContent {
    if (delta.isEmpty()) return this
    return ensureAssistant(messageID, created) { parts ->
        val index = parts.indexOfLast { it is MessagePart.Text && it.ordinal == ordinal }
        if (index >= 0) {
            val part = parts[index] as MessagePart.Text
            parts.toMutableList().also { it[index] = part.copy(text = part.text + delta) }
        } else {
            parts + MessagePart.Text(delta, ordinal)
        }
    }
}

private fun ChatContent.setText(
    messageID: String,
    ordinal: Int,
    text: String,
    created: Long,
): ChatContent = ensureAssistant(messageID, created) { parts ->
    val index = parts.indexOfLast { it is MessagePart.Text && it.ordinal == ordinal }
    if (index >= 0) {
        parts.toMutableList().also { it[index] = MessagePart.Text(text, ordinal) }
    } else {
        parts + MessagePart.Text(text, ordinal)
    }
}

private fun ChatContent.appendReasoning(
    messageID: String,
    ordinal: Int,
    delta: String,
    created: Long,
): ChatContent {
    if (delta.isEmpty()) return this
    return ensureAssistant(messageID, created) { parts ->
        val index = parts.indexOfLast { it is MessagePart.Reasoning && it.ordinal == ordinal }
        if (index >= 0) {
            val part = parts[index] as MessagePart.Reasoning
            parts.toMutableList().also { it[index] = part.copy(text = part.text + delta) }
        } else {
            parts + MessagePart.Reasoning(delta, ordinal)
        }
    }
}

private fun ChatContent.setReasoning(
    messageID: String,
    ordinal: Int,
    text: String,
    created: Long,
): ChatContent = ensureAssistant(messageID, created) { parts ->
    val index = parts.indexOfLast { it is MessagePart.Reasoning && it.ordinal == ordinal }
    if (index >= 0) {
        parts.toMutableList().also { it[index] = MessagePart.Reasoning(text, ordinal) }
    } else {
        parts + MessagePart.Reasoning(text, ordinal)
    }
}
