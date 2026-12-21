package dev.pocketagent.app.data.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.longOrNull

const val DEFAULT_BASE_URL = "http://127.0.0.1:4096"

data class ServerConfig(
    val baseUrl: String = "",
    val token: String = "",
) {
    val normalizedBaseUrl: String
        get() {
            var value = baseUrl.trim()
            if (value.isEmpty()) return ""
            if (!value.startsWith("http://", true) && !value.startsWith("https://", true)) {
                value = "http://$value"
            }
            return value.trimEnd('/')
        }

    val isConfigured: Boolean get() = normalizedBaseUrl.isNotBlank()
}

data class ServerInfo(
    val version: String,
    val pid: Long,
    val urls: List<String>,
)

data class SessionSummary(
    val id: String,
    val title: String,
    val created: Long,
    val updated: Long,
    val directory: String?,
    val busy: Boolean,
)

enum class ToolStatus { STREAMING, RUNNING, COMPLETED, ERROR }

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

enum class MessageRole { USER, ASSISTANT, SYSTEM, OTHER }

data class ChatMessage(
    val id: String,
    val role: MessageRole,
    val created: Long,
    val parts: List<MessagePart>,
    val error: String? = null,
) {
    val plainText: String
        get() = parts.filterIsInstance<MessagePart.Text>().joinToString("\n\n") { it.text }
}

data class PermissionPrompt(
    val id: String,
    val sessionID: String,
    val action: String,
    val resources: List<String>,
    val message: String?,
)

data class V2Event(
    val id: String,
    val created: Long,
    val type: String,
    val data: JsonObject,
)

// --- JSON helpers -----------------------------------------------------------

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

internal fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.let { primitive ->
        if (primitive is JsonNull) null else primitive.contentOrNull?.toBooleanStrictOrNull()
    }

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

private val prettyJson = Json { prettyPrint = true }

internal fun stringify(element: JsonElement?): String = when (element) {
    null, is JsonNull -> ""
    is JsonPrimitive -> element.contentOrNull.orEmpty()
    else -> runCatching { prettyJson.encodeToString(JsonElement.serializer(), element) }
        .getOrDefault(element.toString())
}

internal fun contentToText(element: JsonElement?): String? {
    val array = element as? JsonArray ?: return null
    val text = array.mapNotNull { item ->
        when (val part = item as? JsonObject) {
            null -> null
            else -> when (part.str("type")) {
                "text" -> part.str("text")
                "file" -> part.str("uri")?.let { "[arquivo] $it" }
                else -> null
            }
        }
    }.joinToString("\n")
    return text.ifBlank { null }
}

// --- Parsers ----------------------------------------------------------------

fun parseServerInfo(root: JsonObject): ServerInfo {
    val node = root.obj("data") ?: root
    return ServerInfo(
        version = node.str("version").orEmpty(),
        pid = node.long("pid") ?: 0L,
        urls = (node["urls"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty(),
    )
}

fun parseSession(node: JsonObject): SessionSummary? {
    val id = node.str("id") ?: return null
    val time = node.obj("time")
    val created = time?.long("created") ?: 0L
    val updated = time?.long("updated") ?: created
    val busyAt = time?.long("busy")
    val idleAt = time?.long("idle")
    val busy = busyAt != null && (idleAt == null || busyAt > idleAt)
    return SessionSummary(
        id = id,
        title = node.str("title").orEmpty(),
        created = created,
        updated = updated,
        directory = node.obj("location")?.str("directory"),
        busy = busy,
    )
}

fun parseSessions(root: JsonObject): List<SessionSummary> {
    val array = root.arr("data") ?: return emptyList()
    return array.mapNotNull { (it as? JsonObject)?.let(::parseSession) }
}

fun parseMessage(node: JsonObject): ChatMessage? {
    val id = node.str("id") ?: return null
    val type = node.str("type") ?: return null
    val created = node.obj("time")?.long("created") ?: 0L
    return when (type) {
        "user" -> ChatMessage(
            id = id,
            role = MessageRole.USER,
            created = created,
            parts = listOf(MessagePart.Text(node.str("text").orEmpty())),
        )
        "assistant" -> ChatMessage(
            id = id,
            role = MessageRole.ASSISTANT,
            created = created,
            parts = parseAssistantParts(node["content"] as? JsonArray),
            error = node.obj("error")?.str("message"),
        )
        "system", "synthetic" -> ChatMessage(
            id = id,
            role = MessageRole.SYSTEM,
            created = created,
            parts = listOf(MessagePart.Text(node.str("text").orEmpty())),
        )
        else -> null
    }
}

/**
 * SSE deltas address parts by a per-type ordinal, so the REST snapshot has to
 * assign the same ordinals. Otherwise a reload gives every text part ordinal 0
 * and the next delta lands in the first part.
 */
private fun parseAssistantParts(content: JsonArray?): List<MessagePart> {
    if (content == null) return emptyList()
    val parts = mutableListOf<MessagePart>()
    var textOrdinal = 0
    var reasoningOrdinal = 0
    content.forEach { element ->
        when (val part = parseAssistantPart(element)) {
            null -> Unit
            is MessagePart.Text -> parts += part.copy(ordinal = textOrdinal++)
            is MessagePart.Reasoning -> parts += part.copy(ordinal = reasoningOrdinal++)
            is MessagePart.Tool -> parts += part
        }
    }
    return parts
}

private fun parseAssistantPart(element: JsonElement): MessagePart? {
    val part = element as? JsonObject ?: return null
    return when (part.str("type")) {
        "text" -> MessagePart.Text(part.str("text").orEmpty())
        "reasoning" -> MessagePart.Reasoning(part.str("text").orEmpty())
        "tool" -> {
            val state = part.obj("state")
            val status = when (state?.str("status")) {
                "streaming" -> ToolStatus.STREAMING
                "running" -> ToolStatus.RUNNING
                "completed" -> ToolStatus.COMPLETED
                "error" -> ToolStatus.ERROR
                else -> ToolStatus.RUNNING
            }
            MessagePart.Tool(
                id = part.str("id").orEmpty(),
                name = part.str("name").orEmpty(),
                status = status,
                input = stringify(state?.get("input")),
                output = contentToText(state?.get("content")),
                error = state?.obj("error")?.str("message"),
            )
        }
        else -> null
    }
}

fun parseMessages(root: JsonObject): List<ChatMessage> {
    val array = root.arr("data") ?: return emptyList()
    return array.mapNotNull { (it as? JsonObject)?.let(::parseMessage) }
}

fun parsePermission(node: JsonObject): PermissionPrompt? {
    val id = node.str("id") ?: return null
    return PermissionPrompt(
        id = id,
        sessionID = node.str("sessionID").orEmpty(),
        action = node.str("action").orEmpty(),
        resources = (node["resources"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty(),
        message = node.str("message"),
    )
}

fun parsePermissions(root: JsonObject): List<PermissionPrompt> {
    val array = root.arr("data") ?: return emptyList()
    return array.mapNotNull { (it as? JsonObject)?.let(::parsePermission) }
}

fun parseEvent(raw: String, json: Json): V2Event? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val element = runCatching {
        if (trimmed.startsWith("\"")) {
            val inner = json.decodeFromString<String>(trimmed)
            json.parseToJsonElement(inner)
        } else {
            json.parseToJsonElement(trimmed)
        }
    }.getOrNull() ?: return null
    val node = element as? JsonObject ?: return null
    val type = node.str("type") ?: return null
    return V2Event(
        id = node.str("id").orEmpty(),
        created = node.long("created") ?: 0L,
        type = type,
        data = node.obj("data") ?: JsonObject(emptyMap()),
    )
}
