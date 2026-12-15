package dev.aah

import android.graphics.Bitmap
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.AgentEngineKind
import dev.aah.lab.AgentExtensionTool
import dev.aah.lab.CodexProvider
import dev.aah.lab.EngineSession
import dev.aah.lab.ModelReasoningEffort
import dev.aah.lab.ProviderSettings
import dev.aah.lab.RunResult
import dev.aah.lab.SampleTools
import dev.aah.lab.TaskMode
import dev.aah.lab.ToolApprovalDenied
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

internal fun interface FixtureChild {
    suspend fun run(instruction: String): RunResult
}

/** All requests terminate in a test interceptor. No user model, saved project, or screenshot is read. */
@RunWith(AndroidJUnit4::class)
class DualEngineBoundaryDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings = ProviderSettings("https://fixture.invalid/v1", "replay", "test-only")
    private val noTools = object : SampleTools {}

    @Before fun optedIn() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("aahDual") == "true")
    }

    private fun both(test: suspend (AgentEngineKind, File) -> Unit) = runBlocking {
        AgentEngineKind.entries.forEach { engine ->
            val root = Files.createTempDirectory(app.filesDir.toPath(), "boundaries-").toFile()
            try { withTimeout(45_000) { test(engine, root) } } finally { root.deleteRecursively() }
        }
    }

    private fun provider(allowed: Set<String>, replay: Interceptor): CodexProvider =
        ProjectRecoveryTools.scopedProvider(settings, allowed, OkHttpClient.Builder().addInterceptor(replay).build())

    private fun call(name: String, arguments: JSONObject = JSONObject()) =
        JSONObject().put("type", "function_call").put("name", name).put("id", "fc_1")
            .put("call_id", "call_1").put("arguments", arguments.toString())

    private fun answer(text: String) = JSONObject().put("type", "message").put("id", "msg_1")
        .put("role", "assistant").put("content", JSONArray().put(JSONObject().put("type", "output_text")
            .put("text", text).put("annotations", JSONArray())))

    private fun Interceptor.Chain.payload() = JSONObject(Buffer().apply {
        requireNotNull(request().body).writeTo(this)
    }.readUtf8())

    @Test fun projectRulesAndQuotaStaySeparateFromTheUsersFiles() = both { engine, root ->
        val payloads = CopyOnWriteArrayList<JSONObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            payloads.add(chain.payload())
            val item = if (payloads.size == 1) call("list_files") else answer("checked")
            eventStream(chain.request(), item, payloads.size)
        }.build()
        val shared = AtomicInteger(20)
        val tools = object : SampleTools {
            override fun listFiles(): String {
                shared.set(2) // Another task using the same allocation finished meanwhile.
                return "file_marker.kt"
            }
        }
        val partial = listOf("device_status", "read_task_progress", "install_project_apk").map { name ->
            AgentExtensionTool(name, "Test capability.",
                Json.parseToJsonElement("""{"type":"object","properties":{},"additionalProperties":false}""").jsonObject) {
                error("Unrequested operation")
            }
        }
        val enabled = setOf("list_files", "gradle_start_job") + partial.map { it.name }
        ProjectRecoveryTools.measuredProvider(settings, TaskMode.PROJECT, enabled, client, 7) {}.use { connection ->
            val result = EngineSession(app, engine, shared::get).run(provider = connection, mode = TaskMode.PROJECT,
                tools = tools, workspace = root, log = {}, model = settings.model, task = "user_marker",
                extensionTools = partial, enableGradleJobs = true,
                restrictedTools = enabled, projectInstructions = "repository_marker", runtimeInstructions = "host_marker",
                authorizeTool = { name, _ -> assertEquals("list_files", name) })
            assertEquals("checked", result.message)
            assertEquals(2, connection.requestCount)
        }
        assertEquals(2, payloads.size)
        payloads.forEachIndexed { round, request ->
            val offered = request.getJSONArray("tools")
            assertEquals(enabled, (0 until offered.length()).map { offered.getJSONObject(it).getString("name") }.toSet())
            val input = request.getJSONArray("input")
            val items = (0 until input.length()).map(input::getJSONObject)
            val rules = items.filter { it.optString("role") == "developer" }.joinToString()
            val user = items.filter { it.optString("role") == "user" }.joinToString()
            assertTrue("host_marker" in rules)
            assertTrue("user_marker" in user && "repository_marker" in user)
            assertFalse("user_marker" in rules || "repository_marker" in rules || "file_marker" in rules)
            assertEquals(round == 1, "file_marker" in input.toString())
            if (engine == AgentEngineKind.KOTLIN) {
                assertFalse(request.has("instructions"))
                for (hidden in listOf("apply_project_patch", "initialize_project", "build_apk", "gradle_job_status",
                    "verify_project_ui", "update_task_progress", "request_plan_review", "search_browser")) {
                    assertFalse(hidden in rules)
                }
                assertTrue("including this request is at most ${if (round == 0) 7 else 2}." in rules)
            } else {
                assertFalse("including this request is at most" in rules)
            }
        }
    }

    @Test fun denialStopsBeforeWritingOrContinuing() = both { engine, root ->
        val attempts = AtomicInteger()
        val tools = object : SampleTools {
            override fun writeFile(path: String, content: String): String {
                attempts.incrementAndGet()
                return "unexpected"
            }
        }
        val enabled = setOf("write_file")
        provider(enabled) { chain ->
            val item = call("write_file", JSONObject().put("path", "main.kt").put("content", "val a = 1"))
            eventStream(chain.request(), item, 1)
        }.use { connection ->
            val failure = runCatching {
                EngineSession(app, engine).run(provider = connection, tools = tools, workspace = root, log = {},
                    task = "Edit main.kt.", model = settings.model, restrictedTools = enabled,
                    authorizeTool = { _, _ -> throw ToolApprovalDenied("denied") })
            }.exceptionOrNull()
            assertTrue("$engine should propagate denial, got $failure", failure is ToolApprovalDenied)
            assertEquals(1, connection.requestCount)
            assertEquals(0, attempts.get())
        }
    }

    @Test fun disallowedFunctionNeverReachesApproval() = both { engine, root ->
        var approvals = 0
        provider(setOf("read_file")) { chain ->
            eventStream(chain.request(), call("write_file", JSONObject().put("path", "file.txt").put("content", "x")), 1)
        }.use { connection ->
            val result = EngineSession(app, engine).run(provider = connection, tools = noTools, workspace = root,
                log = {}, task = "Observe only.", model = settings.model, restrictedTools = setOf("read_file"),
                authorizeTool = { _, _ -> approvals++ })
            assertEquals("failed", result.status)
            assertEquals(0, approvals)
            assertEquals(1, connection.requestCount)
        }
    }

    @Test fun passesHistoryAndSyntheticImageWithoutEnablingTools() = both { engine, root ->
        val bytes = ByteArrayOutputStream()
        Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xff7b55e7.toInt())
            compress(Bitmap.CompressFormat.PNG, 100, bytes)
            recycle()
        }
        val image = "data:image/png;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        val history = listOf("user" to "prior_question", "assistant" to "prior_reply").map { (role, text) ->
            val type = if (role == "user") "input_text" else "output_text"
            Json.parseToJsonElement("""{"type":"message","role":"$role","content":[{"type":"$type","text":"$text"}]}""").jsonObject
        }
        val received = CompletableDeferred<JSONObject>()
        provider(emptySet()) { chain ->
            received.complete(chain.payload())
            eventStream(chain.request(), answer("observed"), 1)
        }.use { connection ->
            val result = EngineSession(app, engine).run(provider = connection, tools = noTools, workspace = root,
                log = {}, task = "Inspect this image.", model = settings.model, restrictedTools = emptySet(),
                imageInput = image, restoredItems = history, authorizeTool = { _, _ -> fail("unexpected approval") })
            assertEquals("observed", result.message)
            val body = received.await()
            val input = body.getJSONArray("input").toString()
            assertTrue("History missing for $engine", "prior_question" in input && "prior_reply" in input)
            assertTrue("Image missing for $engine", "input_image" in input && image in input.replace("\\/", "/"))
            assertEquals(0, body.getJSONArray("tools").length())
            assertFalse(body.getBoolean("store"))
            assertEquals(1, connection.requestCount)
            if (engine == AgentEngineKind.KOTLIN) assertTrue(runCatching { connection.endpoint }.isFailure)
        }
    }

    @Test fun extensionAndRepairUseTheOriginalTurn() = both { engine, root ->
        val stages = mutableListOf<String>()
        val extension = AgentExtensionTool("inspect_build", "Read a build report.",
            Json.parseToJsonElement("""{"type":"object","properties":{},"additionalProperties":false}""").jsonObject) {
            stages.add("action")
            "extension_receipt"
        }
        val enabled = setOf(extension.name)
        val round = AtomicInteger()
        provider(enabled) { chain ->
            val input = chain.payload().getJSONArray("input").toString()
            val n = round.incrementAndGet()
            val item = when {
                n == 1 -> call(extension.name)
                n == 2 && "extension_receipt" in input -> answer("first_reply")
                n == 3 && "extension_receipt" in input && "verify_again" in input -> answer("rechecked").put("id", "msg_2")
                else -> throw IOException("Missing receipt or repair prompt")
            }
            eventStream(chain.request(), item, n)
        }.use { connection ->
            var reviews = 0
            val result = EngineSession(app, engine).run(provider = connection, tools = noTools, workspace = root,
                log = {}, task = "Inspect the build.", model = settings.model, restrictedTools = enabled,
                extensionTools = listOf(extension), continueRepair = { if (++reviews == 1) "verify_again" else null },
                authorizeTool = { name, _ -> stages.add(name) })
            assertEquals("rechecked", result.message)
            assertEquals(listOf(extension.name, "action"), stages)
            assertEquals(2, reviews)
            assertEquals(3, connection.requestCount)
        }
    }

    @Test fun parallelChildrenKeepSeparateHistoriesAndReturnInTaskOrder() = both { engine, root ->
        val session = EngineSession(app, engine)
        val barrier = CyclicBarrier(2)
        val markers = listOf("subtask_alpha", "subtask_beta")
        val starts = CopyOnWriteArrayList<String>()
        val extension = StudioWorkflowFixture.research(app) { task ->
            provider(emptySet()) { chain ->
                val input = chain.payload().getJSONArray("input").toString()
                if (markers.filter { it in input } != listOf(task)) throw IOException("Histories crossed")
                // Both model requests must be in flight before either can complete.
                barrier.await(12, TimeUnit.SECONDS)
                eventStream(chain.request(), answer("result_$task"), 1)
            }.use { connection ->
                session.run(provider = connection, tools = noTools, workspace = root, task = task,
                    model = settings.model, restrictedTools = emptySet(), log = starts::add,
                    authorizeTool = { _, _ -> fail("unexpected child approval") })
            }
        }
        val response = extension.execute(Json.parseToJsonElement(
            JSONObject().put("tasks", JSONArray(markers)).toString()
        ).jsonObject)
        val results = JSONObject(response).getJSONArray("results")
        assertEquals(2, results.length())
        markers.forEachIndexed { i, task ->
            val result = results.getJSONObject(i)
            assertEquals("completed", result.getString("status"))
            assertEquals("result_$task", result.getString("message"))
        }
        val rust = starts.count { "启动 Codex app-server" in it }
        val kotlin = starts.count { "AAH 回合已开始" in it }
        assertEquals(if (engine == AgentEngineKind.CODEX) 2 else 0, rust)
        assertEquals(if (engine == AgentEngineKind.KOTLIN) 2 else 0, kotlin)
    }

    @Test fun kotlinBoundsTheFilteredBodyBeforeReservingARequest() = runBlocking {
        val limit = 512 * 1024
        val configured = ProviderSettings(settings.base, settings.model, settings.key, ModelReasoningEffort.HIGH, 256000)
        val sizes = mutableListOf<Int>()
        var reject = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer().apply { requireNotNull(chain.request().body).writeTo(this) }
            sizes += buffer.size.toInt()
            assertTrue(buffer.size <= limit)
            val sent = JSONObject(buffer.readUtf8())
            assertEquals("high", sent.getJSONObject("reasoning").getString("effort"))
            assertEquals(256000, sent.getInt("max_output_tokens"))
            assertTrue("current_task" in sent.getJSONArray("input").toString())
            val response = eventStream(chain.request(), answer("checked"), sizes.size)
            if (reject) response.newBuilder().code(413).message("Content Too Large").build() else response
        }.build()
        ProjectRecoveryTools.measuredProvider(configured, TaskMode.CODE, emptySet(), client, 8) {}.use { connection ->
            suspend fun submit(padding: Int, image: String? = null): RunResult {
                val prior = Json.parseToJsonElement(answer("/".repeat(padding)).toString()).jsonObject
                return EngineSession(app, AgentEngineKind.KOTLIN).run(provider = connection, tools = noTools,
                    workspace = app.cacheDir, log = {}, model = configured.model, task = "current_task",
                    restrictedTools = emptySet(), restoredItems = listOf(prior), imageInput = image,
                    authorizeTool = { _, _ -> fail("unexpected approval") })
            }
            assertEquals("completed", submit(0).status)
            val room = limit - sizes.single()
            assertEquals("completed", submit(room).status)
            assertEquals(limit, sizes.last())
            // This request fits before model settings are applied. Only the repacked one may leave.
            assertEquals("completed", submit(room + 1).status)
            assertTrue(sizes.last() < limit)
            assertEquals("failed", submit(0, "data:image/jpeg;base64," + "A".repeat(limit)).status)
            assertEquals(3, sizes.size)
            assertEquals(3, connection.requestCount)
            reject = true
            assertEquals("failed", submit(0).status)
            assertEquals(4, sizes.size)
            assertEquals(4, connection.requestCount)
        }
    }

    @Test fun kotlinLocalOverflowOnContinuationSupersedesThePreviousRelayError() = runBlocking {
        for (incomplete in listOf(false, true)) {
            val errors = mutableListOf<String>()
            val sizes = mutableListOf<Int>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                sizes += requireNotNull(chain.request().body).contentLength().toInt()
                val first = sizes.size == 1
                val stream = eventStream(chain.request(), answer("fixture"), sizes.size, !first && incomplete)
                if (first || incomplete) stream else stream.newBuilder().code(503).message("Unavailable").build()
            }.build()
            ProjectRecoveryTools.provider(settings, TaskMode.PROJECT, client) { errors.add(it) }.use { connection ->
                suspend fun run(padding: Int) = EngineSession(app, AgentEngineKind.KOTLIN).run(
                    provider = connection, tools = noTools, mode = TaskMode.PROJECT, workspace = app.cacheDir,
                    log = {}, task = "task", model = settings.model, restrictedTools = emptySet(),
                    imageInput = "data:image/jpeg;base64," + "A".repeat(padding),
                    authorizeTool = { _, _ -> error("unexpected approval") })
                // Calibrate the body on the actual transport, leaving room for the first request
                // but not the required prompt appended after a retry or output-limit response.
                assertEquals("completed", run(0).status)
                val result = run(512 * 1024 - sizes.single() - 128)
                assertEquals("failed", result.status)
                assertTrue("512 KiB" in result.message && "未发送" in result.message)
                assertEquals(result.message, errors.last())
                assertFalse(connection.canContinueAfterTransportFailure())
                assertEquals(if (incomplete) 2 else 4, sizes.size)
                assertEquals(sizes.size, connection.requestCount)
            }
        }
    }

    @Test fun kotlinCancellationReleasesInFlightModelConnection() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Boolean>()
        provider(emptySet()) { chain ->
            started.complete(Unit)
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(10)
            cancelled.complete(chain.call().isCanceled())
            throw IOException("End of cancellation probe")
        }.use { connection ->
            withTimeout(8_000) {
                val job = launch {
                    EngineSession(app, AgentEngineKind.KOTLIN).run(provider = connection, tools = noTools,
                        workspace = app.cacheDir, log = {}, task = "Wait.", model = settings.model,
                        restrictedTools = emptySet(), authorizeTool = { _, _ -> fail("unexpected approval") })
                }
                started.await()
                job.cancelAndJoin()
                assertTrue(cancelled.await())
                assertEquals(1, connection.requestCount)
            }
        }
    }
}
