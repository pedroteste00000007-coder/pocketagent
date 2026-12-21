package dev.pocketagent.app.core.tools

import kotlinx.serialization.json.JsonObject

/** Persistent agent memory backed by the memory store (Room in production). */
object MemoryTools {
    fun all(): List<AgentTool> = listOf(MemorySaveTool(), MemoryListTool(), MemoryReadTool())
}

class MemorySaveTool : AgentTool {
    override val name = "memory_save"
    override val description =
        "Salva ou atualiza uma memória persistente do agente (nome curto + conteúdo). " +
            "Use para fatos, preferências e decisões que devem sobreviver entre sessões."
    override val riskLevel = RiskLevel.WRITE
    override val jsonSchema = objectSchema(
        properties = mapOf(
            "name" to stringProp("Nome curto e único da memória (até 80 caracteres)."),
            "content" to stringProp("Conteúdo completo da memória."),
        ),
        required = listOf("name", "content"),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val name = args.requireString("name").trim()
        if (name.isEmpty() || name.length > MAX_NAME) {
            throw ToolException("Nome de memória inválido: use de 1 a $MAX_NAME caracteres.")
        }
        val content = args.requireString("content")
        if (content.isBlank()) throw ToolException("Conteúdo da memória não pode ser vazio.")
        context.memory.save(name, content)
        return "Memória salva: $name (${content.length} caracteres)"
    }

    private companion object {
        const val MAX_NAME = 80
    }
}

class MemoryListTool : AgentTool {
    override val name = "memory_list"
    override val description = "Lista as memórias persistentes salvas pelo agente, com um resumo de cada uma."
    override val riskLevel = RiskLevel.LOW
    override val jsonSchema = objectSchema(properties = emptyMap())

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val memories = context.memory.list()
        if (memories.isEmpty()) return "(nenhuma memória salva)"
        return memories.joinToString("\n") { memory ->
            val preview = memory.content.replace(Regex("\\s+"), " ").trim().take(100)
            "- ${memory.name} (${memory.content.length} caracteres): $preview"
        }
    }
}

class MemoryReadTool : AgentTool {
    override val name = "memory_read"
    override val description = "Lê o conteúdo completo de uma memória persistente pelo nome."
    override val riskLevel = RiskLevel.LOW
    override val jsonSchema = objectSchema(
        properties = mapOf("name" to stringProp("Nome da memória.")),
        required = listOf("name"),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val name = args.requireString("name").trim()
        val memory = context.memory.get(name) ?: throw ToolException("Memória não encontrada: $name")
        return memory.content
    }
}
