package dev.aah

import dev.aah.lab.R

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import dev.aah.lab.AgentEngineKind
import dev.aah.lab.ModelVault
import dev.aah.lab.ProviderSettings
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only the remote Responses stream is scripted. Both engines use the normal queue, service and runner. */
class StudioQueueProjectDeviceTest : StudioUiFixture() {
    @Test fun nativeKotlinQueue() = exercise(AgentEngineKind.KOTLIN)
    @Test fun upstreamCodexQueue() = exercise(AgentEngineKind.CODEX)
    @Test fun nativeKotlinLongTask() = exercise(AgentEngineKind.KOTLIN, longTask = true)
    @Test fun upstreamCodexLongTask() = exercise(AgentEngineKind.CODEX, longTask = true)

    private val source = "package $RECOVERY_APP_ID\n\n$RECOVERY_BEFORE\n"
    private fun changed(i: Int) = source.replace(RECOVERY_BEFORE, "$RECOVERY_BEFORE + ${i + 1}")
    private fun tests(i: Int) = """
        package $RECOVERY_APP_ID
        import org.junit.Assert.assertEquals
        import org.junit.Test
        class CounterTest {
            @Test fun advancesCounter() = assertEquals(${i + 3}, increment(2))
        }
    """.trimIndent() + "\n"

    private fun requireDisposableProfile(flag: String = "studioQueueProject") {
        assumeTrue("Use only a disposable emulator.", args.getString(flag) == "true")
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
    }

    private fun seed(fixture: StudioQueueProjectFixture) {
        instrumentation.runOnMainSync { fixture.requireFixtureRoots() }
        for (i in 0..1) fixture.seed(i, RECOVERY_APP_ID, RECOVERY_COUNTER_PATH, source, changed(i),
            RECOVERY_TEST_PATH, tests(i))
    }

    @Test fun interruptedWriteCanBeCheckedButCannotBeReplayed() {
        requireDisposableProfile()
        check(ModelVault(app).load() == null)
        val fixture = StudioQueueProjectFixture(app) { error("Unexpected model request") }
        val title = "核对次工程中断的补丁"
        try {
            seed(fixture)
            fixture.interruptAfterWrite(title, RECOVERY_COUNTER_PATH, changed(1))
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                click(app.getString(R.string.studio_home_tasks))
                click(title)
                find("核对更改")
                assertFalse(current().any { it.matches("核对并继续") })
                activity.onActivity { fixture.resume(false) }
                assertEquals("REVIEW", fixture.phaseWhenIdle())
                click("核对更改")
                find("$RECOVERY_COUNTER_PATH · 与预期内容一致")
                capture("pending-write-review")
                assertEquals(1, JSONObject(fixture.state()).getJSONObject("pending").length())
                assertEquals(source, fixture.read(0, RECOVERY_COUNTER_PATH))
                assertEquals(changed(1), fixture.read(1, RECOVERY_COUNTER_PATH))
            }
        } finally {
            instrumentation.runOnMainSync { fixture.close() }
        }
    }

    private fun exercise(engine: AgentEngineKind, longTask: Boolean = false) {
        requireDisposableProfile(if (longTask) "studioLongTask" else "studioQueueProject")
        if (longTask) check(app.contentResolver.persistedUriPermissions.isEmpty() &&
            app.filesDir.resolve("workspace").listFiles().isNullOrEmpty())
        fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val vault = ModelVault(app)
        val connection = listOf(prefs("encrypted_model_settings"), prefs("encrypted_chatgpt_accounts"))
        check(connection.all { it.all.isEmpty() } && vault.load() == null) { "Requires an empty test profile" }
        val approval = prefs("studio-approval")
        val priorMode = approval.getString("mode", null)
        val transport = Replay(longTask)
        val fixture = StudioQueueProjectFixture(app, transport::client)
        try {
            if (!longTask) seed(fixture)
            vault.save(ProviderSettings("https://fixture.invalid/v1", "replay", "queue-fixture-only"))
            check(approval.edit().putString("mode", if (longTask) "AUTO" else "FULL").commit())
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                runQueue(engine, activity, fixture, transport)
            }
        } finally {
            instrumentation.runOnMainSync { fixture.close() }
            check(approval.edit().putString("mode", priorMode).commit())
            connection.forEach { check(it.edit().clear().commit()) }
        }
    }

    private fun runQueue(engine: AgentEngineKind, activity: ActivityScenario<MainActivity>,
                         fixture: StudioQueueProjectFixture, transport: Replay) {
        fun state() = JSONObject(fixture.state())
        fun receipt(wire: String, id: String): String {
            val input = JSONObject(wire).getJSONArray("input")
            return (0 until input.length()).map(input::getJSONObject).single {
                it.optString("type") == "function_call_output" && it.optString("call_id") == id
            }.get("output").toString()
        }
        fun await(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 150_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                transport.failure.get()?.let { throw AssertionError("Replay failed at $label", it) }
                if (condition()) return
                SystemClock.sleep(100)
            }
            error("$engine · $label · ${transport.count} requests · ${state()}")
        }
        fun idle(phase: String) {
            await(phase) { fixture.phaseWhenIdle() != null }
            assertEquals("${transport.count} requests · ${state()}", phase, fixture.phaseWhenIdle())
            assertEquals(engine.name, state().getString("engine"))
            if (!transport.longTask) fixture.assertReleased()
        }
        fun submit(text: String) {
            val turn = fixture.prepare(engine.name, text)
            activity.onActivity { turn.run() }
        }
        fun prompt(): String {
            await("decision") { fixture.prompt() != null || fixture.phaseWhenIdle() != null }
            return checkNotNull(fixture.prompt()) { "Expected a prompt: ${state()}" }
        }
        if (transport.longTask) {
            // Legal progress fields whose former double-escaped resume text exceeded 12,288 characters.
            val title = "Resume ${engine.name} after throttling"
            val todos = JSONArray(List(10) { JSONObject().put("text", "\\".repeat(150) + "todo$it")
                .put("status", "completed") })
            val steps = JSONArray(List(8) { "\\".repeat(210) + "step$it" })
            transport.call("update_task_progress", args = JSONObject().put("goal", "Keep progress").put("todos", todos))
            transport.call("request_plan_review", args = JSONObject().put("summary", "Review progress").put("steps", steps))
            transport.throttle()
            val turn = fixture.prepareCode(engine.name, title)
            activity.onActivity { turn.run() }
            assertTrue(fixture.review(prompt(), true))
            idle("NETWORK")
            val held = state()
            assertTrue("429" in held.getString("reason"))
            assertEquals(1, held.getInt("attempt"))
            assertEquals(3, held.getInt("requests"))
            assertEquals(3, transport.count)

            click(app.getString(R.string.studio_home_tasks))
            click(title)
            scrollTo("核对并继续")
            transport.call("read_task_progress")
            transport.finish("Progress verified")
            transport.inspect = { round, wire ->
                when (round) {
                    4 -> {
                        val input = JSONObject(wire).getJSONArray("input").toString()
                        assertTrue(title in input && "APPROVED" in input && "read_task_progress" in input)
                    }
                    5 -> {
                        val progress = receipt(wire, "call_4")
                        assertTrue("todo9" in progress && "step7" in progress && "approved" in progress)
                    }
                }
            }
            click("核对并继续")
            idle("DONE")
            val done = state() // Reopening the saved task also verifies the original session and change ID.
            assertEquals(2, done.getInt("attempt"))
            assertEquals(5, done.getInt("requests"))
            assertEquals(5, transport.count)
            assertEquals(held.getInt("limit"), done.getInt("limit"))
            assertTrue(done.getLong("elapsed") >= held.getLong("elapsed"))
            return
        }
        fun interruptAndResume(): Pair<String, String> {
            val original = prompt()
            val prior = transport.count
            fixture.assertSecondaryReserved()
            activity.moveToState(Lifecycle.State.CREATED)
            idle("WAITING")
            activity.moveToState(Lifecycle.State.RESUMED)
            activity.onActivity { fixture.resume(false) }
            val renewed = prompt()
            assertNotEquals(original, renewed)
            assertEquals("No model requests before a fresh decision", prior, transport.count)
            return original to renewed
        }
        fun verifyFiles(a: String, b: String) {
            assertEquals(a, fixture.read(0, RECOVERY_COUNTER_PATH))
            assertEquals(b, fixture.read(1, RECOVERY_COUNTER_PATH))
            for (i in 0..1) assertEquals(tests(i), fixture.read(i, RECOVERY_TEST_PATH))
        }
        fun read(i: Int) = transport.call("read_file", fixture.id(i),
            JSONObject().put("path", RECOVERY_COUNTER_PATH))
        fun patch(i: Int, expected: String) = transport.call("apply_project_patch", fixture.id(i),
            JSONObject().put("edits", JSONArray().put(JSONObject().put("path", RECOVERY_COUNTER_PATH)
                .put("expected", expected).put("content", changed(i)))))

        transport.call("request_plan_review", args = JSONObject().put("summary", "Review both counters")
            .put("steps", JSONArray().put("Read the two sources").put("Run each test")))
        submit("Review the plan for both counters before making changes")
        val (oldPlan, plan) = interruptAndResume()
        assertFalse(fixture.review(oldPlan, true))
        assertTrue(fixture.review(plan, false))
        idle("CANCELLED")
        assertEquals(1, transport.count)
        verifyFiles(source, source)

        transport.call("ask_user_question", args = JSONObject().put("question", "Which check should run first?")
            .put("choices", JSONArray()))
        transport.call("test_project", fixture.id(1))
        submit("Test and fix both counters, keeping the existing tests")
        val (oldQuestion, question) = interruptAndResume()
        assertFalse(fixture.answer(oldQuestion, "stale"))
        assertTrue(fixture.answer(question, "Test the second project first"))
        idle("BUDGET")
        assertEquals(3, transport.count)
        assertEquals(0, state().getInt("repairs"))
        assertEquals("failed", JSONObject(fixture.tests(1)).getString("status"))
        assertNull(fixture.tests(0))
        verifyFiles(source, source)

        read(0)
        patch(0, "stale preimage")
        read(0)
        patch(0, source)
        read(1)
        patch(1, source)
        transport.call("test_project", fixture.id(0))
        transport.call("test_project", fixture.id(1))
        transport.finish()
        transport.inspect = { round, wire ->
            if (round == 6) {
                assertTrue("The provider must see the conflict", "conflict" in receipt(wire, "call_5"))
                assertTrue("未写入，请回读后修正" in state().getString("log"))
                verifyFiles(source, source)
                assertEquals(0, state().getJSONObject("pending").length())
                assertEquals(0, state().getJSONObject("executed").length())
            }
            if (round == 8) verifyFiles(changed(0), source)
        }
        activity.onActivity { fixture.resume(true) }
        idle("DONE")
        assertEquals(12, transport.count)
        verifyFiles(changed(0), changed(1))
        val run = state()
        assertEquals(1, run.getInt("repairs"))
        assertEquals(0, run.getJSONObject("pending").length())
        assertEquals(2, run.getJSONObject("executed").length())
        val ids = run.getJSONArray("touchedProjectIds")
        assertEquals(setOf(fixture.id(0), fixture.id(1)), (0 until ids.length()).map(ids::getString).toSet())
        for (i in 0..1) {
            val receipt = JSONObject(fixture.tests(i))
            assertEquals("passed", receipt.getString("status"))
            assertEquals(1, receipt.getInt("tests_run"))
            assertEquals(0, receipt.getInt("failures"))
        }

        // Changing a restored plan to tests-only invalidates both prompts, even the most recent one.
        transport.call("request_plan_review", args = JSONObject().put("summary", "Review the next change")
            .put("steps", JSONArray().put("Edit the counter")))
        transport.call("test_project", fixture.id(1))
        transport.finish()
        submit("Review the next change before editing the counters")
        val (original, renewed) = interruptAndResume()
        activity.onActivity { fixture.testsOnly() }
        assertFalse(fixture.review(original, true))
        assertFalse(fixture.review(renewed, true))
        idle("DONE")
        assertTrue(state().getBoolean("testsOnly"))
        assertEquals(15, transport.count)
        assertEquals(0, state().getJSONObject("executed").length())
        assertNull(fixture.tests(0))
        assertEquals("passed", JSONObject(fixture.tests(1)).getString("status"))
        verifyFiles(changed(0), changed(1))
    }

    private class Replay(val longTask: Boolean) {
        private val frames = java.util.concurrent.CopyOnWriteArrayList<JSONObject?>()
        private val next = AtomicInteger()
        val count get() = next.get()
        val failure = AtomicReference<Throwable?>()
        @Volatile var inspect: (Int, String) -> Unit = { _, _ -> }

        fun call(name: String, project: String? = null, args: JSONObject = JSONObject()) {
            if (project != null) args.put("project_id", project)
            val id = frames.size + 1
            frames.add(JSONObject().put("type", "function_call").put("id", "fc_$id")
                .put("call_id", "call_$id").put("name", name).put("arguments", args.toString()))
        }

        fun throttle() { frames.add(null) }

        fun finish(text: String = "Reviewed both test receipts") {
            frames.add(JSONObject().put("type", "message").put("id", "msg_done").put("role", "assistant")
                .put("content", JSONArray().put(JSONObject().put("type", "output_text")
                    .put("text", text).put("annotations", JSONArray()))))
        }

        fun client() = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = error("No external DNS in this test")
        }).addInterceptor { chain ->
            val request = chain.request()
            val round = next.incrementAndGet()
            try {
                check(request.url.host == "fixture.invalid")
                val wire = Buffer().apply { requireNotNull(request.body).writeTo(this) }.readUtf8()
                if (!longTask) check("project_id" in wire && "apply_project_patch" in wire)
                inspect(round, wire)
                val frame = frames[round - 1]
                if (frame == null) Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(429).message("Too Many Requests").body("".toResponseBody()).build()
                else eventStream(request, frame, round)
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
                throw IOException("Unexpected replay request $round", error)
            }
        }
    }
}
