package dev.pocketagent.app

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

internal data class TestHttpRequest(
    val method: String,
    val path: String,
    private val headers: Map<String, String>,
    val body: String,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

internal data class TestHttpResponse(
    val status: Int,
    val body: String,
    val contentType: String = "application/json; charset=utf-8",
)

/**
 * Minimal loopback HTTP/1.1 server for JVM unit tests. `com.sun.net.httpserver`
 * is not on Android's unit-test compile classpath, so tests use this instead.
 */
internal class TestHttpServer(
    private val handler: (TestHttpRequest) -> TestHttpResponse,
) : AutoCloseable {

    private val server: ServerSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    init {
        thread(start = true, isDaemon = true, name = "test-http-server") {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                runCatching { socket.use { client -> handle(client) } }
            }
        }
    }

    val port: Int get() = server.localPort
    val baseUrl: String get() = "http://127.0.0.1:$port"

    private fun handle(socket: Socket) {
        socket.soTimeout = 5_000
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(" ", limit = 3)
        if (parts.size < 2) return

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator > 0) {
                val name = line.substring(0, separator).trim().lowercase()
                val value = line.substring(separator + 1).trim()
                headers[name] = value
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyBytes = ByteArray(contentLength.coerceAtLeast(0))
        var offset = 0
        while (offset < bodyBytes.size) {
            val read = input.read(bodyBytes, offset, bodyBytes.size - offset)
            if (read < 0) break
            offset += read
        }

        val request = TestHttpRequest(
            method = parts[0].uppercase(),
            path = parts[1],
            headers = headers,
            body = String(bodyBytes, 0, offset, Charsets.UTF_8),
        )
        val response = runCatching { handler(request) }
            .getOrElse { error -> TestHttpResponse(500, error.message ?: "handler error", "text/plain") }
        val responseBody = response.body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(response.status).append(' ')
            append(reasonPhrase(response.status)).append("\r\n")
            append("Content-Type: ").append(response.contentType).append("\r\n")
            append("Content-Length: ").append(responseBody.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)

        val output = socket.getOutputStream()
        output.write(head)
        output.write(responseBody)
        output.flush()
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0) {
                return if (buffer.size() == 0) null else buffer.toString(Charsets.UTF_8.name())
            }
            if (byte == '\n'.code) return buffer.toString(Charsets.UTF_8.name()).trimEnd('\r')
            buffer.write(byte)
        }
    }

    private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"
        401 -> "Unauthorized"
        500 -> "Internal Server Error"
        else -> "Status"
    }

    override fun close() {
        runCatching { server.close() }
    }
}
