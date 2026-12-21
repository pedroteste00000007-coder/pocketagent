package dev.pocketagent.app.core.tools

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource

object WebTools {
    fun all(): List<AgentTool> = listOf(WebFetchTool(), HttpRequestTool())
}

internal const val WEB_USER_AGENT = "Mozilla/5.0 (Linux; Android 14) PocketAgent/1.0"

private val JSON_BODY_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

class WebFetchTool : AgentTool {
    override val name = "web_fetch"
    override val description =
        "Baixa uma URL HTTP(S) e retorna o conteúdo como texto limpo: remove tags HTML, script e style. " +
            "O texto é truncado em max_chars."
    override val riskLevel = RiskLevel.LOW
    override val jsonSchema = objectSchema(
        properties = mapOf(
            "url" to stringProp("URL http:// ou https:// a buscar."),
            "max_chars" to integerProp(
                "Máximo de caracteres retornados. Padrão $DEFAULT_MAX_CHARS, máximo $MAX_CHARS.",
                minimum = 100,
                maximum = MAX_CHARS,
            ),
        ),
        required = listOf("url"),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val urlText = args.requireString("url").trim()
        val url = urlText.toHttpUrlOrNull() ?: throw ToolException("URL inválida: $urlText")
        if (url.scheme != "http" && url.scheme != "https") {
            throw ToolException("Apenas URLs http:// ou https:// são suportadas.")
        }
        val maxChars = (args.optionalInt("max_chars") ?: DEFAULT_MAX_CHARS).coerceIn(100, MAX_CHARS)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8")
            .get()
            .build()
        val result = runCatching {
            executeRequest(context.httpClient, request, MAX_BODY_BYTES)
        }.getOrElse { error ->
            throw ToolException("Falha ao buscar $urlText: ${error.message ?: error::class.java.simpleName}")
        }
        if (result.code !in 200..299) {
            throw ToolException("HTTP ${result.code} ao buscar $urlText")
        }
        val looksLikeHtml = result.contentType.contains("html", ignoreCase = true) ||
            result.text.trimStart().startsWith("<")
        val text = if (looksLikeHtml) htmlToText(result.text) else result.text.trim()
        val base = if (text.isBlank()) "(sem texto)" else text
        val clipped = if (base.length > maxChars) base.take(maxChars) + "\n… [truncado]" else base
        return if (result.truncated) "$clipped\n… [resposta truncada em $MAX_BODY_BYTES bytes]" else clipped
    }

    private companion object {
        const val DEFAULT_MAX_CHARS = 12_000
        const val MAX_CHARS = 50_000
        const val MAX_BODY_BYTES = 2_000_000L
    }
}

class HttpRequestTool : AgentTool {
    override val name = "http_request"
    override val description =
        "Faz uma requisição HTTP(S) arbitrária (GET, POST, PUT, PATCH, DELETE, HEAD) com headers e corpo opcionais. " +
            "Retorna status, Content-Type e corpo como texto (HTML vira texto limpo)."
    override val riskLevel = RiskLevel.WRITE
    override val jsonSchema = objectSchema(
        properties = mapOf(
            "url" to stringProp("URL http:// ou https://."),
            "method" to enumProp("Método HTTP. Padrão GET.", listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")),
            "headers" to objectProp("Headers HTTP como pares chave/valor string."),
            "body" to stringProp("Corpo da requisição (texto). Enviado como application/json se nenhum Content-Type for informado."),
            "timeout_seconds" to integerProp("Timeout total da chamada em segundos (1 a 60).", minimum = 1, maximum = 60),
        ),
        required = listOf("url"),
    )

    override suspend fun execute(args: JsonObject, context: ToolContext): String {
        val urlText = args.requireString("url").trim()
        val url = urlText.toHttpUrlOrNull() ?: throw ToolException("URL inválida: $urlText")
        if (url.scheme != "http" && url.scheme != "https") {
            throw ToolException("Apenas URLs http:// ou https:// são suportadas.")
        }
        val method = (args.optionalString("method") ?: "GET").trim().uppercase()
        if (method !in METHODS) throw ToolException("Método não suportado: $method")
        val headers = args.optionalObject("headers")
        val headerPairs = headers?.entries?.map { (key, value) ->
            val text = (value as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.contentOrNull
                ?: throw ToolException("Header '$key' deve ser uma string.")
            key to text
        }.orEmpty()
        val contentType = headerPairs
            .firstOrNull { (key, _) -> key.equals("Content-Type", ignoreCase = true) }
            ?.second
        val bodyMediaType = if (contentType != null) {
            contentType.toMediaTypeOrNull() ?: throw ToolException("Content-Type inválido: $contentType")
        } else {
            JSON_BODY_MEDIA_TYPE
        }
        val bodyText = args.optionalString("body")
        val timeout = args.optionalInt("timeout_seconds")?.coerceIn(1, 60)

        val requestBody = when {
            bodyText != null && method != "GET" && method != "HEAD" ->
                bodyText.toRequestBody(bodyMediaType)

            method == "POST" || method == "PUT" || method == "PATCH" ->
                ByteArray(0).toRequestBody(bodyMediaType)

            else -> null
        }
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_USER_AGENT)
            .method(method, requestBody)
        headerPairs.forEach { (key, value) ->
            // The body already carries the caller's Content-Type; re-adding it is harmless
            // but only needed when there is no body to describe.
            if (requestBody == null || !key.equals("Content-Type", ignoreCase = true)) {
                builder.header(key, value)
            }
        }
        val client = if (timeout != null) {
            context.httpClient.newBuilder().callTimeout(timeout.toLong(), TimeUnit.SECONDS).build()
        } else {
            context.httpClient
        }
        val result = runCatching {
            executeRequest(client, builder.build(), MAX_BODY_BYTES)
        }.getOrElse { error ->
            throw ToolException("Falha na requisição: ${error.message ?: error::class.java.simpleName}")
        }
        val isHtml = result.contentType.contains("html", ignoreCase = true)
        val text = if (isHtml) htmlToText(result.text) else result.text.trim()
        val clipped = if (text.length > MAX_RESPONSE_CHARS) {
            text.take(MAX_RESPONSE_CHARS) + "\n… [truncado]"
        } else {
            text
        }
        return buildString {
            append("HTTP ").append(result.code)
            if (result.contentType.isNotBlank()) append("\nContent-Type: ").append(result.contentType)
            append("\n\n")
            append(clipped.ifBlank { "(corpo vazio)" })
            if (result.truncated) append("\n… [resposta truncada em $MAX_BODY_BYTES bytes]")
        }
    }

    private companion object {
        val METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")
        const val MAX_RESPONSE_CHARS = 12_000
        const val MAX_BODY_BYTES = 1_000_000L
    }
}

// --- HTTP plumbing ----------------------------------------------------------

private data class HttpResult(
    val code: Int,
    val contentType: String,
    val text: String,
    val truncated: Boolean,
)

private suspend fun executeRequest(client: OkHttpClient, request: Request, maxBytes: Long): HttpResult {
    val call = client.newCall(request)
    return withContext(Dispatchers.IO) {
        call.await().use { response ->
            val body = response.body
            val (text, truncated) = if (body == null) {
                "" to false
            } else {
                val bounded = readBounded(body.source(), if (request.method == "HEAD") 0L else maxBytes)
                bounded.text to bounded.truncated
            }
            HttpResult(
                code = response.code,
                contentType = response.header("Content-Type").orEmpty(),
                text = text,
                truncated = truncated,
            )
        }
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isCancelled) return
            continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (continuation.isCancelled) {
                response.close()
                return
            }
            continuation.resume(response)
        }
    })
}

private data class BoundedText(val text: String, val truncated: Boolean)

private fun readBounded(source: BufferedSource, maxBytes: Long): BoundedText {
    if (maxBytes <= 0L) return BoundedText("", false)
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    val input = source.inputStream()
    var total = 0L
    var truncated = false
    while (true) {
        val want = minOf(buffer.size.toLong(), maxBytes - total).toInt()
        if (want <= 0) {
            truncated = true
            break
        }
        val read = input.read(buffer, 0, want)
        if (read < 0) break
        out.write(buffer, 0, read)
        total += read
        if (total >= maxBytes) {
            truncated = true
            break
        }
    }
    return BoundedText(String(out.toByteArray(), Charsets.UTF_8), truncated)
}

// --- HTML cleaning ----------------------------------------------------------

private val SCRIPT_REGEX = Regex("""(?is)<script\b[^>]*>.*?</script>""")
private val STYLE_REGEX = Regex("""(?is)<style\b[^>]*>.*?</style>""")
private val NOSCRIPT_REGEX = Regex("""(?is)<noscript\b[^>]*>.*?</noscript>""")
private val SVG_REGEX = Regex("""(?is)<svg\b[^>]*>.*?</svg>""")
private val COMMENT_REGEX = Regex("""(?s)<!--.*?-->""")
private val BR_REGEX = Regex("""(?i)<br\s*/?>""")
private val BLOCK_CLOSE_REGEX = Regex(
    """(?i)</(p|div|li|tr|h[1-6]|section|article|header|footer|blockquote|pre|table|ul|ol|dd|dt)\s*>""",
)
private val LI_OPEN_REGEX = Regex("""(?i)<li\b[^>]*>""")
private val CELL_CLOSE_REGEX = Regex("""(?i)</t[dh]\s*>""")
private val TAG_REGEX = Regex("""(?s)<[^>]+>""")
private val INLINE_SPACE_REGEX = Regex("""[ \t\x0B\f\r]+""")
private val MULTI_BLANK_REGEX = Regex("""\n{3,}""")
private val NUMERIC_ENTITY_REGEX = Regex("""&#(x?)([0-9a-fA-F]+);""")

internal fun htmlToText(html: String): String {
    var text = html
    text = SCRIPT_REGEX.replace(text, " ")
    text = STYLE_REGEX.replace(text, " ")
    text = NOSCRIPT_REGEX.replace(text, " ")
    text = SVG_REGEX.replace(text, " ")
    text = COMMENT_REGEX.replace(text, " ")
    text = BR_REGEX.replace(text, "\n")
    text = BLOCK_CLOSE_REGEX.replace(text, "\n")
    text = LI_OPEN_REGEX.replace(text, "\n- ")
    text = CELL_CLOSE_REGEX.replace(text, " ")
    text = TAG_REGEX.replace(text, " ")
    text = decodeHtmlEntities(text)
    text = text.replace('\u00A0', ' ')
    text = text.lines().joinToString("\n") { line ->
        INLINE_SPACE_REGEX.replace(line, " ").trim()
    }
    text = MULTI_BLANK_REGEX.replace(text, "\n\n")
    return text.trim()
}

private fun decodeHtmlEntities(input: String): String {
    var text = NUMERIC_ENTITY_REGEX.replace(input) { match ->
        val hex = match.groupValues[1].isNotEmpty()
        val code = match.groupValues[2].toLongOrNull(if (hex) 16 else 10)?.toInt()
        if (code != null && code in 1..0x10FFFF && code !in 0xD800..0xDFFF) {
            String(Character.toChars(code))
        } else {
            match.value
        }
    }
    text = text
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&mdash;", "—")
        .replace("&ndash;", "–")
        .replace("&hellip;", "…")
        .replace("&copy;", "©")
        .replace("&laquo;", "«")
        .replace("&raquo;", "»")
        .replace("&amp;", "&")
    return text
}
