package dev.pocketagent.app.core.tools

import dev.pocketagent.app.core.InMemoryMemoryStore
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FsToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val memory = InMemoryMemoryStore()
    private val tools = FsTools.all().associateBy { it.name }

    private fun harness(): Pair<File, ToolContext> {
        val root = tempFolder.newFolder()
        val context = ToolContext(
            sessionId = "session-1",
            callId = "call-1",
            workspace = LocalWorkspace(root),
            memory = memory,
            httpClient = OkHttpClient(),
            json = json,
        )
        return root to context
    }

    private fun args(vararg pairs: Pair<String, Any>): JsonObject = buildJsonObject {
        pairs.forEach { (key, value) ->
            when (value) {
                is String -> put(key, value)
                is Boolean -> put(key, value)
                is Int -> put(key, value)
                else -> put(key, value.toString())
            }
        }
    }

    private suspend fun fails(context: ToolContext, name: String, arguments: JsonObject): ToolException {
        val result = runCatching { tools.getValue(name).execute(arguments, context) }
        val error = result.exceptionOrNull()
        assertTrue("Esperava ToolException, veio $error", error is ToolException)
        return error as ToolException
    }

    @Test
    fun `write read and list nested files with paging`() = runTest {
        val (root, ctx) = harness()
        val write = tools.getValue("fs_write").execute(
            args("path" to "src/nota.txt", "content" to "linha 1\nlinha 2\nlinha 3"),
            ctx,
        )
        assertTrue(write.contains("src/nota.txt"))
        assertEquals("linha 1\nlinha 2\nlinha 3", File(root, "src/nota.txt").readText())

        val read = tools.getValue("fs_read").execute(
            args("path" to "src/nota.txt", "offset" to 2, "limit" to 1),
            ctx,
        )
        assertTrue(read.contains("[linhas 2-2 de 3]"))
        assertTrue(read.contains("linha 2"))
        assertFalse(read.contains("linha 3"))

        val subList = tools.getValue("fs_list").execute(args("path" to "src"), ctx)
        assertTrue(subList.contains("file src/nota.txt"))
        val rootList = tools.getValue("fs_list").execute(JsonObject(emptyMap()), ctx)
        assertTrue(rootList.contains("dir  src/"))
    }

    @Test
    fun `append adds to the end of the file`() = runTest {
        val (root, ctx) = harness()
        tools.getValue("fs_write").execute(args("path" to "log.txt", "content" to "a"), ctx)
        tools.getValue("fs_write").execute(
            args("path" to "log.txt", "content" to "b", "append" to true),
            ctx,
        )
        assertEquals("ab", File(root, "log.txt").readText())
    }

    @Test
    fun `edit replaces unique text and rejects ambiguous matches`() = runTest {
        val (root, ctx) = harness()
        tools.getValue("fs_write").execute(args("path" to "a.txt", "content" to "um dois um"), ctx)

        val ambiguous = fails(ctx, "fs_edit", args("path" to "a.txt", "old_text" to "um", "new_text" to "X"))
        assertTrue(ambiguous.message.orEmpty().contains("2 vezes"))
        assertEquals("um dois um", File(root, "a.txt").readText())

        tools.getValue("fs_edit").execute(
            args("path" to "a.txt", "old_text" to "um", "new_text" to "X", "replace_all" to true),
            ctx,
        )
        assertEquals("X dois X", File(root, "a.txt").readText())

        tools.getValue("fs_edit").execute(
            args("path" to "a.txt", "old_text" to "dois", "new_text" to "três"),
            ctx,
        )
        assertEquals("X três X", File(root, "a.txt").readText())

        val missing = fails(ctx, "fs_edit", args("path" to "a.txt", "old_text" to "sumiu", "new_text" to "y"))
        assertTrue(missing.message.orEmpty().contains("não encontrado"))
    }

    @Test
    fun `search walks the tree and skips ignored directories`() = runTest {
        val (_, ctx) = harness()
        tools.getValue("fs_write").execute(
            args("path" to "a/b/arquivo.txt", "content" to "primeira\nagulha aqui\núltima"),
            ctx,
        )
        tools.getValue("fs_write").execute(
            args("path" to "node_modules/lib.txt", "content" to "agulha ignorada"),
            ctx,
        )

        val result = tools.getValue("fs_search").execute(args("pattern" to "agulha"), ctx)
        assertTrue(result.contains("a/b/arquivo.txt:2:"))
        assertFalse(result.contains("ignorada"))

        val none = tools.getValue("fs_search").execute(args("pattern" to "inexistente"), ctx)
        assertEquals("Nenhuma ocorrência encontrada.", none)

        fails(ctx, "fs_search", args("pattern" to "("))
    }

    @Test
    fun `delete removes files and requires recursive for non-empty directories`() = runTest {
        val (root, ctx) = harness()
        tools.getValue("fs_write").execute(args("path" to "dir/sub/f.txt", "content" to "x"), ctx)

        fails(ctx, "fs_delete", args("path" to "dir"))
        assertTrue(File(root, "dir").isDirectory)

        tools.getValue("fs_delete").execute(args("path" to "dir", "recursive" to true), ctx)
        assertFalse(File(root, "dir").exists())

        tools.getValue("fs_write").execute(args("path" to "a.txt", "content" to "x"), ctx)
        tools.getValue("fs_delete").execute(args("path" to "a.txt"), ctx)
        assertFalse(File(root, "a.txt").exists())
    }

    @Test
    fun `paths outside the workspace are rejected`() = runTest {
        val (root, ctx) = harness()
        val outside = File(root.parentFile, "outside.txt").apply { writeText("segredo") }
        val escaped = "../${outside.name}"

        val attempts = listOf(
            "fs_read" to args("path" to escaped),
            "fs_write" to args("path" to escaped, "content" to "novo"),
            "fs_edit" to args("path" to escaped, "old_text" to "segredo", "new_text" to "x"),
            "fs_delete" to args("path" to escaped),
            "fs_list" to args("path" to ".."),
            "fs_search" to args("pattern" to "segredo", "path" to ".."),
            "fs_read" to args("path" to outside.absolutePath),
            "fs_write" to args("path" to "/tmp/pocketagent-escape.txt", "content" to "x"),
        )
        attempts.forEach { (name, arguments) ->
            val error = fails(ctx, name, arguments)
            val message = error.message.orEmpty()
            assertTrue(
                "Erro inesperado em $name: $message",
                message.contains("fora da pasta") || message.contains("relativo"),
            )
        }
        assertEquals("segredo", outside.readText())
        assertFalse(File("/tmp/pocketagent-escape.txt").exists())
    }

    @Test
    fun `reading a missing file fails with a clear tool error`() = runTest {
        val (_, ctx) = harness()
        val error = fails(ctx, "fs_read", args("path" to "sumiu.txt"))
        assertTrue(error.message.orEmpty().contains("não encontrado"))
    }
}
