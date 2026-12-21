package dev.pocketagent.app.core.tools

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import dev.pocketagent.app.data.AgentConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val MAX_WORKSPACE_READ_BYTES: Int = 2 * 1024 * 1024

data class WorkspaceEntry(
    val path: String,
    val isDirectory: Boolean,
    val size: Long = 0L,
)

interface Workspace {
    suspend fun list(path: String): List<WorkspaceEntry>
    suspend fun read(path: String): String
    suspend fun write(path: String, content: String, append: Boolean = false)
    suspend fun delete(path: String, recursive: Boolean = false)
    suspend fun exists(path: String): Boolean
    suspend fun isDirectory(path: String): Boolean
}

interface WorkspaceProvider {
    suspend fun workspace(config: AgentConfig): Workspace
}

/** Splits a workspace-relative path, rejecting absolute paths and any `..` segment. */
internal fun normalizeRelativePath(path: String): List<String> {
    val trimmed = path.trim()
    if (trimmed.isEmpty() || trimmed == "." || trimmed == "/") return emptyList()
    if (trimmed.startsWith("/") || trimmed.startsWith("\\")) {
        throw ToolException("Use um caminho relativo à pasta de trabalho: $path")
    }
    val result = mutableListOf<String>()
    for (segment in trimmed.split('/', '\\')) {
        when (segment) {
            "", "." -> Unit
            ".." -> throw ToolException("Caminho fora da pasta de trabalho: $path")
            else -> result += segment
        }
    }
    return result
}

internal fun joinRelativePath(segments: List<String>): String = segments.joinToString("/")

class LocalWorkspace(root: File) : Workspace {

    private val canonicalRoot: File = root.canonicalFile.also { it.mkdirs() }

    private fun resolve(path: String): File {
        val target = normalizeRelativePath(path).fold(canonicalRoot) { acc, segment -> File(acc, segment) }
        val canonical = try {
            target.canonicalFile
        } catch (t: IOException) {
            throw ToolException("Caminho inválido: $path")
        }
        if (canonical != canonicalRoot && !canonical.startsWith(canonicalRoot)) {
            throw ToolException("Caminho fora da pasta de trabalho: $path")
        }
        return canonical
    }

    override suspend fun list(path: String): List<WorkspaceEntry> = withContext(Dispatchers.IO) {
        val dir = resolve(path)
        if (!dir.exists()) throw ToolException("Pasta não encontrada: ${path.ifBlank { "." }}")
        if (!dir.isDirectory) throw ToolException("Não é uma pasta: $path")
        val prefix = normalizeRelativePath(path)
        val children = dir.listFiles() ?: throw ToolException("Não foi possível listar a pasta: $path")
        children
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
            .map { file ->
                WorkspaceEntry(
                    path = joinRelativePath(prefix + file.name),
                    isDirectory = file.isDirectory,
                    size = if (file.isFile) file.length() else 0L,
                )
            }
    }

    override suspend fun read(path: String): String = withContext(Dispatchers.IO) {
        val file = resolve(path)
        if (!file.exists()) throw ToolException("Arquivo não encontrado: $path")
        if (file.isDirectory) throw ToolException("É uma pasta, não um arquivo: $path")
        if (file.length() > MAX_WORKSPACE_READ_BYTES) {
            throw ToolException("Arquivo grande demais (${file.length()} bytes). Limite: $MAX_WORKSPACE_READ_BYTES bytes.")
        }
        file.readText(Charsets.UTF_8)
    }

    override suspend fun write(path: String, content: String, append: Boolean) = withContext(Dispatchers.IO) {
        val segments = normalizeRelativePath(path)
        if (segments.isEmpty()) throw ToolException("Informe o caminho de um arquivo.")
        val file = resolve(path)
        if (file.isDirectory) throw ToolException("É uma pasta, não um arquivo: $path")
        file.parentFile?.mkdirs()
        if (append) file.appendText(content, Charsets.UTF_8) else file.writeText(content, Charsets.UTF_8)
        Unit
    }

    override suspend fun delete(path: String, recursive: Boolean) = withContext(Dispatchers.IO) {
        val target = resolve(path)
        if (target == canonicalRoot) throw ToolException("Não é possível apagar a pasta de trabalho.")
        if (!target.exists()) throw ToolException("Arquivo ou pasta não encontrado: $path")
        if (target.isDirectory) {
            val children = target.listFiles().orEmpty()
            if (children.isNotEmpty() && !recursive) {
                throw ToolException("A pasta não está vazia. Use recursive=true para apagar tudo.")
            }
            if (!deleteTree(target)) throw ToolException("Não foi possível apagar: $path")
        } else if (!target.delete()) {
            throw ToolException("Não foi possível apagar: $path")
        }
        Unit
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) { resolve(path).exists() }

    override suspend fun isDirectory(path: String): Boolean = withContext(Dispatchers.IO) { resolve(path).isDirectory }

    /** Never follows symlinks: a link is removed as a file, its target is untouched. */
    private fun deleteTree(file: File): Boolean {
        val isRealDirectory = file.isDirectory && !Files.isSymbolicLink(file.toPath())
        if (isRealDirectory) {
            file.listFiles()?.forEach { child -> if (!deleteTree(child)) return false }
        }
        return file.delete()
    }
}

class SafWorkspace(
    context: Context,
    treeUri: Uri,
) : Workspace {

    private val resolver = context.applicationContext.contentResolver
    private val root: DocumentFile = DocumentFile.fromTreeUri(context.applicationContext, treeUri)
        ?: throw ToolException("Pasta de trabalho inválida. Escolha novamente em Configurações.")

    init {
        if (!root.exists() || !root.isDirectory) {
            throw ToolException("Pasta de trabalho inacessível. Escolha novamente em Configurações.")
        }
    }

    private fun resolve(path: String): DocumentFile? {
        var current: DocumentFile = root
        for (segment in normalizeRelativePath(path)) {
            if (!current.isDirectory) return null
            current = current.findFile(segment) ?: return null
        }
        return current
    }

    private fun resolveOrThrow(path: String): DocumentFile =
        resolve(path) ?: throw ToolException("Arquivo ou pasta não encontrado: $path")

    private fun resolveDirectory(segments: List<String>, create: Boolean): DocumentFile {
        var current: DocumentFile = root
        for (segment in segments) {
            val existing = current.findFile(segment)
            current = when {
                existing != null -> {
                    if (!existing.isDirectory) throw ToolException("Não é uma pasta: $segment")
                    existing
                }

                create -> current.createDirectory(segment)
                    ?: throw ToolException("Não foi possível criar a pasta: $segment")

                else -> throw ToolException("Pasta não encontrada: $segment")
            }
        }
        return current
    }

    override suspend fun list(path: String): List<WorkspaceEntry> = withContext(Dispatchers.IO) {
        val dir = resolveOrThrow(path)
        if (!dir.isDirectory) throw ToolException("Não é uma pasta: $path")
        val prefix = normalizeRelativePath(path)
        dir.listFiles()
            .mapNotNull { child ->
                val name = child.name ?: return@mapNotNull null
                WorkspaceEntry(
                    path = joinRelativePath(prefix + name),
                    isDirectory = child.isDirectory,
                    size = if (child.isFile) child.length() else 0L,
                )
            }
            .sortedWith(compareBy<WorkspaceEntry>({ !it.isDirectory }, { it.path.lowercase() }))
    }

    override suspend fun read(path: String): String = withContext(Dispatchers.IO) {
        if (normalizeRelativePath(path).isEmpty()) throw ToolException("Informe o caminho de um arquivo.")
        val file = resolveOrThrow(path)
        if (file.isDirectory) throw ToolException("É uma pasta, não um arquivo: $path")
        val declared = file.length()
        if (declared > MAX_WORKSPACE_READ_BYTES) {
            throw ToolException("Arquivo grande demais ($declared bytes). Limite: $MAX_WORKSPACE_READ_BYTES bytes.")
        }
        val stream = resolver.openInputStream(file.uri)
            ?: throw ToolException("Não foi possível abrir o arquivo: $path")
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_WORKSPACE_READ_BYTES) {
                    throw ToolException("Arquivo grande demais. Limite: $MAX_WORKSPACE_READ_BYTES bytes.")
                }
                out.write(buffer, 0, read)
            }
            String(out.toByteArray(), Charsets.UTF_8)
        }
    }

    override suspend fun write(path: String, content: String, append: Boolean) = withContext(Dispatchers.IO) {
        val segments = normalizeRelativePath(path)
        if (segments.isEmpty()) throw ToolException("Informe o caminho de um arquivo.")
        val parent = resolveDirectory(segments.dropLast(1), create = true)
        val name = segments.last()
        val existing = parent.findFile(name)
        if (existing != null && existing.isDirectory) throw ToolException("É uma pasta, não um arquivo: $path")
        val previous = if (append && existing != null) read(path) else ""
        // Never hard-code text/plain: SAF providers append ".txt" to names whose
        // extension does not match the MIME, turning Main.kt into Main.kt.txt.
        val document = existing ?: parent.createFile(mimeTypeFor(name), name)
            ?: throw ToolException("Não foi possível criar o arquivo: $path")
        val stream = resolver.openOutputStream(document.uri, "wt")
            ?: throw ToolException("Não foi possível escrever o arquivo: $path")
        stream.use { output ->
            output.write((previous + content).toByteArray(Charsets.UTF_8))
        }
        Unit
    }

    private fun mimeTypeFor(name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: "application/octet-stream"
    }

    override suspend fun delete(path: String, recursive: Boolean) = withContext(Dispatchers.IO) {
        if (normalizeRelativePath(path).isEmpty()) {
            throw ToolException("Não é possível apagar a pasta de trabalho.")
        }
        val target = resolveOrThrow(path)
        if (target.isDirectory && !recursive && target.listFiles().isNotEmpty()) {
            throw ToolException("A pasta não está vazia. Use recursive=true para apagar tudo.")
        }
        if (!target.delete()) throw ToolException("Não foi possível apagar: $path")
        Unit
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) { resolve(path) != null }

    override suspend fun isDirectory(path: String): Boolean =
        withContext(Dispatchers.IO) { resolve(path)?.isDirectory == true }
}

/**
 * Uses the SAF tree chosen in Settings when present; otherwise an internal
 * `filesDir/workspace` directory that needs no permission.
 */
class AndroidWorkspaceProvider(
    context: Context,
    private val internalDir: File = File(context.applicationContext.filesDir, "workspace"),
) : WorkspaceProvider {

    private val appContext = context.applicationContext

    override suspend fun workspace(config: AgentConfig): Workspace = withContext(Dispatchers.IO) {
        val uri = config.workspaceUri.trim()
        if (uri.isEmpty()) {
            internalDir.mkdirs()
            LocalWorkspace(internalDir)
        } else {
            val parsed = Uri.parse(uri)
            if (parsed.scheme != "content") {
                throw ToolException("Pasta de trabalho inválida. Escolha novamente em Configurações.")
            }
            SafWorkspace(appContext, parsed)
        }
    }
}
