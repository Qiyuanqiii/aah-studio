package dev.aah.lab

import fi.iki.elonen.NanoHTTPD
import java.io.DataInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

class ProviderSettings(val base: String, val model: String, val key: String) {
    internal val responsesUrl = requireNotNull(base.trimEnd('/').toHttpUrlOrNull()) {
        "Base URL 须为 HTTPS 服务地址"
    }.also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
            it.query == null && it.fragment == null
        ) { "Base URL 须为 HTTPS 服务地址" }
    }.newBuilder().addPathSegment("responses").build()

    init {
        require(model.isNotBlank() && model.none(Char::isISOControl) &&
            key.isNotEmpty() && key.all { it.code in 33..126 }
        ) { "请检查模型名和 API Key" }
    }

    companion object {
        const val DEFAULT_BASE = "https://api.deepseek.com"
        const val DEFAULT_MODEL = "deepseek-flash"
    }
}

class CodexProvider internal constructor(
    private val settings: ProviderSettings,
    allowed: Set<String>,
    private val mode: TaskMode,
    private val onError: (String) -> Unit,
    upstream: OkHttpClient.Builder,
) : AutoCloseable {
    constructor(settings: ProviderSettings, allowed: Set<String>, mode: TaskMode = TaskMode.CODE, onError: (String) -> Unit = {}) :
        this(settings, allowed, mode, onError, OkHttpClient.Builder())

    val token: String = UUID.randomUUID().toString()
    val endpoint: String
        get() = synchronized(lock) {
            check(started && !closed)
            "http://127.0.0.1:${server.listeningPort}"
        }
    val requestCount: Int
        get() = synchronized(lock) { requests }
    internal val lastFailure: RelayFailure?
        get() = synchronized(lock) { latestFailure }

    fun canContinueAfterTransportFailure() = synchronized(lock) {
        !closed && latestFailure?.retryable == true && requests < mode.modelRequests
    }

    private val allowed = allowed.toSet()
    private val lock = Any()
    private val calls = mutableSetOf<Call>()
    private var requests = 0
    private var started = false
    private var closed = false
    private var latestFailure: RelayFailure? = null
    private val http = upstream
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .readTimeout(95, TimeUnit.SECONDS)
        .callTimeout(110, TimeUnit.SECONDS)
        .build()
    private val server = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response = relay(session)
    }

    fun start() {
        synchronized(lock) {
            check(!closed)
            if (!started) {
                server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                started = true
            }
        }
    }

    private fun clearLastFailure() {
        synchronized(lock) { latestFailure = null }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            calls.forEach { it.cancel() }
        }
        server.stop()
        http.connectionPool.evictAll()
    }

    private fun relay(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val headers = session.headers
        val authorization = headers["authorization"].orEmpty().toByteArray()
        if (session.method != NanoHTTPD.Method.POST || session.uri != "/responses" ||
            !session.queryParameterString.isNullOrEmpty() ||
            !MessageDigest.isEqual(authorization, "Bearer $token".toByteArray())
        ) return error(403, "中继请求未授权")

        val size = headers["content-length"]?.toLongOrNull()
        if (size == null || size <= 0 || headers.containsKey("transfer-encoding")) {
            return localError(400, "请求须包含有效的 Content-Length")
        }
        if (size > MAX_REQUEST_BYTES) return localError(413, "请求超过大小上限")

        val (payload, offered) = try {
            val body = ByteArray(size.toInt())
            DataInputStream(session.inputStream).readFully(body)
            val request = JSONObject(body.toString(Charsets.UTF_8))
            request to filterRequest(request)
        } catch (_: IOException) {
            return localError(400, "请求未完整到达")
        } catch (_: JSONException) {
            return localError(422, "请求 JSON 格式无效")
        } catch (_: RejectedToolChoice) {
            return localError(422, "请求选择了本轮未授权的工具")
        } catch (_: IllegalArgumentException) {
            return localError(422, "请求的模型或工具未通过验证")
        }

        val body = payload.toString().toByteArray(Charsets.UTF_8)
        val request = Request.Builder().url(settings.responsesUrl)
            .header("Authorization", "Bearer ${settings.key}")
            .header("Accept", "text/event-stream")
            .post(object : RequestBody() {
                override fun contentType() = JSON
                override fun contentLength() = body.size.toLong()
                // Prevent OkHttp from replaying the POST outside the relay budget.
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sink.write(body) }
            })
            .build()
        val call = synchronized(lock) {
            if (closed) return error(409, "中继已关闭")
            if (requests >= mode.modelRequests) null
            else http.newCall(request).also {
                calls.add(it)
                requests++
            }
        } ?: return reportFailure(RelayFailure.budget())
        var reading = false
        return try {
            call.execute().use { upstream ->
                if (!upstream.isSuccessful) {
                    return reportFailure(RelayFailure.upstream(upstream.code))
                }
                val responseBody = upstream.body ?: return responseValidationError("模型服务未返回响应体")
                val mime = responseBody.contentType()
                if (mime == null || mime.type != "text" || mime.subtype != "event-stream") {
                    return responseValidationError("模型服务未返回 SSE 事件流")
                }
                reading = true
                val limit = if (mode.androidProject) PROJECT_RESPONSE_BYTES else MAX_RESPONSE_BYTES
                val events = readResponsesEvents(responseBody.source(), offered, limit)
                clearLastFailure()
                response(NanoHTTPD.Response.Status.OK, "text/event-stream", events)
            }
        } catch (failure: ResponsesStreamException) {
            reportFailure(RelayFailure.stream(failure.issue))
        } catch (_: SSLPeerUnverifiedException) {
            responseValidationError("无法验证模型服务的 TLS 证书")
        } catch (_: SSLHandshakeException) {
            responseValidationError("无法完成模型服务的 TLS 握手")
        } catch (_: InterruptedIOException) {
            reportFailure(RelayFailure.transport(504, if (reading) "接收模型事件流超时" else "等待模型服务响应超时"))
        } catch (_: IOException) {
            reportFailure(RelayFailure.transport(502, if (reading) "模型事件流连接中断" else "无法连接模型服务"))
        } finally {
            synchronized(lock) { calls.remove(call) }
        }
    }

    private fun filterRequest(payload: JSONObject): Set<String> {
        require(payload.getString("model") == settings.model)
        val selected = JSONArray()
        val names = mutableSetOf<String>()
        val tools = if (payload.has("tools")) payload.getJSONArray("tools") else JSONArray()
        for (index in 0 until tools.length()) {
            val tool = tools.getJSONObject(index)
            val name = tool.optString("name")
            if (tool.optString("type") == "function" && name in allowed) {
                require(tool.isNull("namespace") && names.add(name))
                selected.put(tool)
            }
        }
        when (val choice = payload.opt("tool_choice")) {
            null, JSONObject.NULL, "auto", "none", "required" -> Unit
            is JSONObject -> if (choice.optString("type") != "function" ||
                !choice.isNull("namespace") || choice.optString("name") !in names
            ) throw RejectedToolChoice()
            else -> throw IllegalArgumentException()
        }
        payload.put("tools", selected).put("stream", true)
            .put("store", false).put("max_output_tokens", mode.outputTokens)
        return names
    }

    private fun localError(code: Int, message: String) =
        reportFailure(RelayFailure(RelayFailureKind.LOCAL_REQUEST, code, "本地中继 · $message"))

    private fun responseValidationError(message: String) = reportFailure(RelayFailure.invalidResponse(message))

    private fun reportFailure(failure: RelayFailure): NanoHTTPD.Response {
        val reported = synchronized(lock) {
            if (closed) return error(409, "中继已关闭")
            failure.withinBudget(requests < mode.modelRequests).also { latestFailure = it }
        }
        try {
            onError(reported.detail)
        } catch (_: Exception) {
            // The local client must still receive the relay error if the UI report fails.
        }
        return error(reported.status, reported.detail)
    }

    private fun error(code: Int, message: String): NanoHTTPD.Response {
        val status = NanoHTTPD.Response.Status.lookup(code) ?: object : NanoHTTPD.Response.IStatus {
            override fun getRequestStatus() = code
            override fun getDescription() = "$code Upstream Error"
        }
        return response(status, "application/json", JSONObject().put("error", message).toString())
    }

    private fun response(
        status: NanoHTTPD.Response.IStatus,
        mime: String,
        body: String,
    ): NanoHTTPD.Response = NanoHTTPD.newFixedLengthResponse(status, "$mime; charset=utf-8", body).apply {
        closeConnection(true)
        addHeader("Cache-Control", "no-store")
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        const val MAX_REQUEST_BYTES = 512 * 1024
        const val MAX_RESPONSE_BYTES = 2_000_000L
        const val PROJECT_RESPONSE_BYTES = 4_000_000L
    }
}

private class RejectedToolChoice : IllegalArgumentException()

internal enum class RelayFailureKind(val retryable: Boolean = false) {
    LOCAL_REQUEST,
    LOCAL_RESPONSE_VALIDATION,
    UPSTREAM_AUTH,
    UPSTREAM_THROTTLED,
    UPSTREAM_REJECTED,
    MODEL_BUDGET,
    UPSTREAM_TEMPORARY(true),
    TRANSPORT_TEMPORARY(true),
}

internal data class RelayFailure(
    val kind: RelayFailureKind,
    val status: Int,
    val detail: String,
    val upstreamStatus: Int? = null,
) {
    val retryable: Boolean get() = kind.retryable

    fun withinBudget(hasRemaining: Boolean): RelayFailure =
        if (retryable && !hasRemaining) budget(this) else this

    companion object {
        fun upstream(code: Int): RelayFailure {
            val kind = when (code) {
                401, 403 -> RelayFailureKind.UPSTREAM_AUTH
                429 -> RelayFailureKind.UPSTREAM_THROTTLED
                502, 503, 504 -> RelayFailureKind.UPSTREAM_TEMPORARY
                else -> RelayFailureKind.UPSTREAM_REJECTED
            }
            // Rust receives only the explicitly retryable upstream statuses.
            return RelayFailure(kind, if (kind.retryable) code else 422, "上游模型服务返回 HTTP $code", code)
        }

        fun stream(issue: ResponsesStreamIssue): RelayFailure =
            if (issue == ResponsesStreamIssue.ENDED_EARLY) transport(502, issue.detail) else invalidResponse(issue.detail)

        fun transport(code: Int, detail: String) =
            RelayFailure(RelayFailureKind.TRANSPORT_TEMPORARY, code, "本地中继 · $detail")

        fun invalidResponse(detail: String) =
            RelayFailure(RelayFailureKind.LOCAL_RESPONSE_VALIDATION, 422, "本地中继 · $detail")

        fun budget(last: RelayFailure? = null): RelayFailure {
            val detail = "本地中继 · 已达到本次任务的模型请求上限"
            return RelayFailure(
                RelayFailureKind.MODEL_BUDGET,
                422,
                if (last == null) detail else "$detail。最后一次失败 · ${last.detail}",
                last?.upstreamStatus,
            )
        }
    }
}

internal enum class ResponsesStreamIssue(val detail: String) {
    BYTE_LIMIT("模型事件流超过字节上限"),
    ENDED_EARLY("模型事件流在完成事件前结束"),
    INVALID_JSON("模型事件 JSON 格式或字段无效"),
    OUTPUT_LIMIT("模型响应未完成，已达到输出 token 上限（max_output_tokens）"),
    CONTENT_FILTER("模型响应未完成，内容被过滤（content_filter）"),
    INCOMPLETE("模型响应未完成，原因未获识别"),
    FAILED_EVENT("模型服务以失败事件结束响应"),
    UNSUPPORTED_OUTPUT("模型返回了未支持的输出项类型"),
    UNAUTHORIZED_TOOL("模型调用了本轮未授权的工具"),
}

internal class ResponsesStreamException(val issue: ResponsesStreamIssue) : IOException(issue.detail)

internal fun readResponsesEvents(source: BufferedSource, offered: Set<String>, byteLimit: Long): String {
    val result = StringBuilder()
    val data = mutableListOf<String>()
    var remaining = byteLimit
    while (remaining > 0) {
        val bytes = source.indexOf('\n'.code.toByte(), 0, remaining)
        if (bytes < 0) {
            val issue = if (source.buffer.size >= remaining) ResponsesStreamIssue.BYTE_LIMIT
            else ResponsesStreamIssue.ENDED_EARLY
            throw ResponsesStreamException(issue)
        }
        val line = source.readUtf8(bytes).removeSuffix("\r")
        source.skip(1)
        remaining -= bytes + 1
        result.append(line).append('\n')
        if (line.startsWith("data:")) data += line.removePrefix("data:").removePrefix(" ")
        if (line.isNotEmpty() || data.isEmpty()) continue

        val event = try {
            Json.parseToJsonElement(data.joinToString("\n")) as? JsonObject ?: invalidEvent()
        } catch (_: SerializationException) {
            invalidEvent()
        }
        data.clear()
        val type = event.string("type") ?: invalidEvent()
        if ("item" in event || type == "response.output_item.added" || type == "response.output_item.done") {
            checkOutputItem(event["item"] as? JsonObject ?: invalidEvent(), offered)
        }
        when (type) {
            "response.completed" -> {
                val response = event["response"] as? JsonObject ?: invalidEvent()
                val output = response["output"] as? JsonArray ?: invalidEvent()
                output.forEach { checkOutputItem(it as? JsonObject ?: invalidEvent(), offered) }
                return result.toString()
            }
            "response.incomplete" -> {
                val response = event["response"] as? JsonObject
                val details = response?.get("incomplete_details") as? JsonObject
                val issue = when (details?.string("reason")) {
                    "max_output_tokens" -> ResponsesStreamIssue.OUTPUT_LIMIT
                    "content_filter" -> ResponsesStreamIssue.CONTENT_FILTER
                    else -> ResponsesStreamIssue.INCOMPLETE
                }
                throw ResponsesStreamException(issue)
            }
            "response.failed", "error" -> throw ResponsesStreamException(ResponsesStreamIssue.FAILED_EVENT)
        }
    }
    throw ResponsesStreamException(ResponsesStreamIssue.BYTE_LIMIT)
}

private fun checkOutputItem(item: JsonObject, offered: Set<String>) {
    when (item.string("type") ?: invalidEvent()) {
        "function_call" -> {
            val name = item.string("name") ?: invalidEvent()
            if ((item["namespace"] ?: JsonNull) != JsonNull || name !in offered) {
                throw ResponsesStreamException(ResponsesStreamIssue.UNAUTHORIZED_TOOL)
            }
        }
        "message", "reasoning" -> Unit
        else -> throw ResponsesStreamException(ResponsesStreamIssue.UNSUPPORTED_OUTPUT)
    }
}

private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun invalidEvent(): Nothing = throw ResponsesStreamException(ResponsesStreamIssue.INVALID_JSON)
