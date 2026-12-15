package dev.aah.lab

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.buffer
import okio.source

// OpenAI's documented public client for locally run projects. No installed client ID or secret.
internal const val PLAN_ISSUER = "https://auth.openai.com"
internal const val PLAN_AUTHORIZE = "$PLAN_ISSUER/api/accounts/authorize"
internal const val PLAN_RESOURCE = "https://api.openai.com/v1"
internal const val PLAN_USAGE = "https://chatgpt.com/settings/usage"
internal const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
private const val NEW_CLIENT = "dynamic_agent_client"
private const val CALLBACK_PATH = "/auth/callback"
private const val MAX_HEADERS = 16_384L

/** All messages in this type are fixed locally. Never forward URLs, tokens or provider text to the UI. */
internal class PlanFailure(
    message: String,
    val stopTask: Boolean = false,
    val usageLimit: Boolean = false,
    // Only the local, pre-send wire-size check sets this. Never replay a server-side HTTP 413.
    val actualBytes: Int? = null,
) : IOException(message) {
    val tooLarge get() = actualBytes != null
}

private val random = SecureRandom()
private fun randomSecret() = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(ByteArray(32).also(random::nextBytes))

internal class PlanCode(val clientId: String, val code: String, val verifier: String, val redirect: String, val nonce: String)

/** One ephemeral listener per attempt. No exported intent receiver, WebView or cleartext API traffic. */
internal class ChatGptSignIn(
    hostId: String,
    private val registeredClient: String?,
    reconsent: Boolean,
) : AutoCloseable {
    private val state = randomSecret()
    private val nonce = randomSecret()
    private val verifier = randomSecret()
    private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 250 }
    private val authority = "127.0.0.1:${socket.localPort}"
    private val redirect = "http://$authority$CALLBACK_PATH"
    val url: HttpUrl = PLAN_AUTHORIZE.toHttpUrl().newBuilder().apply {
        addQueryParameter("client_id", registeredClient ?: NEW_CLIENT)
        if (registeredClient == null) addQueryParameter("agent_name_hint", "AAH Studio")
        if (reconsent && registeredClient != null) addQueryParameter("prompt", "consent")
        addQueryParameter("ext_agent_host_id", hostId)
        addQueryParameter("response_type", "code")
        addQueryParameter("redirect_uri", redirect)
        addQueryParameter("scope", "openid profile email offline_access resource.invoke $PLAN_SCOPE")
        addQueryParameter("resource", PLAN_RESOURCE)
        addQueryParameter("state", state)
        addQueryParameter("nonce", nonce)
        addQueryParameter("code_challenge_method", "S256")
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        addQueryParameter("code_challenge", Base64.getUrlEncoder().withoutPadding().encodeToString(digest))
    }.build()

    suspend fun awaitCode(): PlanCode {
        val start = System.nanoTime()
        while (System.nanoTime() - start < TimeUnit.MINUTES.toNanos(3)) {
            currentCoroutineContext().ensureActive()
            val incoming = try { socket.accept() } catch (_: SocketTimeoutException) { continue }
            incoming.use { local ->
                val result = try {
                    local.readCallback()
                } catch (failure: PlanFailure) {
                    local.answer(false)
                    throw failure
                } catch (_: IOException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                local.answer(result != null)
                if (result != null) return result
            }
        }
        throw PlanFailure("ChatGPT 登录已超时，请重新开始")
    }

    // Ignore unrelated traffic (e.g. a favicon request); a matched OAuth error ends this attempt.
    private fun Socket.readCallback(): PlanCode? {
        soTimeout = 1_500
        val input = source().buffer()
        input.timeout().deadline(2, TimeUnit.SECONDS)
        val request = input.readUtf8LineStrict(MAX_HEADERS).split(' ')
        if (request.size != 3 || request[0] != "GET" || request[2] != "HTTP/1.1") return null
        val target = request[1]
        if (!target.startsWith("$CALLBACK_PATH?") || '#' in target || '\\' in target) return null
        var remaining = MAX_HEADERS - target.length
        var host = false
        while (remaining > 0) {
            val line = input.readUtf8LineStrict(remaining)
            remaining -= line.toByteArray().size + 2
            if (line.isEmpty()) break
            if (':' !in line || line.first().isWhitespace()) return null
            when (line.substringBefore(':').trim().lowercase()) {
                "host" -> {
                    if (host || line.substringAfter(':').trim() != authority) return null
                    host = true
                }
                "transfer-encoding", "content-length" -> return null
            }
        }
        if (!host || remaining <= 0) return null
        val callback = "http://$authority$target".toHttpUrl()
        if (callback.queryParameterNames.size != callback.querySize) return null
        val receivedState = callback.queryParameter("state") ?: return null
        if (!MessageDigest.isEqual(state.toByteArray(), receivedState.toByteArray())) return null
        if ("iss" in callback.queryParameterNames && callback.queryParameter("iss") != PLAN_ISSUER)
            throw PlanFailure("ChatGPT 授权来源不匹配")
        if ("error" in callback.queryParameterNames) throw PlanFailure("未完成 ChatGPT 授权，原连接保持不变")
        val clientId = if ("client_id" in callback.queryParameterNames) callback.queryParameter("client_id") else registeredClient
        if (clientId == null || !clientId.matches(Regex("oaiapp_[a-zA-Z0-9_-]{1,256}")) ||
            registeredClient != null && registeredClient != clientId) throw PlanFailure("ChatGPT 注册信息缺失或不匹配")
        val code = callback.queryParameter("code")?.takeIf { it.length in 1..4096 && it.all { c -> c.code in 33..126 } }
            ?: throw PlanFailure("ChatGPT 授权码无效")
        return PlanCode(clientId, code, verifier, redirect, nonce)
    }

    private fun Socket.answer(accepted: Boolean) {
        val status = if (accepted) "200 OK" else "400 Bad Request"
        val message = if (accepted) "已收到授权回调，请返回 AAH Studio 查看登录结果。" else "未接受此回调，请返回 AAH Studio。"
        try {
            getOutputStream().write(("HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nContent-Security-Policy: default-src 'none'\r\n" +
                "Connection: close\r\n\r\n$message").toByteArray())
        } catch (_: IOException) { /* A closed browser tab cannot turn a callback into authorization. */ }
    }

    override fun close() = socket.close()
}
