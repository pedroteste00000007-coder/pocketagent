package dev.pocketagent.app.core.tools

import kotlinx.serialization.json.JsonObject

/** Filesystem tools restricted to the configured workspace. */
object FsTools {
    fun all(): List<AgentTool> = listOf(
        FsListTool(),
        FsReadTool(),
        FsWriteTool(),
        FsEditTool(),
        FsSearchTool(),
        FsDeleteTool(),
    )
}

class FsListTool : AgentTool {
    override val name = "fs_list"
    override val description =
        "Lista arquivos e pastas de uma pasta da área de trabalho. Retorna tipo, caminho e tamanho."
    override val riskLevel = RiskLevel.LOW
    override val jsonSchema = objectSchema(
        properties = mapOf(
            "path" to stringProp("Pasta relativa à raiz da área de trabalho. Vazio ou '.' para a raiz."),
        ),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val path = args.optionalString("path").orEmpty()
        val entries = context.workspace.list(path)
        if (entries.isEmpty()) return "(vazio)"
        return entries.joinToString("\n") { entry ->
            if (entry.isDirectory) {
                "dir  ${entry.path}/"
            } else {
                "file ${entry.path} (${entry.size} bytes)"
            }
        }
    }
}

class FsReadTool : AgentTool {
    override val name = "fs_read"
    override val description =
        "Lê um arquivo de texto da área de trabalho. Use offset e limit para paginar arquivos longos."
    override val riskLevel = RiskLevel.LOW
    override val jsonSchema = objectSchema(
        properties = mapOf(
            "path" to stringProp("Caminho relativo do arquivo."),
            "offset" to integerProp("Linha inicial (1-based). Padrão 1.", minimum = 1),
            "limit" to integerProp("Máximo de linhas retornadas. Padrão $DEFAULT_LINES, máximo $MAX_LINES.", minimum = 1, maximum = MAX_LINES),
        ),
        required = listOf("path"),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val path = args.requireString("path")
        val content = context.workspace.read(path)
        if (content.isEmpty()) return "(arquivo vazio)"
        val offset = (args.optionalInt("offset") ?: 1).coerceAtLeast(1)
        val limit = (args.optionalInt("limit") ?: DEFAULT_LINES).coerceIn(1, MAX_LINES)
        val lines = content.split("\n")
        val start = (offset - 1).coerceAtMost(lines.size)
        val end = (start + limit).coerceAtMost(lines.size)
        val body = lines.subList(start, end).joinToString("\n")
        val clipped = if (body.length > MAX_CHARS) body.take(MAX_CHARS) + "\n… [truncado]" else body
        return if (start > 0 || end < lines.size) {
            "[linhas ${start + 1}-$end de ${lines.size}]\n$clipped"
        } else {
            clipped
        }
    }

    private companion object {
        const val DEFAULT_LINES = 400
        const val MAX_LINES = 2_000
        const val MAX_CHARS = 20_000
    }
}

class FsWriteTool : AgentTool {
    override val name = "fs_write"
    override val description =
        "Cria ou sobrescreve um arquivo de texto na área de trabalho. Use append=true para anexar ao final."
    override val riskLevel = RiskLevel.WRITE
    override val jsonSchema = objectSchema(
        properties = mapOf(
            "path" to stringProp("Caminho relativo do arquivo."),
            "content" to stringProp("Conteúdo completo a escrever."),
            "append" to booleanProp("Se true, anexa ao conteúdo existente em vez de sobrescrever."),
        ),
        required = listOf("path", "content"),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val path = args.requireString("path")
        val content = args.requireString("content")
        val append = args.optionalBoolean("append") ?: false
        context.workspace.write(path, content, append)
        val bytes = content.toByteArray(Charsets.UTF_8).size
        return if (append) {
            "Anexados $bytes bytes em $path"
        } else {
            "Escritos $bytes bytes em $path"
        }
    }
}

class FsEditTool : AgentTool {
    override val name = "fs_edit"
    override val description =
        "Edita um arquivo substituindo um trecho exato (old_text) por outro (new_text). " +
            "O trecho precisa ocorrer uma única vez, a menos que replace_all=true."
    override val riskLevel = RiskLevel.WRITE
    override val jsonSchema = objectSchema(
        properties = mapOf(
            "path" to stringProp("Caminho relativo do arquivo."),
            "old_text" to stringProp("Trecho exato existente a substituir (não vazio)."),
            "new_text" to stringProp("Texto de substituição (pode ser vazio para remover)."),
            "replace_all" to booleanProp("Se true, substitui todas as ocorrências. Padrão false."),
        ),
        required = listOf("path", "old_text", "new_text"),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val path = args.requireString("path")
        val oldText = args.requireString("old_text")
        val newText = args.requireString("new_text")
        val replaceAll = args.optionalBoolean("replace_all") ?: false
        if (oldText.isEmpty()) throw ToolException("old_text não pode ser vazio.")
        val content = context.workspace.read(path)
        val occurrences = countOccurrences(content, oldText)
        if (occurrences == 0) throw ToolException("Trecho não encontrado em $path.")
        if (occurrences > 1 && !replaceAll) {
            throw ToolException(
                "O trecho aparece $occurrences vezes em $path. Forneça um trecho único ou use replace_all=true.",
            )
        }
        val updated = if (replaceAll) {
            content.replace(oldText, newText)
        } else {
            content.replaceFirst(oldText, newText)
        }
        context.workspace.write(path, updated)
        return "Substituída(s) $occurrences ocorrência(s) em $path"
    }

    private fun countOccurrences(source: String, needle: String): Int {
        var count = 0
        var from = 0
        while (true) {
            val index = source.indexOf(needle, from)
            if (index < 0) break
            count++
            from = index + needle.length
        }
        return count
    }
}

class FsSearchTool : AgentTool {
    override val name = "fs_search"
    override val description =
        "Busca uma expressão regular recursivamente nos arquivos de texto da área de trabalho. " +
            "Retorna linhas no formato caminho:linha: texto."
    override val riskLevel = RiskLevel.LOW
    override val jsonSchema = objectSchema(
        properties = mapOf(
            "pattern" to stringProp("Expressão regular (sintaxe Kotlin/Java Regex)."),
            "path" to stringProp("Pasta inicial relativa à raiz. Vazio para a raiz."),
        ),
        required = listOf("pattern"),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val patternText = args.requireString("pattern")
        val regex = runCatching { Regex(patternText) }.getOrElse { error ->
            throw ToolException("Regex inválida: ${error.message}")
        }
        val startDir = joinRelativePath(normalizeRelativePath(args.optionalString("path").orEmpty()))
        val workspace = context.workspace
        val queue = ArrayDeque<String>()
        queue += startDir
        val matches = mutableListOf<String>()
        var filesScanned = 0
        var capped = false

        while (queue.isNotEmpty() && !capped) {
            val dir = queue.removeFirst()
            val entries = workspace.list(dir)
            for (entry in entries) {
                if (capped) break
                if (entry.isDirectory) {
                    val name = entry.path.substringAfterLast('/')
                    if (name in SKIP_DIRS) continue
                    if (entry.path.count { it == '/' } > MAX_DEPTH) continue
                    queue += entry.path
                    continue
                }
                if (filesScanned >= MAX_FILES) {
                    capped = true
                    break
                }
                filesScanned++
                if (entry.size > MAX_FILE_BYTES) continue
                val text = runCatching { workspace.read(entry.path) }.getOrNull() ?: continue
                if (text.length > MAX_FILE_CHARS || text.indexOf('\u0000') >= 0) continue
                var lineNumber = 0
                for (line in text.lineSequence()) {
                    lineNumber++
                    if (!regex.containsMatchIn(line)) continue
                    matches += "${entry.path}:$lineNumber: ${line.trim().take(MAX_LINE_CHARS)}"
                    if (matches.size >= MAX_MATCHES) {
                        capped = true
                        break
                    }
                }
            }
        }

        if (matches.isEmpty()) return "Nenhuma ocorrência encontrada."
        val body = matches.joinToString("\n")
        return if (capped) "$body\n… limite de $MAX_MATCHES resultados ou $MAX_FILES arquivos atingido." else body
    }

    private companion object {
        val SKIP_DIRS = setOf(".git", "node_modules", "build", ".gradle", ".idea", "dist", "__pycache__")
        const val MAX_FILES = 500
        const val MAX_MATCHES = 200
        const val MAX_DEPTH = 8
        const val MAX_FILE_BYTES = 400_000L
        const val MAX_FILE_CHARS = 200_000
        const val MAX_LINE_CHARS = 300
    }
}

class FsDeleteTool : AgentTool {
    override val name = "fs_delete"
    override val description =
        "Apaga um arquivo ou pasta da área de trabalho. Pastas não vazias exigem recursive=true."
    override val riskLevel = RiskLevel.WRITE
    override val jsonSchema = objectSchema(
        properties = mapOf(
            "path" to stringProp("Caminho relativo do arquivo ou pasta."),
            "recursive" to booleanProp("Se true, apaga pastas e todo o conteúdo delas."),
        ),
        required = listOf("path"),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val path = args.requireString("path")
        val recursive = args.optionalBoolean("recursive") ?: false
        context.workspace.delete(path, recursive)
        return "Removido: $path"
    }
}
