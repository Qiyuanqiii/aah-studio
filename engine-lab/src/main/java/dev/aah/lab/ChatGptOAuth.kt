package dev.aah.lab

import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

private const val TOKEN_URL = "$PLAN_ISSUER/api/accounts/oauth/token"
private const val REVOKE_URL = "$PLAN_ISSUER/api/accounts/oauth/revoke"
private const val JWKS_URL = "$PLAN_ISSUER/.well-known/jwks.json"
private const val MAX_JSON = 1_048_576L

internal class PlanTokens(val access: String, val refresh: String, val expires: Long, val scopes: Set<String>) {
    val authorized get() = PLAN_SCOPE in scopes && "resource.invoke" in scopes && access.isNotEmpty()
}

internal class PlanIdentity(val subject: String, val email: String?, val tokens: PlanTokens)
internal class PlanModel(val profileId: String, val slug: String, val title: String)
internal class PlanExpired(val invalidGrant: Boolean = false) : IOException()

internal fun JsonObject.planText(name: String) =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content

/** OAuth metadata and model discovery are never derived from the BYOK URL or a JWT header. */
internal class ChatGptOAuth(client: OkHttpClient = OkHttpClient(), private val now: () -> Long) {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()

    fun exchange(attempt: PlanCode): PlanIdentity {
        val result = post(TOKEN_URL, "grant_type" to "authorization_code", "client_id" to attempt.clientId,
            "code" to attempt.code, "code_verifier" to attempt.verifier, "redirect_uri" to attempt.redirect,
            "resource" to PLAN_RESOURCE)
        val jwt = requireNotNull(result.planText("id_token"))
        val tokens = tokenSet(result)
        return try {
            val identity = validateIdToken(jwt, attempt, get(JWKS_URL), tokens.access, now())
            val email = identity.planText("email")?.takeIf {
                identity["email_verified"] == JsonPrimitive(true) && it.length <= 256 && it.none(Char::isISOControl)
            }
            PlanIdentity(requireNotNull(identity.planText("sub")), email, tokens)
        } catch (failure: IOException) {
            throw failure
        } catch (_: Exception) {
            throw PlanFailure("ChatGPT 身份验证失败，请检查设备时间并重新登录")
        }
    }

    fun refresh(clientId: String, old: PlanTokens) = tokenSet(post(TOKEN_URL, "grant_type" to "refresh_token",
        "client_id" to clientId, "refresh_token" to old.refresh, "resource" to PLAN_RESOURCE), old)

    private fun tokenSet(response: JsonObject, old: PlanTokens? = null): PlanTokens {
        val scopes = if (old != null && "scope" !in response) old.scopes
            else response.planText("scope").orEmpty().split(' ').filter(String::isNotEmpty).toSet()
        if (old != null) require(old.scopes.containsAll(scopes))
        val access = response.planText("access_token").orEmpty()
        val refresh = response.planText("refresh_token").orEmpty()
        if (access.isEmpty()) {
            require(PLAN_SCOPE !in scopes)
            return PlanTokens("", "", 0L, scopes)
        }
        require(response.planText("token_type").equals("Bearer", true))
        require(access.all { it.code in 33..126 } && refresh.all { it.code in 33..126 })
        if (old != null || "offline_access" in scopes) require(refresh.isNotEmpty())
        val seconds = response.getValue("expires_in").jsonPrimitive.long
        require(seconds in 1..86_400)
        return PlanTokens(access, refresh, now() + seconds, scopes)
    }

    fun models(profileId: String, access: String): List<PlanModel> {
        val catalog = get("$PLAN_RESOURCE/models", access).getValue("models").jsonArray
        return catalog.mapNotNull { value ->
            val entry = value.jsonObject
            if (entry.planText("visibility") != "list") return@mapNotNull null
            val slug = entry.planText("slug")?.takeIf { it.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}")) }
                ?: return@mapNotNull null
            val title = entry.planText("display_name")?.takeIf { it.length <= 128 && it.none(Char::isISOControl) } ?: slug
            PlanModel(profileId, slug, title)
        }.distinctBy { it.slug }.ifEmpty { throw PlanFailure("此 ChatGPT 账户当前没有可选模型") }
    }

    /** The published revocation endpoint is pinned; a metadata change must never redirect a refresh token. */
    fun revoke(clientId: String, refresh: String): Boolean {
        if (refresh.isBlank()) return false
        repeat(2) { attempt ->
            try {
                http.newCall(formRequest(REVOKE_URL, "client_id" to clientId, "token" to refresh,
                    "token_type_hint" to "refresh_token")).execute().use { response ->
                    if (response.code == 200) return true
                    if (response.code !in 500..599) return false
                }
            } catch (_: IOException) { /* Bounded retry, followed by local deletion even when offline. */ }
            if (attempt == 0) Thread.sleep(300)
        }
        return false
    }

    private fun formRequest(url: String, vararg fields: Pair<String, String>): Request {
        val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        return Request.Builder().url(url).post(object : RequestBody() {
            override fun isOneShot() = true
            override fun contentLength() = form.contentLength()
            override fun contentType() = form.contentType()
            override fun writeTo(sink: BufferedSink) = form.writeTo(sink)
        }).build()
    }

    private fun post(url: String, vararg fields: Pair<String, String>) = request(formRequest(url, *fields))
    private fun get(url: String, access: String? = null) = request(Request.Builder().url(url).apply {
        if (access != null) header("Authorization", "Bearer $access")
    }.build())

    private fun request(request: Request): JsonObject = http.newCall(request).execute().use { response ->
        if (response.code == 200) {
            val source = requireNotNull(response.body).source()
            require(!source.request(MAX_JSON + 1))
            return Json.parseToJsonElement(source.readUtf8()).jsonObject
        }
        val error = parsePlanError(response.peekBody(16_384).string())
        if (request.url.toString() == TOKEN_URL) {
            if (error in setOf("invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
                    "refresh_token_invalidated", "refresh_token_reused")) throw PlanExpired(error == "invalid_grant")
            if (error == "invalid_client") throw PlanFailure("ChatGPT 客户端注册无效，请检查应用配置")
            throw PlanFailure("ChatGPT 授权请求失败（HTTP ${response.code}），请稍后重试")
        }
        if (request.url.toString() == JWKS_URL) throw PlanFailure("暂时无法验证 ChatGPT 签名，请稍后重试")
        throw PlanFailure(planErrorMessage(response.code, error))
    }
}

private fun validateIdToken(jwt: String, pending: PlanCode, keys: JsonObject, access: String, now: Long): JsonObject {
    val parts = jwt.split('.')
    require(parts.size == 3 && parts.all { it.matches(Regex("[A-Za-z0-9_-]+")) })
    val decoder = Base64.getUrlDecoder()
    fun decode(value: String) = Json.parseToJsonElement(decoder.decode(value).decodeToString(throwOnInvalidSequence = true)).jsonObject
    val header = decode(parts[0])
    require(header.planText("alg") == "RS256" && "crit" !in header && "b64" !in header)
    val kid = requireNotNull(header.planText("kid"))
    val key = keys.getValue("keys").jsonArray.map { it.jsonObject }.single { it.planText("kid") == kid }
    require(key.planText("kty") == "RSA" && ("alg" !in key || key.planText("alg") == "RS256") &&
        ("use" !in key || key.planText("use") == "sig"))
    fun number(field: String) = BigInteger(1, decoder.decode(requireNotNull(key.planText(field))))
    val n = number("n")
    val e = number("e")
    require(n.bitLength() in 2048..8192 && e >= BigInteger.valueOf(3) && e.bitLength() <= 31 && e.testBit(0))
    val verifier = Signature.getInstance("SHA256withRSA")
    verifier.initVerify(KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e)))
    verifier.update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
    require(verifier.verify(decoder.decode(parts[2])))
    val body = decode(parts[1])
    val audience = body["aud"]
    val expected = JsonPrimitive(pending.clientId)
    require(audience == expected || audience is JsonArray && audience.singleOrNull() == expected)
    require("azp" !in body || body["azp"] == expected)
    require(body.planText("iss") == PLAN_ISSUER && body.planText("nonce") == pending.nonce && body.planText("sub") != null)
    fun time(field: String) = body.getValue(field).jsonPrimitive.also { require(!it.isString) }.long
    val expiry = time("exp")
    val issued = time("iat")
    require(expiry > now && issued in 1..(now + 5) && issued < expiry && ("nbf" !in body || time("nbf") <= now + 5))
    if ("at_hash" in body) {
        val hash = MessageDigest.getInstance("SHA-256").digest(access.toByteArray(Charsets.US_ASCII))
        require(body.planText("at_hash") == Base64.getUrlEncoder().withoutPadding().encodeToString(hash.copyOf(16)))
    }
    return body
}
