package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.AgentEngineKind
import dev.aah.lab.EngineSession
import dev.aah.lab.ProviderSettings
import dev.aah.lab.TaskMode
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okio.Buffer
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real Rust process, SAF project edits, and on-device build. Only the Responses endpoint is scripted. */
@RunWith(AndroidJUnit4::class)
class ProjectRecoveryDeviceTest {
    @Test fun upgradesLegacyApkOnceWithoutInferringSourceOrTestHistory() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("projectRecovery") == "true")
        ProjectRecoveryFixture.open().use { fixture ->
            runBlocking {
                fixture.tools.replaceInFile(RECOVERY_COUNTER_PATH, RECOVERY_BEFORE, RECOVERY_AFTER)
                fixture.tools.buildApk()
            }
            fixture.verifyLegacyArchive()
        }
    }

    @Test fun retriesOne502WithoutRepeatingTheSavedEdit() = checkRecovery(Scenario.SINGLE_502)

    @Test fun continuesAfterExhaustedRetriesAndBuildsASignedApk() = checkRecovery(Scenario.RECOVER_NEXT_TURN)

    @Test fun persistent502StopsAfterOneContinuation() = checkRecovery(Scenario.PERSISTENT_502)

    @Test fun kotlinRecoversWithoutReplayingASavedEdit() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("projectRecovery") == "true")
        runBlocking {
            for (scenario in Scenario.entries) {
                ProjectRecoveryFixture.open().use { fixture ->
                    val token = UUID.randomUUID().toString()
                    val responses = RecoveryResponses(token, scenario)
                    val settings = ProviderSettings("https://fixture.invalid", "deepseek-flash", token)
                    val client = OkHttpClient.Builder().addInterceptor { chain ->
                        val req = chain.request()
                        val body = Buffer().apply { requireNotNull(req.body).writeTo(this) }
                        val mock = responses.answer(req.url.encodedPath, req.method, req.header("Authorization"), body.readUtf8())
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(mock.status.split(" ")[1].toInt())
                            .message("Recovery test").body((mock.getBody()?.readByteString() ?: okio.ByteString.EMPTY)
                                .toResponseBody(mock.headers["Content-Type"]?.toMediaType())).build()
                    }.build()
                    ProjectRecoveryTools.provider(settings, TaskMode.PROJECT, client).use { provider ->
                        val result = withTimeout(if (scenario.buildsApk) 480_000L else 90_000L) {
                            EngineSession(fixture.app, AgentEngineKind.KOTLIN).run(provider = provider, tools = fixture.tools,
                                workspace = fixture.workspace, log = {}, task = "Fix the counter in this Android project.",
                                mode = TaskMode.PROJECT, authorizeTool = { _, _ -> })
                        }
                        assertNull(responses.problem.get())
                        assertEquals(scenario.status, result.status)
                        assertEquals(scenario.totalRequests, provider.requestCount)
                        assertEquals(scenario.totalFailures, responses.failures.get())
                        assertEquals(1, fixture.editCalls.get())
                        assertTrue(RECOVERY_AFTER in fixture.tools.readFile(RECOVERY_COUNTER_PATH))
                        assertEquals(if (scenario.buildsApk) 1 else 0, fixture.buildCalls.get())
                        if (scenario.buildsApk) fixture.assertSignedApk() else assertNull(fixture.artifact.get())
                    }
                }
            }
        }
    }

    private fun checkRecovery(scenario: Scenario) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("projectRecovery") == "true")
        runBlocking {
            ProjectRecoveryFixture.open().use { fixture ->
                val token = UUID.randomUUID().toString()
                val responses = RecoveryResponses(token, scenario)
                val logs = CopyOnWriteArrayList<String>()
                MockWebServer().use { server ->
                    server.dispatcher = responses
                    server.start(InetAddress.getByName("127.0.0.1"), 0)
                    val result = withTimeout(if (scenario.buildsApk) 480_000L else 90_000L) {
                        EngineSession(fixture.app).run("http://127.0.0.1:${server.port}", token, fixture.tools,
                            fixture.workspace, { event ->
                                logs.add(event)
                                android.util.Log.i("AAHRecoveryTest", "${scenario.name}: $event")
                            }, authorizeTool = { _, _ -> },
                            task = "Fix the counter in this Android project.",
                            mode = TaskMode.PROJECT, allowTransportContinuation = { responses.lastResponseWas502 })
                    }
                    assertNull("Unexpected model request: ${responses.problem.get()}", responses.problem.get())
                    assertEquals("Engine events: ${logs.joinToString()}", scenario.status, result.status)
                    assertEquals(scenario.totalRequests, server.requestCount)
                    assertEquals(scenario.totalFailures, responses.failures.get())
                    assertEquals(1, logs.count { it == "Codex 线程已建立" })
                    assertEquals(1, fixture.editCalls.get())
                    val source = fixture.tools.readFile(RECOVERY_COUNTER_PATH)
                    assertTrue(RECOVERY_AFTER in source)
                    assertFalse(source.contains("value + 1 + 1"))
                    if (scenario.buildsApk) {
                        assertEquals(1, fixture.buildCalls.get())
                        assertTrue(fixture.reports.joinToString(), fixture.reports.any { it.contains(JUNIT_PASSED) })
                        fixture.assertSignedApk()
                    } else {
                        assertEquals(0, fixture.buildCalls.get())
                        assertNull(fixture.artifact.get())
                    }
                }
            }
        }
    }

    private enum class Scenario(val totalFailures: Int, val totalRequests: Int, val continues: Boolean,
        val buildsApk: Boolean, val status: String) {
        SINGLE_502(1, 3, false, false, "completed"),
        RECOVER_NEXT_TURN(3, 6, true, true, "completed"),
        PERSISTENT_502(6, 7, true, false, "failed"),
    }

    private class RecoveryResponses(private val token: String, private val scenario: Scenario) : Dispatcher() {
        private var round = 0
        private var editReceipt: String? = null
        val failures = AtomicInteger()
        val problem = AtomicReference<String?>()
        @Volatile var lastResponseWas502 = false
            private set

        override fun dispatch(request: RecordedRequest) =
            answer(request.path, request.method, request.getHeader("Authorization"), request.body.readUtf8())

        @Synchronized fun answer(path: String?, method: String?, auth: String?, body: String): MockResponse = try {
            check(path == "/responses" && method == "POST" &&
                auth == "Bearer $token") { "Invalid endpoint, method or authorization" }
            val input = JSONObject(body).getJSONArray("input")
            round++
            check(round <= scenario.totalRequests) { "Retry budget exceeded (request $round)" }
            val continued = input.toString().contains("Continue the original task")
            check(continued == (scenario.continues && round > 4)) { "Unexpected continuation state on request $round" }
            if (round == 1) {
                sse(tool("edit", "replace_in_file", JSONObject().put("path", RECOVERY_COUNTER_PATH)
                    .put("old_text", RECOVERY_BEFORE).put("new_text", RECOVERY_AFTER)))
            } else {
                val receipt = requireNotNull(receipt(input, "edit")) { "Request $round omitted the saved edit receipt" }
                check(RECOVERY_AFTER in receipt) { "Request $round reported an unsuccessful edit" }
                check(editReceipt == null || receipt == editReceipt) { "Saved edit receipt changed during recovery" }
                editReceipt = receipt
                when {
                    round <= scenario.totalFailures + 1 -> {
                        lastResponseWas502 = true
                        failures.incrementAndGet()
                        MockResponse().setResponseCode(502).setHeader("Retry-After", "0")
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"error":{"message":"Temporary fixture gateway failure"}}""")
                    }
                    scenario.buildsApk && round == scenario.totalFailures + 2 -> sse(tool("build", "build_apk", JSONObject()))
                    else -> {
                        if (scenario.buildsApk) {
                            val buildReceipt = requireNotNull(receipt(input, "build")) { "Missing build receipt" }
                            check(JUNIT_PASSED in buildReceipt && RECOVERY_APP_ID in buildReceipt) { "Build did not pass JUnit and sign an APK" }
                        }
                        sse(JSONObject().put("type", "message").put("id", "msg_recovered").put("role", "assistant")
                            .put("content", JSONArray().put(JSONObject().put("type", "output_text")
                                .put("text", "Recovery fixture finished.").put("annotations", JSONArray()))))
                    }
                }
            }
        } catch (error: Exception) {
            lastResponseWas502 = false
            problem.compareAndSet(null, error.message ?: error.javaClass.simpleName)
            MockResponse().setResponseCode(400)
        }

        private fun receipt(input: JSONArray, call: String): String? = (0 until input.length()).asSequence()
            .mapNotNull(input::optJSONObject)
            .firstOrNull { it.optString("type") == "function_call_output" && it.optString("call_id") == "call_$call" }
            ?.opt("output")?.toString()

        private fun tool(call: String, name: String, arguments: JSONObject): JSONObject = JSONObject()
            .put("type", "function_call").put("id", "fc_$call").put("name", name)
            .put("arguments", arguments.toString()).put("call_id", "call_$call")

        private fun sse(item: JSONObject): MockResponse {
            lastResponseWas502 = false
            item.put("status", "completed")
            fun response(status: String, output: JSONArray) = JSONObject().put("id", "resp_recovery_$round")
                .put("object", "response").put("created_at", 1).put("model", "deepseek-flash")
                .put("status", status).put("output", output)
            fun event(type: String, body: JSONObject): String = "event: $type\ndata: ${body.put("type", type)}\n\n"
            val stream = event("response.created", JSONObject().put("response", response("in_progress", JSONArray()))) +
                event("response.output_item.added", JSONObject().put("output_index", 0)
                    .put("item", JSONObject(item.toString()).put("status", "in_progress"))) +
                event("response.output_item.done", JSONObject().put("output_index", 0).put("item", item)) +
                event("response.completed", JSONObject().put("response", response("completed", JSONArray().put(item))))
            return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(stream)
        }
    }

    private companion object { const val JUNIT_PASSED = "Tests run: 1, Failures: 0" }
}
