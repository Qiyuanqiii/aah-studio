package dev.aah.lab

import android.os.SystemClock
import fi.iki.elonen.NanoHTTPD
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

enum class ModelReasoningEffort(internal val wireValue: String?) {
    DEFAULT(null), OFF("none"), LOW("low"), HIGH("high"), MAX("max"),
}

internal val HttpUrl.isOfficialDeepSeek: Boolean
    get() = isHttps && host == "api.deepseek.com" && port == 443

class ProviderSettings private constructor(
    val base: String, val model: String, val key: String,
    val reasoningEffort: ModelReasoningEffort, val maxOutputTokens: Int?,
    internal val chatGpt: ChatGptConnection?,
    internal val publicReasoningSummaryRequested: Boolean,
) {
    @JvmOverloads
    constructor(base: String, model: String, key: String,
        reasoningEffort: ModelReasoningEffort = defaultReasoningEffort(base),
        maxOutputTokens: Int? = defaultMaxOutputTokens(base),
        publicReasoningSummary: Boolean = false,
    ) : this(base, model, key, reasoningEffort, maxOutputTokens, null, publicReasoningSummary)

    // Plan credentials are resolved only in the HTTPS transport, never as a reusable API key.
    internal constructor(plan: ChatGptConnection) :
        this(PLAN_RESOURCE, plan.model, "", ModelReasoningEffort.DEFAULT, null, plan, false)

    internal val publicReasoningSummary: Boolean
        get() = publicReasoningSummaryRequested && chatGpt == null && reasoningEffort != ModelReasoningEffort.OFF &&
            supportsProviderSummary(base, model)

    internal val responsesUrl = requireNotNull(base.trimEnd('/').toHttpUrlOrNull()) {
        "Base URL 须为 HTTPS 服务地址"
    }.also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
            it.query == null && it.fragment == null
        ) { "Base URL 须为 HTTPS 服务地址" }
    }.newBuilder().addPathSegment("responses").build()

    init {
        require(model.isNotBlank() && model.none(Char::isISOControl) &&
            (chatGpt != null || key.isNotEmpty() && key.all { it.code in 33..126 })
        ) { "请检查模型名和 API Key" }
        require(maxOutputTokens == null || maxOutputTokens > 0) { "单次输出 token 须为正整数" }
    }

    companion object {
        const val DEFAULT_BASE = "https://api.deepseek.com"
        const val DEFAULT_MODEL = "deepseek-flash"

        private fun usesOfficialDeepSeek(base: String) = base.toHttpUrlOrNull()?.isOfficialDeepSeek == true

        internal fun defaultReasoningEffort(base: String) =
            if (usesOfficialDeepSeek(base)) ModelReasoningEffort.HIGH else ModelReasoningEffort.DEFAULT

        internal fun defaultMaxOutputTokens(base: String): Int? = if (usesOfficialDeepSeek(base)) 256_000 else null
    }
}

class CodexProvider @JvmOverloads internal constructor(
    private val settings: ProviderSettings,
    allowed: Set<String>,
    private val mode: TaskMode,
    private val onError: (String) -> Unit,
    upstream: OkHttpClient.Builder,
    private val requestLimit: Int = mode.modelRequests,
    private val reserveRequest: () -> Boolean = { true },
    // The device comparison harness counts one report per positive total_tokens.
    private val usage: (Long) -> Unit = {},
    private val usageDetails: ((ResponsesUsage) -> Unit)? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    private val liveText: ((StudioVisibleTextEvent) -> Unit)? = null,
    private val liveTextRedactionKey: String = settings.key,
    private val publishPublicSummary: ((Long, String) -> Unit)? = null,
    private val summaryAllowed: () -> Boolean = { true },
) : AutoCloseable {
    constructor(settings: ProviderSettings, allowed: Set<String>, mode: TaskMode = TaskMode.CODE, onError: (String) -> Unit = {}) :
        this(settings, allowed, mode, onError, OkHttpClient.Builder())

    internal val usesChatGptPlan get() = settings.chatGpt != null
    private fun requestPublicSummary() =
        settings.publicReasoningSummary && liveText != null && publishPublicSummary != null && summaryAllowed()
    val token: String = UUID.randomUUID().toString()
    val endpoint: String
        get() = synchronized(lock) {
            check(started && !closed)
            "http://127.0.0.1:${server.listeningPort}"
        }
    val requestCount: Int
        get() = synchronized(lock) { requests }
    // Only Flash treats in-history developer updates as system context. Pro maps them to user.
    internal val replayProjectCheckpoints: Boolean
        get() = settings.responsesUrl.isOfficialDeepSeek && when (settings.model) {
            "deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp" -> true
            else -> false
        }

    internal val remainingRequests: Int
        get() = synchronized(lock) { (requestLimit - requests).coerceAtLeast(0) }
    internal val lastFailure: RelayFailure?
        get() = synchronized(lock) { latestFailure }

    fun canContinueAfterTransportFailure() = synchronized(lock) {
        !closed && latestFailure?.retryable == true && requests < requestLimit
    }

    fun prepareOutputContinuation(): Boolean = synchronized(lock) {
        if (closed || outputContinuationUsed || requests >= requestLimit ||
            latestFailure?.kind != RelayFailureKind.MODEL_OUTPUT_LIMIT) return@synchronized false
        outputContinuationUsed = true
        true
    }

    private val allowed = allowed.toSet()
    private val lock = Any()
    private val calls = mutableSetOf<Call>()
    private var requests = 0
    private var started = false
    private var closed = false
    private var latestFailure: RelayFailure? = null
    private var outputContinuationUsed = false
    @Volatile private var reuseBeforeMillis: Long? = null
    private val http = upstream
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .readTimeout(95, TimeUnit.SECONDS)
        .callTimeout(mode.timeoutMillis, TimeUnit.MILLISECONDS)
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
        if (size > MAX_MODEL_REQUEST_BYTES) return localError(413, "请求超过大小上限")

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

        return try {
            exchange(newCall(payload), offered, consume = ::validatedResponse)
        } catch (failure: ModelFailure) {
            reportFailure(failure.reason)
        }
    }

    // An unsent failure must supersede the previous attempt before Studio classifies the run.
    internal fun aahEngine() = AahEngine.withTransport(
        reportLocalLimit = { detail -> recordFailure(RelayFailure(RelayFailureKind.LOCAL_REQUEST, 413, detail)) },
        redactionKey = liveTextRedactionKey,
        request = ::respond,
    )

    /** The Kotlin engine stays in process. Only the Rust client needs a loopback server. */
    private suspend fun respond(measured: ModelRequest): AahResponse {
        val askForSummary = requestPublicSummary()
        val inline = measured.inlineFallback ?: return respond(measured, askForSummary)
        return try {
            respond(measured, askForSummary)
        } catch (failure: AahRequestFailure) {
            // Only a preflight failure, before credentials, reservation or a POST, can
            // select the smaller form. Never retry an upstream error or a consumed call.
            if (!failure.localInputTooLarge) throw failure
            respond(inline, askForSummary)
        }
    }

    private suspend fun respond(measured: ModelRequest, askForSummary: Boolean): AahResponse {
        val request = measured.body
        val inputBytes = measured.wireBytes
        val body: ByteArray
        val offered: Set<String>
        try {
            if (inputBytes > MAX_MODEL_REQUEST_BYTES) {
                throw ModelFailure(RelayFailure(RelayFailureKind.LOCAL_REQUEST, 413, "本地模型请求超过 512 KiB 上限，未发送"))
            }
            // The relay filters only the envelope. Preserve the already validated Responses
            // input verbatim: Android JSONObject escapes slashes again in HTML and images.
            val payload = JSONObject(JsonObject(request - "input").toString())
            offered = filterRequest(payload, kotlinResponses = true, askForSummary = askForSummary)
            val envelope = Json.parseToJsonElement(payload.toString()) as JsonObject
            val filtered = request["input"]?.let { JsonObject(envelope + ("input" to it)) } ?: envelope
            body = filtered.toString().toByteArray(Charsets.UTF_8)
        } catch (_: JSONException) {
            throw rejectLocalRequest()
        } catch (_: IllegalArgumentException) {
            throw rejectLocalRequest()
        } catch (failure: ModelFailure) {
            throw AahRequestFailure(recordFailure(failure.reason).status)
        }
        return try {
            val call = newCall(body, inputBytes)
            // EngineSession runs on IO. Interrupt a blocked read immediately on pause/cancel.
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                continuation.resumeWith(runCatching {
                    var pending: StudioPendingProviderSummary? = null
                    val collectSummary: ((StudioPendingProviderSummary) -> Unit)? =
                        if (askForSummary) ({ pending = it }) else null
                    val output = exchange(call, offered, collectPendingSummary = collectSummary) { source, names, preview, start ->
                        readResponsesEvents(source, names, MAX_RESPONSE_BYTES, usage, usageDetails, nanoTime, preview, start) {}
                    }
                    val publish = pending?.let { summary ->
                        { publishPublicSummary?.invoke(summary.requestId, summary.text) ?: Unit }
                    }
                    AahResponse(output, askForSummary, publish)
                })
            }
        } catch (failure: ModelFailure) {
            // newCall also checks the final ChatGPT plan bytes. An unsent preferred
            // candidate is not a terminal provider error while its inline form is available.
            if (measured.inlineFallback != null && failure.reason.kind == RelayFailureKind.LOCAL_REQUEST &&
                failure.reason.status == 413) {
                throw AahRequestFailure(413, failure.reason.detail, localInputTooLarge = true)
            }
            throw AahRequestFailure(recordFailure(failure.reason).status)
        }
    }

    private fun rejectLocalRequest() = AahRequestFailure(recordFailure(
        RelayFailure(RelayFailureKind.LOCAL_REQUEST, 422, "请求的模型或工具未通过验证")
    ).status)

    private class ModelFailure(val reason: RelayFailure) : Exception()

    private fun newCall(payload: JSONObject): Call {
        // The Rust relay's filtered envelope may have grown since the Content-Length check.
        val body = payload.toString().toByteArray(Charsets.UTF_8)
        if (body.size > MAX_MODEL_REQUEST_BYTES) {
            throw ModelFailure(RelayFailure(RelayFailureKind.LOCAL_REQUEST, 413, "本地模型请求超过 512 KiB 上限，未发送"))
        }
        return newCall(body)
    }

    private fun newCall(body: ByteArray, measuredInputBytes: Int? = null): Call {
        val request = Request.Builder().url(settings.responsesUrl)
        try {
            request.configureModelRequest(settings, body, allowed, measuredInputBytes)
        } catch (failure: PlanFailure) {
            val detail = failure.message.orEmpty()
            if (failure.tooLarge) throw ModelFailure(RelayFailure(RelayFailureKind.LOCAL_REQUEST, 413, detail))
            throw ModelFailure(RelayFailure(RelayFailureKind.UPSTREAM_AUTH, 422, detail))
        } catch (_: IllegalArgumentException) {
            throw ModelFailure(RelayFailure(RelayFailureKind.LOCAL_REQUEST, 422, "ChatGPT 方案不支持本次请求"))
        }
        return synchronized(lock) {
            if (closed) throw ModelFailure(RelayFailure(RelayFailureKind.LOCAL_REQUEST, 409, "中继已关闭"))
            if (requests >= requestLimit || !reserveRequest()) null
            else http.newCall(request.build()).also {
                calls.add(it)
                requests++
            }
        } ?: throw ModelFailure(RelayFailure.budget())
    }

    private fun <T> exchange(
        call: Call,
        offered: Set<String>,
        collectPendingSummary: ((StudioPendingProviderSummary) -> Unit)? = null,
        consume: (BufferedSource, Set<String>, StudioVisibleTextPreview?, Long?) -> T,
    ): T {
        val preview = liveText?.let { sink ->
            runCatching {
                StudioVisibleTextPreview(visibleRequestIds.incrementAndGet(),
                    listOf(settings.key, liveTextRedactionKey, token), sink,
                    capturePublicSummary = collectPendingSummary != null).also { it.start() }
            }.getOrNull()
        }
        var reading = false
        var accepted = false
        return try {
            // An approval or a build can outlast the server's HTTP/1.1 idle timeout. Discard only
            // idle sockets before the next call. Never retry a one-shot POST to discover a stale one.
            reuseBeforeMillis?.let { if (SystemClock.elapsedRealtime() >= it) http.connectionPool.evictAll() }
            val requestStartNanos = if (usageDetails != null) nanoTime() else null
            call.execute().use { upstream ->
                reuseBeforeMillis = modelKeepAliveMillis(upstream.header("Keep-Alive"))?.let {
                    SystemClock.elapsedRealtime() + it
                }
                if (!upstream.isSuccessful) {
                    val failure = RelayFailure.upstream(upstream.code)
                    if (settings.chatGpt == null) throw ModelFailure(failure)
                    val code = try { parsePlanError(upstream.peekBody(16_384).string()) } catch (_: IOException) { null }
                    val detail = planErrorMessage(upstream.code, code)
                    if (upstream.code in setOf(401, 403, 429)) settings.chatGpt.stop(detail)
                    throw ModelFailure(failure.copy(detail = detail))
                }
                val responseBody = upstream.body ?: invalidResponse("模型服务未返回响应体")
                val mime = responseBody.contentType()
                if (mime == null || mime.type != "text" || mime.subtype != "event-stream") {
                    invalidResponse("模型服务未返回 SSE 事件流")
                }
                reading = true
                consume(responseBody.source(), offered, preview, requestStartNanos).also { clearLastFailure() }
            }.also { accepted = true }
        } catch (failure: PlanFailure) {
            if (failure.stopTask) settings.chatGpt?.stop(failure.message.orEmpty())
            throw ModelFailure(RelayFailure(RelayFailureKind.UPSTREAM_REJECTED, 422, failure.message.orEmpty()))
        } catch (failure: ResponsesStreamException) {
            throw ModelFailure(RelayFailure.stream(failure.issue))
        } catch (_: SSLPeerUnverifiedException) {
            invalidResponse("无法验证模型服务的 TLS 证书")
        } catch (_: SSLHandshakeException) {
            invalidResponse("无法完成模型服务的 TLS 握手")
        } catch (_: InterruptedIOException) {
            throw ModelFailure(RelayFailure.transport(504, if (reading) "接收模型事件流超时" else "等待模型服务响应超时"))
        } catch (_: IOException) {
            throw ModelFailure(RelayFailure.transport(502, if (reading) "模型事件流连接中断" else "无法连接模型服务"))
        } finally {
            val open = synchronized(lock) { calls.remove(call); !closed }
            if (preview != null) runCatching {
                preview.finish(accepted && open && !call.isCanceled())?.let { collectPendingSummary?.invoke(it) }
            }
        }
    }

    private fun filterRequest(payload: JSONObject, kotlinResponses: Boolean = false, askForSummary: Boolean = false): Set<String> {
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
        payload.put("tools", selected).put("stream", true).put("store", false)
        val tokenLimit = settings.maxOutputTokens
        if (tokenLimit == null) payload.remove("max_output_tokens") else payload.put("max_output_tokens", tokenLimit)
        val reasoning = payload.optJSONObject("reasoning") ?: JSONObject()
        reasoning.put("effort", settings.reasoningEffort.wireValue)
        if (kotlinResponses) {
            if (askForSummary) reasoning.put("summary", "auto") else reasoning.remove("summary")
        }
        if (reasoning.length() == 0) payload.remove("reasoning") else payload.put("reasoning", reasoning)
        return if (settings.chatGpt == null) names else PlanTools(names)
    }

    private fun localError(code: Int, message: String) =
        reportFailure(RelayFailure(RelayFailureKind.LOCAL_REQUEST, code, "本地中继 · $message"))

    private fun invalidResponse(message: String): Nothing = throw ModelFailure(RelayFailure.invalidResponse(message))

    private fun reportFailure(failure: RelayFailure): NanoHTTPD.Response =
        recordFailure(failure).let { error(it.status, it.detail) }

    private fun recordFailure(failure: RelayFailure): RelayFailure {
        val reported = synchronized(lock) {
            if (closed) return RelayFailure(RelayFailureKind.LOCAL_REQUEST, 409, "中继已关闭")
            failure.withinBudget(requests < requestLimit).also { latestFailure = it }
        }
        try {
            onError(reported.detail)
        } catch (_: Exception) {
            // The local client must still receive the relay error if the UI report fails.
        }
        return reported
    }

    private fun error(code: Int, message: String): NanoHTTPD.Response {
        val status = NanoHTTPD.Response.Status.lookup(code) ?: object : NanoHTTPD.Response.IStatus {
            override fun getRequestStatus() = code
            override fun getDescription() = "$code Upstream Error"
        }
        return response(status, "application/json", JSONObject().put("error", message).toString())
    }

    private fun validatedResponse(
        source: BufferedSource, offered: Set<String>, preview: StudioVisibleTextPreview?, start: Long?,
    ): NanoHTTPD.Response {
        val staging = responseStorage { File.createTempFile("aah-response-", ".sse") }
        try {
            val input = responseStorage { staging.inputStream() }
            try {
                responseStorage { staging.outputStream() }.use { writer ->
                    // Android keeps the open descriptors after unlinking. Even an app stop leaves no response file.
                    responseStorage { Files.delete(staging.toPath()) }
                    val output = writer.buffered()
                    readResponsesEvents(source, offered, MAX_RESPONSE_BYTES, usage, usageDetails, nanoTime, preview, start) { line ->
                        responseStorage {
                            output.write(line.toByteArray(Charsets.UTF_8))
                            output.write('\n'.code)
                        }
                    }
                    responseStorage { output.flush() }
                }
                val bytes = responseStorage { input.channel.size() }
                return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK,
                    "text/event-stream; charset=utf-8", input.buffered(), bytes).relayHeaders()
            } catch (failure: Throwable) {
                runCatching { input.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        } finally {
            staging.delete()
        }
    }

    private inline fun <T> responseStorage(action: () -> T): T = try {
        action()
    } catch (failure: IOException) {
        throw ResponsesStreamException(ResponsesStreamIssue.STORAGE, failure)
    }

    private fun response(
        status: NanoHTTPD.Response.IStatus,
        mime: String,
        body: String,
    ): NanoHTTPD.Response = NanoHTTPD.newFixedLengthResponse(status, "$mime; charset=utf-8", body).relayHeaders()

    private fun NanoHTTPD.Response.relayHeaders(): NanoHTTPD.Response = apply {
        closeConnection(true)
        addHeader("Cache-Control", "no-store")
    }

    internal companion object {
        val JSON = "application/json".toMediaType()
        const val MAX_RESPONSE_BYTES = 256L * 1024 * 1024
        private val visibleRequestIds = AtomicLong()
    }
}

internal fun Request.Builder.configureModelRequest(settings: ProviderSettings, body: ByteArray, allowed: Set<String>) =
    configureModelRequest(settings, body, allowed, measuredInputBytes = null)

internal fun Request.Builder.configureModelRequest(
    settings: ProviderSettings, body: ByteArray, allowed: Set<String>, measuredInputBytes: Int?,
) {
    val plan = settings.chatGpt
    val input = plan?.let {
        Json.parseToJsonElement(body.toString(Charsets.UTF_8)) as? JsonObject ?: throw IllegalArgumentException()
    }
    val wire = if (plan == null) body else chatGptRequest(requireNotNull(input), plan.model, allowed).toByteArray(Charsets.UTF_8)
    // Kotlin owns the replay window and can repack once. The Rust relay's 413 stays terminal.
    val largest = maxOf(body.size, wire.size)
    if (largest > MAX_MODEL_REQUEST_BYTES) {
        val detail = if (plan == null) "本地模型请求加上模型设置后超过 512 KiB，未发送"
            else "ChatGPT 模型请求超过 512 KiB，未发送"
        if (measuredInputBytes != null) {
            // The filter changes only the envelope. Plan serialization additionally rewrites
            // individual inputs: dropping an old call also drops its namespace. Separate the
            // fixed charge from the variable one instead of charging deleted calls again.
            val rawLimit = minOf(MAX_MODEL_REQUEST_BYTES, MAX_MODEL_REQUEST_BYTES - (body.size - measuredInputBytes))
            val projected = input?.let { original ->
                val delta = { item: JsonObject -> planInputDelta(item, allowed) }
                val historyDelta = (original.getValue("input") as JsonArray).sumOf { delta(it as JsonObject) }
                val fixed = wire.size - measuredInputBytes - historyDelta
                ProjectedInputBudget(MAX_MODEL_REQUEST_BYTES - fixed, delta)
            }
            throw AahRequestFailure(413, detail, localInputLimit = rawLimit, projectedBudget = projected)
        }
        throw PlanFailure(detail, tooLarge = true)
    }
    url(settings.responsesUrl)
    val credential = if (plan == null) settings.key else plan.authorization(settings.responsesUrl)
    if (plan != null) header("User-Agent", "AAHStudio/0.1.0 (Android)")
    header("Authorization", "Bearer $credential")
    header("Accept", "text/event-stream")
    post(object : RequestBody() {
        override fun contentType() = CodexProvider.JSON
        override fun contentLength() = wire.size.toLong()
        // Prevent OkHttp from replaying the POST outside the relay budget.
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { sink.write(wire) }
    })
}

// Timeouts are advertised in whole seconds. Allow one second for transit and scheduling.
internal fun modelKeepAliveMillis(header: String?): Long? {
    val timeout = header?.split(',')?.firstOrNull { it.substringBefore('=').trim().equals("timeout", true) }
        ?.substringAfter('=', "")?.trim()?.trim('"')?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
    return (timeout - 1).coerceAtLeast(0) * 1000L
}

private class RejectedToolChoice : IllegalArgumentException()

internal enum class RelayFailureKind(val retryable: Boolean = false) {
    LOCAL_REQUEST,
    LOCAL_RESPONSE_VALIDATION,
    UPSTREAM_AUTH,
    UPSTREAM_THROTTLED,
    UPSTREAM_REJECTED,
    MODEL_OUTPUT_LIMIT,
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

        fun stream(issue: ResponsesStreamIssue): RelayFailure = when (issue) {
            ResponsesStreamIssue.ENDED_EARLY -> transport(502, issue.detail)
            ResponsesStreamIssue.OUTPUT_LIMIT -> RelayFailure(RelayFailureKind.MODEL_OUTPUT_LIMIT, 422, "本地中继 · ${issue.detail}")
            else -> invalidResponse(issue.detail)
        }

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
    STORAGE("无法暂存模型响应"),
    ENDED_EARLY("模型事件流在完成事件前结束"),
    INVALID_JSON("模型事件 JSON 格式或字段无效"),
    OUTPUT_LIMIT("模型响应未完成，已达到输出 token 上限（max_output_tokens）"),
    CONTENT_FILTER("模型响应未完成，内容被过滤（content_filter）"),
    INCOMPLETE("模型响应未完成，原因未获识别"),
    FAILED_EVENT("模型服务以失败事件结束响应"),
    UNSUPPORTED_OUTPUT("模型返回了未支持的输出项类型"),
    UNAUTHORIZED_TOOL("模型调用了本轮未授权的工具"),
}

internal class ResponsesStreamException(val issue: ResponsesStreamIssue, cause: Throwable? = null) : IOException(issue.detail, cause)

private const val MAX_SSE_EVENT_BYTES = 8L * 1024 * 1024
// A single buffered burst followed by a delayed terminal event is not a decode sample.
private const val MIN_OUTPUT_SPAN_NANOS = 50_000_000L

internal fun readResponsesEvents(
    source: BufferedSource,
    offered: Set<String>,
    byteLimit: Long,
    usage: (Long) -> Unit = {},
    usageDetails: ((ResponsesUsage) -> Unit)? = null,
    nanoTime: () -> Long = System::nanoTime,
    writeLine: (String) -> Unit,
): JsonArray = readResponsesEvents(source, offered, byteLimit, usage, usageDetails, nanoTime, null, writeLine)

internal fun readResponsesEvents(
    source: BufferedSource,
    offered: Set<String>,
    byteLimit: Long,
    usage: (Long) -> Unit = {},
    usageDetails: ((ResponsesUsage) -> Unit)? = null,
    nanoTime: () -> Long = System::nanoTime,
    visibleText: StudioVisibleTextPreview?,
    writeLine: (String) -> Unit,
): JsonArray = readResponsesEvents(source, offered, byteLimit, usage, usageDetails, nanoTime, visibleText, null, writeLine)

internal fun readResponsesEvents(
    source: BufferedSource,
    offered: Set<String>,
    byteLimit: Long,
    usage: (Long) -> Unit = {},
    usageDetails: ((ResponsesUsage) -> Unit)? = null,
    nanoTime: () -> Long = System::nanoTime,
    visibleText: StudioVisibleTextPreview? = null,
    requestStartNanos: Long?,
    writeLine: (String) -> Unit,
): JsonArray {
    fun reportUnsuccessfulUsage(response: JsonObject?, status: String) {
        if (response == null || (response["status"] != null && response.string("status") != status)) return
        val report = (response["usage"] as? JsonObject).responsesUsage(null)
        if (report.totalTokens == null && report.cachedTokens == null) return
        report.totalTokens?.let(usage)
        usageDetails?.invoke(report.copy(completed = false))
    }

    var data: StringBuilder? = null
    var advertisedType: String? = null
    var firstOutput: Long? = null
    var lastOutput = 0L
    var remaining = byteLimit
    var eventRemaining = MAX_SSE_EVENT_BYTES
    var firstLine = true
    var afterCr = false
    var previousEventRemaining: Long? = null
    while (remaining > 0 && eventRemaining > 0) {
        // A CR terminates immediately: waiting for an optional LF could stall a complete
        // CR-only event on a still-open connection. Swallow a following LF on the next read.
        if (afterCr && source.request(1) && source.buffer[0] == '\n'.code.toByte()) {
            source.skip(1)
            remaining--
            // A blank CR has already dispatched its event. Do not charge its LF to the next one.
            if (previousEventRemaining == null) eventRemaining--
            else if (previousEventRemaining == 0L) break
            if (remaining == 0L || eventRemaining == 0L) break
        }
        previousEventRemaining = null
        val bytes = sseLineEnding(source, minOf(remaining, eventRemaining))
        val text = source.readUtf8(bytes)
        afterCr = source.readByte() == '\r'.code.toByte()
        val line = if (firstLine) text.removePrefix("\uFEFF") else text
        firstLine = false
        remaining -= bytes + 1
        eventRemaining -= bytes + 1
        if (offered !is PlanTools) writeLine(line)
        if (line.startsWith("data:")) {
            val value = line.removePrefix("data:").removePrefix(" ")
            data = data?.append('\n')?.append(value) ?: StringBuilder(value)
        }
        if (visibleText != null && line.startsWith("event:")) advertisedType = line.substring(6).trim()
        if (line.isNotEmpty()) continue
        previousEventRemaining = eventRemaining
        eventRemaining = MAX_SSE_EVENT_BYTES
        val frameType = advertisedType
        advertisedType = null
        val frame = data ?: continue
        data = null
        val received = if (usageDetails != null) nanoTime() else 0L
        val event = try {
            val parsed = Json.parseToJsonElement(frame.toString()) as? JsonObject ?: invalidEvent()
            if (offered !is PlanTools) parsed else {
                val normalized = try {
                    offered.localEvent(parsed)
                } catch (failure: PlanFailure) {
                    // Plan normalization maps provider errors to safe UI messages before forwarding.
                    // A failed response can still report billed usage, just like a failed BYOK call.
                    if (parsed.string("type") == "response.failed")
                        reportUnsuccessfulUsage(parsed["response"] as? JsonObject, "failed")
                    throw failure
                }
                // Rust gets only verified, flat local tool names, just like the Kotlin engine.
                writeLine("data: $normalized")
                writeLine("")
                normalized
            }
        } catch (_: SerializationException) {
            invalidEvent()
        }
        val type = event.string("type") ?: invalidEvent()
        if ("item" in event || type == "response.output_item.added" || type == "response.output_item.done") {
            checkOutputItem(event["item"] as? JsonObject ?: invalidEvent(), offered)
        }
        if (visibleText != null && (frameType == null || frameType == type)) {
            // Presentation faults must not change the relay's status, retry or tool behavior.
            runCatching { visibleText.observe(event, type) }
        }
        when (type) {
            "response.output_text.delta", "response.reasoning_text.delta",
            "response.reasoning_summary_text.delta", "response.function_call_arguments.delta" -> {
                if (usageDetails != null && !event.string("delta").isNullOrEmpty()) {
                    if (firstOutput == null) firstOutput = received
                    lastOutput = received
                }
            }
            "response.completed" -> {
                val response = event["response"] as? JsonObject ?: invalidEvent()
                if (response["status"] != null && response.string("status") != "completed") invalidEvent()
                val output = response["output"] as? JsonArray ?: invalidEvent()
                output.forEach { checkOutputItem(it as? JsonObject ?: invalidEvent(), offered) }
                val decodeNanos = firstOutput?.takeIf {
                    lastOutput - it >= MIN_OUTPUT_SPAN_NANOS && received - lastOutput >= 0L
                }?.let { received - it }
                val report = (response["usage"] as? JsonObject).responsesUsage(decodeNanos)
                report.totalTokens?.let(usage)
                val firstOutputMs = firstOutput?.let { first ->
                    requestStartNanos?.let { first - it }?.takeIf { it >= 0L && received - first >= 0L }
                        ?.div(1_000_000L)
                }
                usageDetails?.invoke(report.copy(firstOutputMs = firstOutputMs))
                return output
            }
            "response.incomplete" -> {
                val response = event["response"] as? JsonObject
                reportUnsuccessfulUsage(response, "incomplete")
                val details = response?.get("incomplete_details") as? JsonObject
                val issue = when (details?.string("reason")) {
                    "max_output_tokens" -> ResponsesStreamIssue.OUTPUT_LIMIT
                    "content_filter" -> ResponsesStreamIssue.CONTENT_FILTER
                    else -> ResponsesStreamIssue.INCOMPLETE
                }
                throw ResponsesStreamException(issue)
            }
            "response.failed" -> {
                reportUnsuccessfulUsage(event["response"] as? JsonObject, "failed")
                throw ResponsesStreamException(ResponsesStreamIssue.FAILED_EVENT)
            }
            "error" -> throw ResponsesStreamException(ResponsesStreamIssue.FAILED_EVENT)
        }
    }
    throw ResponsesStreamException(ResponsesStreamIssue.BYTE_LIMIT)
}

private val SSE_LINE_ENDS = "\r\n".encodeUtf8()

// Search only bytes already buffered. Looking for LF first rescans the entire
// remaining block on every line of a CR-only stream.
private fun sseLineEnding(source: BufferedSource, limit: Long): Long {
    var from = 0L
    while (from < limit) {
        if (!source.request(from + 1)) throw ResponsesStreamException(ResponsesStreamIssue.ENDED_EARLY)
        val end = source.buffer.indexOfElement(SSE_LINE_ENDS, from)
        if (end in 0 until limit) return end
        from = source.buffer.size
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
