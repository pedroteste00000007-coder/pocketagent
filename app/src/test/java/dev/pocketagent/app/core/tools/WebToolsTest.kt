package dev.pocketagent.app.core.tools

import com.sun.net.httpserver.HttpServer
import dev.pocketagent.app.core.InMemoryMemoryStore
import java.io.File
import java.net.InetSocketAddress
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: HttpServer
    private var receivedContentType: String? = null
    private var receivedBody: String = ""
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val tool = HttpRequestTool()

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/echo") { exchange ->
            receivedContentType = exchange.requestHeaders.getFirst("Content-Type")
            receivedBody = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val response = "ok:$receivedBody".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    private fun context(): ToolContext = ToolContext(
        sessionId = "s",
        callId = "c",
        workspace = LocalWorkspace(tempFolder.newFolder()),
        memory = InMemoryMemoryStore(),
        httpClient = OkHttpClient(),
        json = json,
    )

    private fun url(): String = "http://127.0.0.1:${server.address.port}/echo"

    private fun args(headers: JsonObject?, body: String?): JsonObject = buildJsonObject {
        put("url", url())
        put("method", "POST")
        if (headers != null) put("headers", headers)
        if (body != null) put("body", body)
    }

    @Test
    fun `caller Content-Type is used for the request body`() = runTest {
        val headers = buildJsonObject {
            put("Content-Type", "text/plain; charset=utf-8")
            put("X-Test", "1")
        }

        val output = tool.execute(args(headers, "olá"), context())

        assertEquals("text/plain; charset=utf-8", receivedContentType)
        assertEquals("olá", receivedBody)
        assertTrue(output.startsWith("HTTP 200"))
        assertTrue(output.contains("ok:olá"))
    }

    @Test
    fun `Content-Type header is matched case-insensitively`() = runTest {
        val headers = buildJsonObject { put("content-type", "application/x-custom") }

        tool.execute(args(headers, "{\"a\":1}"), context())

        assertEquals("application/x-custom", receivedContentType)
        assertEquals("{\"a\":1}", receivedBody)
    }

    @Test
    fun `body defaults to JSON when no Content-Type is provided`() = runTest {
        val headers = buildJsonObject { put("X-Test", "1") }

        tool.execute(args(headers, "{}"), context())

        assertEquals("application/json; charset=utf-8", receivedContentType)
        assertEquals("{}", receivedBody)
    }

    @Test
    fun `invalid Content-Type fails before sending`() = runTest {
        val headers = buildJsonObject { put("Content-Type", "isto não é um mime") }

        val error = runCatching { tool.execute(args(headers, "x"), context()) }.exceptionOrNull()

        assertTrue("Esperava ToolException, veio $error", error is ToolException)
        assertTrue(error!!.message.orEmpty().contains("Content-Type"))
        assertEquals("", receivedBody)
    }
}
