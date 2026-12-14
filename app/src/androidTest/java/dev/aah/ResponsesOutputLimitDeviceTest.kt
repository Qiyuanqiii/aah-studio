package dev.aah

import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import android.util.Xml
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.AgentEngineKind
import dev.aah.lab.EngineSession
import dev.aah.lab.ModelReasoningEffort
import dev.aah.lab.ModelVault
import dev.aah.lab.ProviderSettings
import dev.aah.lab.SampleTools
import dev.aah.lab.TaskMode
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

@RunWith(AndroidJUnit4::class)
class ResponsesOutputLimitDeviceTest {
    @Test fun continuesInTheSameThreadWithoutExecutingTheTruncatedWrite() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("aahOutputLimit") == "true")
        runBlocking {
            for (engine in AgentEngineKind.entries) {
                verifyOutputRecovery(engine, ProviderSettings(DEEPSEEK, MODEL, TEST_KEY), "high", 256_000)
                verifyOutputRecovery(engine, ProviderSettings(DEEPSEEK, MODEL, TEST_KEY, ModelReasoningEffort.DEFAULT, null), null, null)
            }
        }
    }

    @Test fun upgradesPreviousModelDefaultsAndPreservesExplicitSettings() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("aahOutputLimit") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "model-defaults-${UUID.randomUUID()}-"
        val isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(prefix + name, mode)
        }
        val vault = ModelVault(isolated)
        val legacy = JSONObject().put("base", DEEPSEEK).put("model", MODEL).put("key", TEST_KEY)
        try {
            ProjectRecoveryTools.saveLegacyModelSettings(isolated, legacy)
            assertDeepSeekDefaults(requireNotNull(vault.load()))

            legacy.put("reasoningEffort", "DEFAULT")
            ProjectRecoveryTools.saveLegacyModelSettings(isolated, legacy)
            assertDeepSeekDefaults(requireNotNull(vault.load()))

            vault.save(ProviderSettings(DEEPSEEK, MODEL, TEST_KEY, ModelReasoningEffort.DEFAULT, null))
            val saved = requireNotNull(vault.load())
            assertEquals(ModelReasoningEffort.DEFAULT, saved.reasoningEffort)
            assertNull(saved.maxOutputTokens)

            legacy.put("reasoningEffort", "LOW").put("maxOutputTokens", 4096)
            ProjectRecoveryTools.saveLegacyModelSettings(isolated, legacy)
            val custom = requireNotNull(vault.load())
            assertEquals(ModelReasoningEffort.LOW, custom.reasoningEffort)
            assertEquals(4096, custom.maxOutputTokens)

            val external = ProviderSettings("https://api.deepseek.com.example.test", MODEL, TEST_KEY)
            assertEquals(ModelReasoningEffort.DEFAULT, external.reasoningEffort)
            assertNull(external.maxOutputTokens)
        } finally {
            app.deleteSharedPreferences(prefix + "encrypted_model_settings")
        }
    }

    private fun assertDeepSeekDefaults(settings: ProviderSettings) {
        assertEquals(ModelReasoningEffort.HIGH, settings.reasoningEffort)
        assertEquals(256_000, settings.maxOutputTokens)
        assertEquals(TEST_KEY, settings.key)
    }

    private suspend fun verifyOutputRecovery(engine: AgentEngineKind, settings: ProviderSettings, wireEffort: String?, outputTokens: Int?) {
        ProjectRecoveryFixture.open().use { fixture ->
            val upstream = OutputLimitedResponse(wireEffort, outputTokens)
            val writes = mutableListOf<String>()
            val tools = object : SampleTools by fixture.tools {
                override fun writeFile(path: String, content: String): String {
                    writes.add(content)
                    return fixture.tools.writeFile(path, content)
                }
            }
            val logs = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor(upstream).build()
            ProjectRecoveryTools.provider(settings, TaskMode.PROJECT, client) { Log.i("AAHOutputTest", it) }.use { provider ->
                val result = withTimeout(45_000) {
                    EngineSession(fixture.app, engine).run(
                        provider = provider, tools = tools, workspace = fixture.workspace, log = { event ->
                            logs.add(event)
                            Log.i("AAHOutputTest", event)
                        },
                        task = "Create and finish a standalone SVG asset in this Android project.",
                        model = settings.model, mode = TaskMode.PROJECT,
                        prepareOutputContinuation = provider::prepareOutputContinuation,
                        authorizeTool = { _, _ -> },
                    )
                }
                assertEquals(logs.joinToString("\n"), "completed", result.status)
                assertEquals(4, provider.requestCount)
                assertEquals(if (engine == AgentEngineKind.CODEX) 1 else 0, logs.count { it == "Codex 线程已建立" })
                assertEquals(1, logs.count { "正在原会话分段续作" in it })
            }
            assertEquals(listOf(BASE, FINAL), writes)
            assertTrue(fixture.tools.readFile(PATH).contains(FINAL))
        }
    }

    @Test fun savesPelicanAnimationWithConfiguredDeepSeek() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("aahLiveSvg") == "true")
        val forceTruncation = arguments.getString("aahLiveTruncate") == "true"
        runBlocking {
            ProjectRecoveryFixture.open().use { fixture ->
                val settings = requireNotNull(ModelVault(fixture.app).load()) { "请先保存 DeepSeek 模型配置" }
                require(URI(settings.base).host.equals("api.deepseek.com", ignoreCase = true) &&
                    settings.model == ProviderSettings.DEFAULT_MODEL) { "此实测需要官方 deepseek-flash" }
                val first = AtomicBoolean(forceTruncation)
                val sent = AtomicInteger()
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    val request = chain.request()
                    val number = sent.incrementAndGet()
                    val adjusted = if (first.getAndSet(false)) {
                        val body = requireNotNull(request.body)
                        val bytes = Buffer().also(body::writeTo)
                        val limited = JSONObject(bytes.readUtf8()).put("max_output_tokens", 32).toString()
                        request.newBuilder().post(limited.toRequestBody(body.contentType())).build()
                    } else request
                    Log.i("AAHSvgTest", "DeepSeek request $number sent")
                    chain.proceed(adjusted).also { Log.i("AAHSvgTest", "DeepSeek request $number returned HTTP ${it.code}") }
                }.build()
                val logs = mutableListOf<String>()
                ProjectRecoveryTools.provider(settings, TaskMode.PROJECT, client) { Log.i("AAHSvgTest", it) }.use { provider ->
                    provider.start()
                    val result = withTimeout(150_000) {
                        EngineSession(fixture.app).run(
                            provider.endpoint, provider.token, fixture.tools, fixture.workspace, { event ->
                                logs.add(event)
                                Log.i("AAHSvgTest", event)
                            },
                            task = "Create a standalone animated SVG of a pelican riding a bicycle. Save it at $PELICAN_PATH " +
                                "and verify the file. Include visible pedaling or wheel motion. Keep it under 8 KiB and use " +
                                "embedded CSS or SVG animation. Use no script, external references, or separate files.",
                            model = settings.model, mode = TaskMode.PROJECT,
                            restrictedTools = setOf("read_file", "write_file", "replace_in_file"),
                            prepareOutputContinuation = provider::prepareOutputContinuation,
                            authorizeTool = { _, args -> check(args["path"].toString() == "\"$PELICAN_PATH\"") },
                        )
                    }
                    assertEquals(logs.joinToString("\n"), "completed", result.status)
                    if (forceTruncation) assertTrue(logs.any { "正在原会话分段续作" in it })
                }
                val svg = fixture.tools.readFile(PELICAN_PATH)
                checkSvg(svg)
                File(fixture.app.cacheDir, "aah-pelican-bike-proof.svg").writeText(svg)
            }
        }
    }

    private fun checkSvg(svg: String) {
        val parser = Xml.newPullParser().apply { setInput(svg.reader()) }
        var animated = false
        var shapes = 0
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            if (parser.depth == 1) assertEquals("svg", parser.name)
            assertTrue(parser.name !in setOf("script", "foreignObject"))
            if (parser.name in setOf("animate", "animateTransform", "animateMotion")) animated = true
            if (parser.name in setOf("path", "circle", "rect", "ellipse", "polygon", "line")) shapes++
        }
        assertTrue("The asset should contain a scene and animation", shapes > 5 && (animated || "@keyframes" in svg))
    }

    private class OutputLimitedResponse(private val effort: String?, private val outputTokens: Int?) : Interceptor {
        private val requests = AtomicInteger()

        override fun intercept(chain: Interceptor.Chain): Response {
            val incoming = chain.request()
            val bytes = Buffer().also { requireNotNull(incoming.body).writeTo(it) }
            val request = JSONObject(bytes.readUtf8())
            val round = requests.incrementAndGet()
            if (outputTokens == null) assertTrue(!request.has("max_output_tokens"))
            else assertEquals(outputTokens, request.getInt("max_output_tokens"))
            assertEquals(effort, request.optJSONObject("reasoning")?.optString("effort")?.takeIf { it.isNotEmpty() })
            val input = request.getJSONArray("input").toString()
            if (round >= 2) assertTrue("The completed tool result must remain in context", input.contains("call_svg_base"))
            val body = when (round) {
                1 -> if (outputTokens == null) events(round, write("base", BASE)) else
                    (": " + "x".repeat(1020) + "\n\n").repeat(5120) + events(round, write("base", BASE))
                2 -> events(round, write("discarded", "<svg>discarded</svg>"), incomplete = true)
                3 -> {
                    assertTrue(input.contains("exceeded its single-response output limit"))
                    assertTrue("The uncommitted output must stay out of history", !input.contains("call_svg_discarded"))
                    events(round, write("final", FINAL))
                }
                4 -> events(round, JSONObject().put("id", "msg_svg").put("type", "message").put("role", "assistant")
                    .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", "SVG saved.")
                        .put("annotations", JSONArray()))))
                else -> error("Unexpected model request $round")
            }
            return Response.Builder().request(incoming).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("text/event-stream".toMediaType())).build()
        }

        private fun write(id: String, content: String): JSONObject = JSONObject().put("type", "function_call")
            .put("id", "fc_svg_$id").put("call_id", "call_svg_$id").put("name", "write_file")
            .put("arguments", JSONObject().put("path", PATH).put("content", content).toString())

        private fun events(round: Int, item: JSONObject, incomplete: Boolean = false): String {
            fun event(type: String, value: JSONObject) = "event: $type\ndata: ${value.put("type", type)}\n\n"
            fun response(status: String, output: JSONArray) = JSONObject().put("id", "resp_svg_$round")
                .put("object", "response").put("created_at", 1).put("model", "deepseek-flash")
                .put("status", status).put("output", output)
            val running = JSONObject(item.toString()).put("status", "in_progress")
            item.put("status", "completed")
            val terminal = response(if (incomplete) "incomplete" else "completed", JSONArray().put(item))
            if (incomplete) terminal.put("incomplete_details", JSONObject().put("reason", "max_output_tokens"))
            return event("response.created", JSONObject().put("response", response("in_progress", JSONArray()))) +
                event("response.output_item.added", JSONObject().put("output_index", 0).put("item", running)) +
                event("response.output_item.done", JSONObject().put("output_index", 0).put("item", item)) +
                event(if (incomplete) "response.incomplete" else "response.completed", JSONObject().put("response", terminal))
        }
    }

    private companion object {
        const val DEEPSEEK = "https://api.deepseek.com"
        const val MODEL = "deepseek-flash"
        const val TEST_KEY = "fixture-only"
        const val PATH = "app/src/main/assets/recover.svg"
        const val PELICAN_PATH = "app/src/main/assets/pelican-bike.svg"
        const val BASE = "<svg xmlns=\"http://www.w3.org/2000/svg\"><title>Draft</title></svg>"
        const val FINAL = "<svg xmlns=\"http://www.w3.org/2000/svg\"><title>Finished bicycle</title></svg>"
    }
}
