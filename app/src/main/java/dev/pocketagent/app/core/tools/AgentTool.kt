package dev.pocketagent.app.core.tools

import dev.pocketagent.app.data.AgentConfig
import dev.pocketagent.app.data.llm.LlmToolSpec
import dev.pocketagent.app.data.store.MemoryStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient

enum class RiskLevel { LOW, WRITE, EXEC, DEVICE }

class ToolException(message: String) : Exception(message)

data class ToolContext(
    val sessionId: String,
    val callId: String,
    val workspace: Workspace,
    val memory: MemoryStore,
    val httpClient: OkHttpClient,
    val json: Json,
)

fun interface ToolContextFactory {
    suspend fun create(sessionId: String, callId: String, config: AgentConfig): ToolContext
}

/**
 * A tool the agent can call. New capability modules (e.g. `code_runtime`,
 * `device_control`) just implement [ToolModule] and register with [ToolRegistry].
 */
interface AgentTool {
    val name: String
    val description: String
    val jsonSchema: JsonObject
    val riskLevel: RiskLevel
    suspend fun execute(args: JsonObject, context: ToolContext): String
}

interface ToolModule {
    fun tools(): List<AgentTool>
}

class ToolRegistry(initial: List<AgentTool> = emptyList()) {

    private val tools = LinkedHashMap<String, AgentTool>()

    init {
        initial.forEach(::register)
    }

    fun register(tool: AgentTool) {
        require(NAME_PATTERN.matches(tool.name)) { "Nome de ferramenta inválido: ${tool.name}" }
        require(tools.put(tool.name, tool) == null) { "Ferramenta duplicada: ${tool.name}" }
    }

    fun register(module: ToolModule) {
        module.tools().forEach(::register)
    }

    fun get(name: String): AgentTool? = tools[name]

    fun all(): List<AgentTool> = tools.values.toList()

    fun names(): Set<String> = tools.keys.toSet()

    fun specs(): List<LlmToolSpec> = tools.values.map {
        LlmToolSpec(name = it.name, description = it.description, parameters = it.jsonSchema)
    }

    private companion object {
        val NAME_PATTERN = Regex("^[a-zA-Z_][a-zA-Z0-9_]*$")
    }
}

// --- argument parsing -------------------------------------------------------

fun JsonObject.requireString(key: String): String {
    val element = this[key]
    if (element == null || element is JsonNull) {
        throw ToolException("Parâmetro obrigatório ausente: $key")
    }
    val primitive = element as? JsonPrimitive
        ?: throw ToolException("Parâmetro '$key' deve ser texto")
    if (primitive is JsonNull) throw ToolException("Parâmetro obrigatório ausente: $key")
    return primitive.content
}

fun JsonObject.optionalString(key: String): String? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    val primitive = element as? JsonPrimitive
        ?: throw ToolException("Parâmetro '$key' deve ser texto")
    return if (primitive is JsonNull) null else primitive.content
}

fun JsonObject.optionalInt(key: String): Int? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    val primitive = element as? JsonPrimitive
        ?: throw ToolException("Parâmetro '$key' deve ser um número inteiro")
    val content = primitive.content
    return content.toIntOrNull()
        ?: content.toDoubleOrNull()?.toInt()
        ?: throw ToolException("Parâmetro '$key' deve ser um número inteiro")
}

fun JsonObject.optionalBoolean(key: String): Boolean? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    val primitive = element as? JsonPrimitive
        ?: throw ToolException("Parâmetro '$key' deve ser booleano")
    return when (primitive.content.lowercase()) {
        "true" -> true
        "false" -> false
        else -> throw ToolException("Parâmetro '$key' deve ser booleano (true/false)")
    }
}

fun JsonObject.optionalObject(key: String): JsonObject? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    return element as? JsonObject ?: throw ToolException("Parâmetro '$key' deve ser um objeto JSON")
}

// --- schema builders --------------------------------------------------------

fun objectSchema(
    properties: Map<String, JsonObject>,
    required: List<String> = emptyList(),
): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        properties.forEach { (key, value) -> put(key, value) }
    }
    if (required.isNotEmpty()) {
        put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
    }
    put("additionalProperties", false)
}

fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

fun booleanProp(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}

fun integerProp(description: String, minimum: Int? = null, maximum: Int? = null): JsonObject =
    buildJsonObject {
        put("type", "integer")
        put("description", description)
        if (minimum != null) put("minimum", minimum)
        if (maximum != null) put("maximum", maximum)
    }

fun enumProp(description: String, values: List<String>): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
    put("enum", JsonArray(values.map { JsonPrimitive(it) }))
}

fun objectProp(description: String, additionalProperties: JsonElement? = null): JsonObject =
    buildJsonObject {
        put("type", "object")
        put("description", description)
        if (additionalProperties != null) put("additionalProperties", additionalProperties)
    }
