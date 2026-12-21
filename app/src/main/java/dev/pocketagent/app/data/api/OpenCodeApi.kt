package dev.pocketagent.app.data.api

import android.util.Base64
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

class ApiException(val status: Int, body: String) : IOException(
    buildString {
        append("HTTP ").append(status)
        val detail = body.trim().let { if (it.length > 400) it.take(400) + "…" else it }
        if (detail.isNotEmpty()) append(": ").append(detail)
    },
)

class OpenCodeApi(private val json: Json) {

    private val restClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // The event stream never completes on its own; a read timeout would kill it.
    private val streamClient = restClient.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    // --- plumbing -----------------------------------------------------------

    private fun httpUrl(cfg: ServerConfig, segments: List<String>, query: Map<String, String>): HttpUrl {
        val base = cfg.normalizedBaseUrl
        require(base.isNotBlank()) { "Servidor não configurado" }
        val builder = base.toHttpUrl().newBuilder()
        segments.forEach { segment ->
            if (segment.isNotEmpty()) builder.addPathSegment(segment)
        }
        query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build()
    }

    private fun request(
        cfg: ServerConfig,
        vararg segments: String,
        query: Map<String, String> = emptyMap(),
    ): Request.Builder {
        val url = httpUrl(cfg, segments.toList(), query)
        val builder = Request.Builder().url(url)
        val token = cfg.token.trim()
        when {
            token.startsWith("Bearer ", ignoreCase = true) -> builder.header("Authorization", token)
            // `opencode serve` uses HTTP Basic with the fixed user "opencode"
            // and the generated server password printed at startup.
            token.contains(':') -> builder.header("Authorization", basic(token))
            token.isNotEmpty() -> builder.header("Authorization", basic("opencode:$token"))
            url.username.isNotEmpty() -> builder.header(
                "Authorization",
                basic("${url.username}:${url.password}"),
            )
        }
        return builder
    }

    private fun basic(value: String): String =
        "Basic " + Base64.encodeToString(value.toByteArray(), Base64.NO_WRAP)

    private suspend fun execute(request: Request): String =
        withContext(Dispatchers.IO) {
            restClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw ApiException(response.code, body)
                body
            }
        }

    private fun parseObject(body: String): JsonObject =
        json.parseToJsonElement(body).jsonObject

    // --- endpoints ----------------------------------------------------------

    suspend fun info(cfg: ServerConfig): ServerInfo {
        val body = execute(request(cfg, "api", "info").get().build())
        return parseServerInfo(parseObject(body))
    }

    suspend fun listSessions(cfg: ServerConfig): List<SessionSummary> {
        val body = execute(
            request(
                cfg,
                "api",
                "session",
                query = mapOf("limit" to "50", "order" to "desc", "parentID" to "null"),
            ).get().build(),
        )
        return parseSessions(parseObject(body))
    }

    suspend fun createSession(cfg: ServerConfig): SessionSummary {
        val payload = buildJsonObject { }
        val body = execute(
            request(cfg, "api", "session")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build(),
        )
        val root = parseObject(body)
        val node = (root["data"] as? JsonObject) ?: root
        return parseSession(node) ?: throw IOException("Resposta inválida ao criar sessão")
    }

    suspend fun getSession(cfg: ServerConfig, sessionID: String): SessionSummary {
        val body = execute(request(cfg, "api", "session", sessionID).get().build())
        val root = parseObject(body)
        val node = (root["data"] as? JsonObject) ?: root
        return parseSession(node) ?: throw IOException("Sessão inválida")
    }

    suspend fun deleteSession(cfg: ServerConfig, sessionID: String) {
        execute(request(cfg, "api", "session", sessionID).delete().build())
    }

    suspend fun listMessages(cfg: ServerConfig, sessionID: String): List<ChatMessage> {
        val body = execute(
            request(
                cfg,
                "api",
                "session",
                sessionID,
                "message",
                query = mapOf("order" to "asc", "limit" to "200"),
            ).get().build(),
        )
        return parseMessages(parseObject(body))
    }

    suspend fun prompt(cfg: ServerConfig, sessionID: String, text: String) {
        val payload = buildJsonObject { put("text", text) }
        execute(
            request(cfg, "api", "session", sessionID, "prompt")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build(),
        )
    }

    suspend fun interrupt(cfg: ServerConfig, sessionID: String) {
        execute(
            request(cfg, "api", "session", sessionID, "interrupt")
                .post("".toRequestBody(null))
                .build(),
        )
    }

    suspend fun pendingPermissions(cfg: ServerConfig): List<PermissionPrompt> {
        val body = execute(request(cfg, "api", "permission", "request").get().build())
        return parsePermissions(parseObject(body))
    }

    suspend fun replyPermission(
        cfg: ServerConfig,
        sessionID: String,
        requestID: String,
        decision: String,
    ) {
        val payload = buildJsonObject { put("decision", decision) }
        execute(
            request(cfg, "api", "session", sessionID, "permission", requestID, "reply")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build(),
        )
    }

    // --- SSE ----------------------------------------------------------------

    fun events(cfg: ServerConfig, lastEventId: String? = null): Flow<V2Event> = callbackFlow {
        val builder = request(cfg, "api", "event")
            .header("Accept", "text/event-stream")
        if (!lastEventId.isNullOrBlank()) builder.header("Last-Event-ID", lastEventId)
        val call = streamClient.newCall(builder.get().build())

        val worker = launch(Dispatchers.IO) {
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw ApiException(response.code, response.body?.string().orEmpty())
                    }
                    val source = response.body?.source()
                        ?: throw IOException("Resposta sem corpo")
                    val data = StringBuilder()
                    var eventID: String? = null

                    fun dispatch() {
                        if (data.isEmpty()) return
                        val parsed = parseEvent(data.toString(), json)
                        data.setLength(0)
                        if (parsed != null) {
                            trySend(parsed.copy(id = parsed.id.ifBlank { eventID.orEmpty() }))
                        }
                        eventID = null
                    }

                    while (isActive) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.isEmpty() -> dispatch()
                            line.startsWith("data:") -> {
                                val chunk = line.removePrefix("data:").removePrefix(" ")
                                if (data.isNotEmpty()) data.append('\n')
                                data.append(chunk)
                            }
                            line.startsWith("id:") -> {
                                eventID = line.removePrefix("id:").trim().ifEmpty { null }
                            }
                        }
                    }
                    // The stream can end without the trailing blank line.
                    dispatch()
                }
                close()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                close(t)
            }
        }
        awaitClose {
            call.cancel()
            worker.cancel()
        }
    }.buffer(Channel.UNLIMITED)
}
