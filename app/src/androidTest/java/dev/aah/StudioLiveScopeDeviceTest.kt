package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.AgentEngineKind
import dev.aah.lab.AgentExtensionTool
import dev.aah.lab.EngineSession
import dev.aah.lab.ProviderSettings
import dev.aah.lab.TaskMode
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Both real engines, one disposable SAF project each; no real model, APK build or installation. */
@RunWith(AndroidJUnit4::class)
class StudioLiveScopeDeviceTest {
    @Test fun kotlinKeepsTheEditAndRunsTestsWithoutInstalling() = runFixture(AgentEngineKind.KOTLIN)

    @Test fun codexKeepsTheEditAndRunsTestsWithoutInstalling() = runFixture(AgentEngineKind.CODEX)

    private fun runFixture(engine: AgentEngineKind) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("studioLiveScope") == "true" && args.getString("projectRecovery") == "true")
        runBlocking {
            ProjectRecoveryFixture.open().use { project ->
                val scope = StudioLiveScopeFixture(project.workspace, engine)
                val rounds = AtomicInteger()
                val blockedInstaller = AtomicInteger()
                val testCalls = AtomicInteger()
                val installer = AgentExtensionTool("install_project_apk", "Install the APK", buildJsonObject {
                    put("type", "object"); put("properties", buildJsonObject {})
                    put("required", buildJsonArray {}); put("additionalProperties", false)
                }) {
                    blockedInstaller.incrementAndGet()
                    error("The superseded installation reached its tool implementation")
                }
                val enabled = setOf("replace_in_file", "install_project_apk", "build_apk", "test_project")
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    val req = chain.request()
                    if (req.url.host != "fixture.invalid") throw IOException("Unexpected fixture host")
                    val body = JSONObject(Buffer().apply { requireNotNull(req.body).writeTo(this) }.readUtf8())
                    val round = rounds.incrementAndGet()
                    val input = body.getJSONArray("input")
                    fun receipt(id: String) = (0 until input.length()).asSequence().mapNotNull(input::optJSONObject)
                        .lastOrNull { it.optString("type") == "function_call_output" && it.optString("call_id") == id }
                        ?.optString("output") ?: error("Missing tool receipt: $id")
                    val item = when (round) {
                        1 -> tool("edit", "replace_in_file", JSONObject().put("path", RECOVERY_COUNTER_PATH)
                            .put("old_text", RECOVERY_BEFORE).put("new_text", RECOVERY_AFTER))
                        2 -> {
                            if (RECOVERY_AFTER !in receipt("call_edit")) throw IOException("Missing saved source receipt")
                            tool("install", "install_project_apk")
                        }
                        3 -> {
                            if (receipt("call_install").isBlank()) throw IOException("Missing blocked install receipt")
                            tool("build", "build_apk")
                        }
                        4 -> {
                            if (receipt("call_build").isBlank()) throw IOException("Missing blocked build receipt")
                            tool("test", "test_project")
                        }
                        5 -> {
                            val receipt = receipt("call_test")
                            if (!receipt.contains("\"status\":\"passed\"")) throw IOException("No successful unit test receipt: $receipt")
                            JSONObject().put("type", "message").put("id", "msg_final").put("role", "assistant")
                                .put("content", JSONArray().put(JSONObject().put("type", "output_text")
                                    .put("text", "Unit tests passed without installing.").put("annotations", JSONArray())))
                        }
                        else -> throw IOException("No fixture response $round")
                    }
                    eventStream(req, item, round)
                }.build()
                val settings = ProviderSettings("https://fixture.invalid", "replay", "local-fixture-no-key")
                ProjectRecoveryTools.measuredProvider(settings, TaskMode.PROJECT, enabled, client) {}.use { provider ->
                    val result = withTimeout(300_000) {
                        EngineSession(project.app, engine).run(provider = provider, tools = project.tools, workspace = project.workspace,
                            log = {}, mode = TaskMode.PROJECT, task = "Fix the counter, build an APK, and install it.",
                            model = "replay", restrictedTools = enabled, extensionTools = listOf(installer), toolGate = scope.gate(),
                            currentUserAdjustment = scope::adjustment, admitTool = scope::admit,
                            onToolResult = { name, toolArgs, report ->
                                scope.update(name, toolArgs, report)
                                if (name == "replace_in_file" && report["success"] == JsonPrimitive(true)) {
                                    assertTrue(scope.requestOnlyTests())
                                }
                                if (name == "test_project" && report["success"] == JsonPrimitive(true)) testCalls.incrementAndGet()
                            }, authorizeTool = { _, _ -> })
                    }
                    assertEquals(result.message, "completed", result.status)
                    assertEquals(5, provider.requestCount)
                    assertEquals(1, project.editCalls.get())
                    assertTrue(RECOVERY_AFTER in project.tools.readFile(RECOVERY_COUNTER_PATH))
                    assertEquals(1, testCalls.get())
                    assertEquals(1, project.testCalls.get())
                    assertEquals(0, project.buildCalls.get())
                    assertEquals(0, blockedInstaller.get())
                    assertNull(project.artifact.get())
                }
            }
        }
    }

    private fun tool(id: String, name: String, arguments: JSONObject = JSONObject()) = JSONObject()
        .put("type", "function_call").put("id", "fc_$id").put("call_id", "call_$id")
        .put("name", name).put("arguments", arguments.toString())
}
