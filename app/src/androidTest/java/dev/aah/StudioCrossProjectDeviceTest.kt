package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.AgentEngineKind
import dev.aah.lab.EngineSession
import dev.aah.lab.ProviderSettings
import dev.aah.lab.RunResult
import dev.aah.lab.TaskMode
import dev.aah.lab.ToolApprovalDenied
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

private typealias TargetDispatch = suspend (String, String, JsonObject) -> JsonObject

/** Real SAF files and Android-hosted JUnit, with model calls fully intercepted. */
@RunWith(AndroidJUnit4::class)
class StudioCrossProjectDeviceTest {
    private val ids = mapOf("project-a" to "Fixture A", "project-b" to "Fixture B")
    private val aId = ids.keys.first()
    private val bId = ids.keys.last()
    private val permitted = setOf("replace_in_file", "test_project")

    @Test fun editsAndTestsIdenticalPathsInTwoRealProjectDirectories() = runBlocking {
        enableFixture()
        ProjectRecoveryFixture.open().use { a ->
            ProjectRecoveryFixture.open().use { b ->
                b.tools.replaceInFile(RECOVERY_TEST_PATH, "assertEquals(3, increment(2))", "assertEquals(4, increment(2))")
                val originalA = a.sources()
                val originalB = b.sources()
                assertEquals(originalA[RECOVERY_COUNTER_PATH], originalB[RECOVERY_COUNTER_PATH])
                val approved = mutableListOf<Pair<String, String>>()
                val receipts = mutableListOf<Triple<String, String, JsonObject>>()
                val scoped = route(a, b, approved = { id, tool -> approved += id to tool })
                val fake = stream(
                    call("editA", "replace_in_file", aId, 1), call("testA", "test_project", aId),
                    call("editB", "replace_in_file", bId, 2), call("testB", "test_project", bId),
                    answer("Both independent tests ran."),
                ) { step, wire ->
                    val tool = wire.getValue("tools").jsonArray.map(JsonElement::jsonObject)
                        .single { it["name"] == JsonPrimitive("replace_in_file") }
                    val param = tool.getValue("parameters").jsonObject.getValue("properties").jsonObject
                        .getValue("project_id").jsonObject
                    assertEquals(ids.keys, param.getValue("enum").jsonArray.map { it.jsonPrimitive.content }.toSet())
                    if (step in 2..3) {
                        assertTrue(RECOVERY_AFTER in a.sources().getValue(RECOVERY_COUNTER_PATH))
                        assertEquals(originalB, b.sources())
                    }
                    if (step >= 4) {
                        assertTrue(RECOVERY_AFTER in a.sources().getValue(RECOVERY_COUNTER_PATH))
                        assertTrue("Int = value + 2" in b.sources().getValue(RECOVERY_COUNTER_PATH))
                    }
                }
                val result = runTask(a, fake, scoped) { id, name, receipt -> receipts += Triple(id, name, receipt) }
                assertEquals(RunResult("completed", "Both independent tests ran."), result)
                val expected = listOf(aId to "replace_in_file", aId to "test_project",
                    bId to "replace_in_file", bId to "test_project")
                assertEquals(expected, approved)
                assertEquals(expected, receipts.map { it.first to it.second })
                receipts.forEach { (_, name, receipt) ->
                    assertEquals(JsonPrimitive(true), receipt["success"])
                    if (name == "test_project") {
                        val payload = receipt.getValue("contentItems").jsonArray.single().jsonObject.getValue("text")
                            .jsonPrimitive.content.let { Json.parseToJsonElement(it).jsonObject }
                        assertEquals("passed", payload.getValue("status").jsonPrimitive.content)
                        assertEquals(1, payload.getValue("tests_run").jsonPrimitive.int)
                    }
                }
                assertEquals(1, a.editCalls.get())
                assertEquals(2, b.editCalls.get()) // one setup change and one dispatched change
                assertEquals(1, a.testCalls.get())
                assertEquals(1, b.testCalls.get())
                assertEquals(originalA - RECOVERY_COUNTER_PATH, a.sources() - RECOVERY_COUNTER_PATH)
                assertEquals(originalB - RECOVERY_COUNTER_PATH, b.sources() - RECOVERY_COUNTER_PATH)
            }
        }
    }

    @Test fun invalidIdsDenialAndWithdrawnAdmissionCannotWriteEitherProject() = runBlocking {
        enableFixture()
        ProjectRecoveryFixture.open().use { a ->
            ProjectRecoveryFixture.open().use { b ->
                val beforeA = a.sources()
                val beforeB = b.sources()
                val approvals = mutableListOf<Pair<String, String>>()
                val approve: (String, String) -> Unit = { id, name -> approvals += id to name }
                for (id in listOf(null, "unregistered-project")) {
                    val result = runTask(a, stream(call("wrong", "replace_in_file", id, 1)),
                        route(a, b, approved = approve))
                    assertEquals("failed", result.status)
                }
                assertTrue("Invalid IDs must not request approval", approvals.isEmpty())
                val denied = runCatching {
                    runTask(a, stream(call("denied", "replace_in_file", bId, 1)),
                        route(a, b, deny = true, approved = approve))
                }
                assertTrue(denied.exceptionOrNull() is ToolApprovalDenied || denied.getOrNull()?.status == "failed")
                assertEquals(listOf(bId to "replace_in_file"), approvals)
                val rejected = mutableListOf<JsonObject>()
                runTask(a, stream(call("late", "replace_in_file", aId, 1), answer("No change was admitted.")),
                    route(a, b, expired = true, approved = approve)) { _, _, receipt -> rejected += receipt }
                assertEquals(JsonPrimitive(false), rejected.single()["success"])
                assertEquals(listOf(bId to "replace_in_file", aId to "replace_in_file"), approvals)
                assertEquals(beforeA, a.sources())
                assertEquals(beforeB, b.sources())
                assertEquals(0, a.editCalls.get() + b.editCalls.get())
            }
        }
    }

    @Test fun singleProjectStillUsesItsOriginalToolShape() = runBlocking {
        enableFixture()
        ProjectRecoveryFixture.open().use { a ->
            val fake = stream(call("legacy", "replace_in_file", null, 1), answer("Original tool shape.")) { _, wire ->
                val tool = wire.getValue("tools").jsonArray.map(JsonElement::jsonObject)
                    .single { it["name"] == JsonPrimitive("replace_in_file") }
                assertFalse("project_id" in tool.getValue("parameters").jsonObject.getValue("properties").jsonObject)
            }
            assertEquals(RunResult("completed", "Original tool shape."), runTask(a, fake, null))
            assertEquals(1, a.editCalls.get())
        }
    }

    private fun enableFixture() {
        assumeTrue("Use a disposable, separately granted Android workspace.",
            InstrumentationRegistry.getArguments().getString("studioCrossProject") == "true")
    }

    private fun call(id: String, name: String, project: String?, add: Int? = null): JsonObject = buildJsonObject {
        put("type", "function_call"); put("id", "fc_$id"); put("call_id", "call_$id"); put("name", name)
        put("arguments", buildJsonObject {
            if (project != null) put("project_id", project)
            if (add != null) {
                put("path", RECOVERY_COUNTER_PATH)
                put("old_text", RECOVERY_BEFORE)
                put("new_text", "fun increment(value: Int): Int = value + $add")
            }
        }.toString())
    }

    private fun answer(text: String) = buildJsonObject {
        put("type", "message"); put("role", "assistant")
        put("content", buildJsonArray { add(buildJsonObject { put("type", "output_text"); put("text", text) }) })
    }

    private fun stream(vararg frames: JsonObject, inspect: (Int, JsonObject) -> Unit = { _, _ -> }): OkHttpClient {
        val next = AtomicInteger()
        return OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = error("No external DNS in this test")
        }).addInterceptor { chain ->
            val request = chain.request()
            assertEquals("offline-cross-project.invalid", request.url.host)
            val payload = okio.Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
            val index = next.getAndIncrement()
            inspect(index + 1, Json.parseToJsonElement(payload).jsonObject)
            val frame = buildJsonObject {
                put("type", "response.completed")
                put("response", buildJsonObject { put("output", JsonArray(listOf(frames[index]))) })
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Offline fixture")
                .body("data: $frame\n\n".toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
    }

    private fun route(a: ProjectRecoveryFixture, b: ProjectRecoveryFixture,
        deny: Boolean = false, expired: Boolean = false, approved: (String, String) -> Unit): TargetDispatch {
        val dispatchers = mapOf(aId to a.tools, bId to b.tools).mapValues { (id, tools) ->
            StudioCrossProjectDeviceBridge.dispatcher(tools, permitted, expired) { name, _, _ ->
                approved(id, name)
                if (deny) throw ToolApprovalDenied("Fixture user declined")
                Unit
            }
        }
        return { id, name, args ->
            suspendCoroutineUninterceptedOrReturn { dispatchers.getValue(id).invoke(name, args, it) }
        }
    }

    private suspend fun runTask(anchor: ProjectRecoveryFixture, client: OkHttpClient, dispatch: TargetDispatch?,
        receipt: (String, String, JsonObject) -> Unit = { _, _, _ -> }): RunResult {
        val settings = ProviderSettings("https://offline-cross-project.invalid/v1", "fixture-model", "fixture-key-only")
        ProjectRecoveryTools.provider(settings, TaskMode.PROJECT, client).use { provider ->
            return EngineSession(anchor.app, AgentEngineKind.KOTLIN).run(
                tools = anchor.tools, workspace = anchor.workspace, log = {}, task = "Test the disposable projects.",
                model = "fixture-model", mode = TaskMode.PROJECT, provider = provider, restrictedTools = permitted,
                projectIds = if (dispatch == null) emptyMap() else ids,
                projectToolNames = if (dispatch == null) emptyMap() else ids.mapValues { permitted },
                dispatchProjectTool = dispatch?.let { actual -> { id, name, args ->
                    actual(id, name, args).also { receipt(id, name, it) }
                } },
            ) { _, _ -> }
        }
    }
}
