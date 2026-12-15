package dev.aah.lab

import java.math.BigInteger
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*

/** Real loopback callback + fresh local RSA key. The interceptor never calls proceed or resolves a remote name. */
internal class ChatGptFixture {
    var time = 1_800_000_000L
    var issued = "oaiapp_local_A"
    var subject = "opaque-a"
    var scopes = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
    var refreshError: String? = null
    var revokeStatus = 200
    var tokenStatus = 200
    var rejectedCodes = 0
    var inferenceStatus = 200
    val launches = mutableListOf<HttpUrl>()
    private lateinit var callbackCode: String
    var mutate: (JsonObject) -> JsonObject = { it }
    var corruptSignature = false
    var response: (Request) -> String = { error("Unexpected inference") }
    lateinit var authorize: HttpUrl
    var localState: JsonObject? = null
    var unreadable = false
    var rejectPlanWrites = false
    var rejectKeyWrites = false
    var selectedKey: ProviderSettings? = null
    var explicitKey = false
    var catalogError: String? = null
    val exchanges = AtomicInteger()
    val refreshes = AtomicInteger()
    val revocations = AtomicInteger()
    val modelLists = AtomicInteger()
    val inferences = AtomicInteger()
    val transport = OkHttpClient.Builder().addInterceptor { handle(it.request()) }.build()
    private val storage = object : PlanStore {
        override fun read(): JsonObject? {
            check(!unreadable) { "Unreadable plan storage" }
            return localState
        }
        override fun write(state: JsonObject) {
            check(!rejectPlanWrites)
            localState = Json.parseToJsonElement(state.toString()).jsonObject
        }
        override val apiKeySelected get() = explicitKey
        override fun selectApiKey(settings: ProviderSettings) {
            check(!rejectKeyWrites)
            selectedKey = settings
            explicitKey = true
        }
        override fun clearApiKeySelection() { explicitKey = false }
    }
    fun reopen() = ChatGptAccounts(storage, { time }, ChatGptOAuth(transport) { time })
    val plans = reopen()

    suspend fun login(
        profileId: String? = null, callback: (String) -> String = { it },
        before: ((URI, String) -> Unit)? = null,
    ): String = coroutineScope {
        var newRegistration = profileId == null
        plans.signIn(profileId) { url ->
            authorize = url
            launches.add(url)
            callbackCode = "single-use-${launches.size}"
            assertEquals("https://auth.openai.com/api/accounts/authorize", url.toString().substringBefore('?'))
            assertEquals("code", url.queryParameter("response_type"))
            assertEquals("S256", url.queryParameter("code_challenge_method"))
            assertEquals(PLAN_RESOURCE, url.queryParameter("resource"))
            assertTrue("chatgpt.tokens.use.direct" in url.queryParameter("scope").orEmpty())
            assertEquals(url.queryParameter("ext_agent_host_id"), localState?.planText("host"))
            assertTrue(url.queryParameter("ext_agent_host_id").orEmpty().startsWith("urn:uuid:"))
            assertFalse("client_secret" in url.queryParameterNames)
            assertNotEquals(url.queryParameter("state"), url.queryParameter("nonce"))
            if (newRegistration) {
                assertEquals("dynamic_agent_client", url.queryParameter("client_id"))
                assertEquals("AAH Studio", url.queryParameter("agent_name_hint"))
            } else {
                assertEquals(issued, url.queryParameter("client_id"))
                assertNull(url.queryParameter("agent_name_hint"))
            }
            val target = URI(requireNotNull(url.queryParameter("redirect_uri")))
            assertEquals("127.0.0.1", target.host)
            assertEquals("/auth/callback", target.path)
            val query = "state=${url.queryParameter("state")}&code=$callbackCode&scope=chatgpt.tokens.use.direct" +
                (if (newRegistration) "&client_id=$issued" else "")
            newRegistration = false
            launch(Dispatchers.IO) {
                before?.invoke(target, query)
                val receipt = send(target, callback(query))
                assertFalse("single-use" in receipt || url.queryParameter("state").orEmpty() in receipt)
                assertTrue("no-store" in receipt)
            }
        }
    }

    fun send(target: URI, query: String, host: String = target.authority, path: String = target.path): String =
        Socket(target.host, target.port).use {
            it.soTimeout = 3_000
            it.getOutputStream().write("GET $path?$query HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray())
            it.getInputStream().bufferedReader().readText()
        }

    fun activation(profile: String): ProviderSettings {
        val catalog = plans.models(profile)
        assertEquals(listOf("fixture", "another"), catalog.map { it.slug })
        val provider = plans.provider(catalog.first())
        plans.select(requireNotNull(provider.chatGpt))
        return requireNotNull(plans.load(true) { error("Never load a key while a plan is selected") })
    }

    private fun identity(): String {
        val header = encode("""{"alg":"RS256","kid":"fixture"}""".toByteArray())
        val body = mutate(buildJsonObject {
            put("iss", PLAN_ISSUER)
            put("aud", JsonArray(listOf(JsonPrimitive(issued))))
            put("sub", subject)
            put("nonce", authorize.queryParameter("nonce"))
            put("exp", time + 3600)
            put("iat", time)
            put("email", "fixture@example.invalid")
            put("email_verified", true)
        })
        val data = "$header.${encode(body.toString().toByteArray())}"
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(pair.private)
            update(data.toByteArray())
        }.sign()
        if (corruptSignature) signature[0] = (signature[0].toInt() xor 1).toByte()
        return "$data.${encode(signature)}"
    }

    private fun handle(req: Request): Response {
        assertTrue(req.url.isHttps)
        fun answer(text: String, status: Int = 200, mime: String = "application/json") = Response.Builder()
            .request(req).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .header("Location", "https://elsewhere.invalid/never-follow")
            .body(text.toResponseBody(mime.toMediaType())).build()
        fun form(): Map<String, String> {
            assertTrue(requireNotNull(req.body).isOneShot())
            assertNull(req.header("Authorization"))
            return Buffer().apply { req.body!!.writeTo(this) }.readUtf8().split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
        }
        return when (req.url.toString()) {
            "$PLAN_ISSUER/api/accounts/oauth/token" -> {
                val body = form()
                assertEquals("POST", req.method)
                assertEquals(issued, body["client_id"])
                assertEquals(PLAN_RESOURCE, body["resource"])
                assertFalse("client_secret" in body)
                val initial = body["grant_type"] == "authorization_code"
                if (initial) {
                    exchanges.incrementAndGet()
                    val verifier = requireNotNull(body["code_verifier"])
                    assertEquals(callbackCode, body["code"])
                    assertEquals(authorize.queryParameter("redirect_uri"), body["redirect_uri"])
                    assertFalse(verifier in authorize.toString())
                    assertEquals(authorize.queryParameter("code_challenge"),
                        encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
                    if (exchanges.get() <= rejectedCodes) return answer("""{"error":"invalid_grant"}""", 400)
                    if (tokenStatus != 200) return answer("""{"error":"private-diagnostic"}""", tokenStatus)
                } else {
                    assertEquals("refresh_token", body["grant_type"])
                    assertEquals("renew-$issued-${refreshes.getAndIncrement()}", body["refresh_token"])
                    assertFalse("scope" in body)
                    refreshError?.let { return answer("""{"error":"$it"}""", 400) }
                }
                answer(buildJsonObject {
                    if (initial) put("id_token", identity())
                    put("token_type", "Bearer")
                    put("expires_in", 3600)
                    put("scope", scopes)
                    put("access_token", "access-$issued-${refreshes.get()}")
                    put("refresh_token", "renew-$issued-${refreshes.get()}")
                }.toString())
            }
            "$PLAN_ISSUER/.well-known/jwks.json" -> {
                assertNull(req.header("Authorization"))
                val key = pair.public as RSAPublicKey
                fun value(n: BigInteger) = encode(n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
                answer("""{"keys":[{"kid":"fixture","kty":"RSA","use":"sig","alg":"RS256","n":"${value(key.modulus)}","e":"${value(key.publicExponent)}"}]}""")
            }
            "$PLAN_RESOURCE/models" -> {
                modelLists.incrementAndGet()
                catalogError?.let { return answer("""{"error":{"code":"$it"}}""", 429) }
                assertEquals("GET", req.method)
                assertEquals("Bearer access-$issued-${refreshes.get()}", req.header("Authorization"))
                answer("""{"models":[{"slug":"fixture","display_name":"Fixture","visibility":"list"},
                    {"slug":"hidden","display_name":"Internal","visibility":"hidden"},
                    {"slug":"another","display_name":"Another","visibility":"list"}]}""")
            }
            "$PLAN_RESOURCE/responses" -> {
                inferences.incrementAndGet()
                assertEquals("POST", req.method)
                assertTrue(requireNotNull(req.body).isOneShot())
                assertEquals("Bearer access-$issued-${refreshes.get()}", req.header("Authorization"))
                answer(response(req), inferenceStatus, mime = "text/event-stream")
            }
            "$PLAN_ISSUER/api/accounts/oauth/revoke" -> {
                revocations.incrementAndGet()
                val state = requireNotNull(localState)
                val profile = state.getValue("profiles").jsonArray.single { it.jsonObject.planText("client") == issued }.jsonObject
                assertNotEquals(profile.planText("id"), if (explicitKey) "api-key" else state.planText("source"))
                assertNotNull(profile.planText("refresh"))
                val body = form()
                assertEquals("refresh_token", body["token_type_hint"])
                assertEquals(issued, body["client_id"])
                assertEquals("renew-$issued-${refreshes.get()}", body["token"])
                answer("", revokeStatus)
            }
            else -> error("Unapproved endpoint")
        }
    }

    private companion object {
        val pair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }
        fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
