package dev.aah.lab

import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Only the external project files and the Android Gradle worker are simulated. */
class StudioGradleResubmissionTest {
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://project", "https://example.org", "model")
    private val store = StudioTaskStore(Files.createTempDirectory("gradle-retest").resolve("task.json").toFile())
    private val run = StudioRun(RunKind.MODEL, "test", ApprovalMode.AUTO).withFacts("needsTests" to "true")
    private var execution = StudioTaskExecution(store, store.start(StudioTaskRecord(scope, "change", run = run)))
        .also { check(it.claim()) }
    private val state get() = requireNotNull(execution.record.run)
    private val args = buildJsonObject { put("operation", "test"); put("tasks", buildJsonArray { add(":core:test") }) }
    private val jobs = mutableMapOf<String, String>()
    private var source = "v1"
    private var failSubmit = false
    private var interruptSubmit = false
    private var returnedJob: String? = null
    private var lookup: (String) -> String? = { jobs[it] }
    private var patchResult = ProjectPatchResult()
    private var failWrite = false
    private val tools = object : SampleTools {
        override suspend fun startGradleJob(operation: String, tasks: List<String>, testFilter: String): String {
            val id = "job-${jobs.size + 1}"
            execution.recordGradleJob(id, requireNotNull(scope.target), operation = operation)
            jobs[id] = "running"
            if (interruptSubmit) throw CancellationException("interrupted")
            check(!failSubmit) { "launch uncertain" }
            return buildJsonObject { put("job_id", returnedJob ?: id); put("state", "submitted") }.toString()
        }

        override suspend fun gradleJobStatus(id: String, waitSeconds: Int) = buildJsonObject {
            put("job_id", id); put("state", jobs.getValue(id))
            put("tests", 1); put("failures", 0); put("errors", 0); put("skipped", 0)
        }.toString()

        override fun applyProjectPatch(edits: List<ProjectPatchEdit>) = patchResult.encode()

        override fun writeFile(path: String, content: String): String {
            check(!failWrite) { "write uncertain" }
            source = content
            return "saved"
        }
    }

    private fun entry(): suspend (String, JsonObject) -> String {
        val ledger = StudioToolLedger(execution, StudioDevelopment(execution), {}, { redactTaskText(it) }) { lookup(it) }
        return EngineSession.workflowDispatch(TaskMode.PROJECT, tools, false, true, emptyList(),
            ledger.coordinator().actor(), {}, ledger::after) { name, input ->
            ledger.before(name, input, studioDigest(source), null)
        }
    }

    private fun write(content: String) = buildJsonObject { put("path", "app/src/main/A.kt"); put("content", content) }
    private fun status(job: String) = buildJsonObject { put("job_id", job) }

    private suspend fun held(action: suspend () -> Unit) {
        val error = runCatching { action() }.exceptionOrNull()
        assertTrue("Expected review, got $error", error is TaskHold && error.phase == RunPhase.REVIEW)
    }

    @Test fun lateResultDoesNotPassNewSourceButTheSameTestCanBeSubmittedAgain() = runBlocking {
        val call = entry()
        call("gradle_start_job", args)
        call("write_file", write("v2"))
        jobs["job-1"] = "succeeded"
        call("gradle_job_status", status("job-1"))
        assertEquals("未运行测试", missingDelivery(state))
        call("gradle_start_job", args)
        assertEquals(2, jobs.size)
        call("gradle_job_status", status("job-1"))
        assertNull(state.fact("tests"))
        jobs["job-2"] = "succeeded"
        call("gradle_job_status", status("job-2"))
        assertNull(missingDelivery(state))
        held { call("gradle_start_job", args) }
        held { call("write_file", write("v2")) }
        assertEquals(2, jobs.size)
        assertTrue(state.pending.isEmpty())
    }

    @Test fun waitForKnownTerminalStateAcrossRestartAndKeepPendingOnInterruption() = runBlocking {
        val start = entry()
        start("gradle_start_job", args)
        start("write_file", write("v2"))
        execution = StudioTaskExecution(store, requireNotNull(store.load()))
        val resumed = entry()
        for (status in listOf(null, "unavailable", "running", "awaiting_approval", "cancelled", "interrupted")) {
            lookup = { status }
            held { resumed("gradle_start_job", args) }
        }
        lookup = { error("worker unavailable") }
        held { resumed("gradle_start_job", args) }
        assertEquals(1, jobs.size)
        lookup = { "failed" }
        interruptSubmit = true
        val error = runCatching { resumed("gradle_start_job", args) }.exceptionOrNull()
        assertTrue(error is CancellationException && error !is TaskHold)
        assertEquals(2, jobs.size)
        resumed("write_file", write("v3"))
        execution = StudioTaskExecution(store, requireNotNull(store.load()))
        interruptSubmit = false
        held { entry()("gradle_start_job", args) }
        assertEquals(listOf("gradle_start_job"), state.pending.values.toList())
        assertEquals(2, jobs.size)
    }

    @Test fun failedRelaunchCannotReuseAnEarlierSuccessfulSubmission() = runBlocking {
        val call = entry()
        call("gradle_start_job", args)
        jobs["job-1"] = "succeeded"
        call("write_file", write("v2"))
        failSubmit = true
        assertTrue(runCatching { call("gradle_start_job", args) }.exceptionOrNull() is WorkflowToolFailure)
        failSubmit = false
        jobs["job-2"] = "failed"
        call("write_file", write("v3"))
        held { call("gradle_start_job", args) }
        assertEquals(2, jobs.size)
    }

    @Test fun noOpAndUncertainWritesDoNotUnlockAnotherLaunch() = runBlocking {
        val call = entry()
        call("gradle_start_job", args)
        jobs["job-1"] = "succeeded"
        call("gradle_job_status", status("job-1"))
        call("write_file", write("v1"))
        assertNull(missingDelivery(state))
        held { call("gradle_start_job", args) }
        failWrite = true
        assertTrue(runCatching { call("write_file", write("v2")) }.exceptionOrNull() is WorkflowToolFailure)
        assertEquals("未运行测试", missingDelivery(state))
        held { call("gradle_start_job", args) }
        assertEquals(1, jobs.size)
    }

    @Test fun aPartialPatchRequiresAtLeastOneConfirmedChangeBeforeRetesting() = runBlocking {
        val call = entry()
        call("gradle_start_job", args)
        jobs["job-1"] = "failed"
        for (changed in listOf(false, true)) {
            val patch = buildJsonObject {
                put("edits", buildJsonArray {
                    if (changed) add(buildJsonObject { put("path", "A.kt"); put("expected", "old"); put("content", "new") })
                    add(buildJsonObject { put("path", "B.kt"); put("expected", "old"); put("content", "new") })
                })
            }
            patchResult = ProjectPatchResult(changed = if (changed) listOf("A.kt") else emptyList(),
                failure = ProjectPatchFailure("B.kt", "interrupted", false, mayHaveChanged = true))
            assertTrue(runCatching { call("apply_project_patch", patch) }.exceptionOrNull() is WorkflowToolFailure)
            if (changed) call("gradle_start_job", args) else held { call("gradle_start_job", args) }
        }
        assertEquals(2, jobs.size)
    }

    @Test fun manualRetryKeepsTheGuardWithoutInheritingTests() = runBlocking {
        val call = entry()
        call("gradle_start_job", args)
        jobs["job-1"] = "succeeded"
        call("gradle_job_status", status("job-1"))
        assertNotNull(state.fact("tests"))
        execution.finish(StudioTaskStatus.FAILED)
        execution = StudioTaskExecution(store, store.start(execution.record.retryRecord()))
        assertTrue(execution.claim())
        val retry = entry()
        held { retry("gradle_start_job", args) }
        retry("gradle_job_status", status("job-1"))
        assertNull(state.fact("tests"))
        retry("write_file", write("v2"))
        retry("gradle_start_job", args)
        assertEquals(2, jobs.size)
    }

    @Test fun evictedListingDoesNotInvalidateTheNextTestLaunchReceipt() = runBlocking {
        val call = entry()
        for (index in 1..7) {
            call("gradle_start_job", JsonObject(args + ("test_filter" to JsonPrimitive("sample.Test$index"))))
            jobs["job-$index"] = if (index == 1) "failed" else "succeeded"
        }
        call("gradle_start_job", buildJsonObject { put("operation", "list") })
        jobs["job-8"] = "succeeded"
        call("gradle_start_job", args)
        jobs["job-9"] = "succeeded"
        execution = StudioTaskExecution(store, requireNotNull(store.load()))
        val refs = execution.record.gradleJobs.map { it.jobId }
        assertEquals((1..7).map { "job-$it" } + "job-9", refs)
        assertFalse(execution.record.hasGradleHistoryGap(null))
        val outcome = runCatching { execution.record.selectGradleOutcome(scope.target!!) { id ->
            GradleOutcomeStatus("test", listOf(":core:test"), id, jobs.getValue(id), jobs.getValue(id), null, "")
        } }.exceptionOrNull()
        assertTrue(outcome is TaskHold && "job-1" in outcome.message.orEmpty())
        val resumed = entry()
        held { resumed("gradle_start_job", args) }
        resumed("write_file", write("v2"))
        resumed("gradle_start_job", args)
        assertEquals("job-10", execution.record.gradleJobs.last().jobId)
        assertTrue(execution.record.isCurrentGradleJob("job-10"))
        held { resumed("gradle_start_job", args) }
    }

    @Test fun anOldIdInASubmissionReplyDoesNotUnlockAnotherLaunch() = runBlocking {
        val call = entry()
        call("gradle_start_job", args)
        jobs["job-1"] = "succeeded"
        val filtered = JsonObject(args + ("test_filter" to JsonPrimitive("sample.Second")))
        returnedJob = "job-1"
        call("gradle_start_job", filtered)
        jobs["job-2"] = "succeeded"
        call("write_file", write("v2"))
        held { call("gradle_start_job", filtered) }
        assertEquals(2, jobs.size)
    }
}
