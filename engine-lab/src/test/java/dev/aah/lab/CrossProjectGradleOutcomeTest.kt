package dev.aah.lab

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CrossProjectGradleOutcomeTest {
    private fun root(id: String) = StudioProjectRoot(id, "同名工程", "content://fixture/$id", "$id@20")
    private val a = root("aaaaaaaa")
    private val b = root("bbbbbbbb")
    private val task = StudioTaskRecord(StudioTaskScope(TaskMode.PROJECT, a.uri, "", ""), "test then list",
        run = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST))
    private fun ref(id: String, root: StudioProjectRoot = b) =
        StudioGradleJobRef(id, root.uri, task.changeId, root.id, root.grantGeneration)
    private fun test(state: String, filter: String = "") =
        GradleOutcomeStatus("test", listOf(":core:test"), filter, state, state, null, "detail")
    private val list = GradleOutcomeStatus("list", emptyList(), "", "succeeded", "succeeded", null, "")

    @Test fun laterDiscoveryDoesNotHideAnotherRootsLateTestFailure() = runBlocking {
        val record = task.copy(gradleJobs = listOf(ref("other", a), ref("selected"), ref("discover")))
        val called = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val hold = runCatching {
            record.crossProjectGradleOutcome(b, { id ->
                called += id
                if (id == "selected") test("failed") else list
            }, { it }) { id, _ -> failed += id }
        }.exceptionOrNull()
        assertTrue(hold is TaskHold && hold.phase == RunPhase.REVIEW)
        assertTrue(hold?.message.orEmpty().contains(b.id))
        assertEquals(listOf("discover", "selected"), called)
        assertEquals(listOf("selected"), failed)
    }

    @Test fun exactRetryWinsButOtherFilterAndRootAreIndependent() = runBlocking {
        val record = task.copy(gradleJobs = listOf(ref("older"), ref("otherFilter"), ref("fresh"),
            ref("differentProject", a), ref("list")))
        val states = mapOf("older" to test("failed", "A"), "otherFilter" to test("failed", "B"),
            "fresh" to test("succeeded", "A"), "list" to list)
        val failed = mutableListOf<String>()
        assertTrue(runCatching {
            record.crossProjectGradleOutcome(b, states::get, { it }) { id, _ -> failed += id }
        }.exceptionOrNull() is TaskHold)
        assertEquals(listOf("otherFilter"), failed)
        val passed = states + ("otherFilter" to test("succeeded", "B"))
        val outcome = record.crossProjectGradleOutcome(b, passed::get, { it }) { _, _ -> fail() }
        assertTrue(outcome.orEmpty().contains("--tests A") && outcome.orEmpty().contains("--tests B"))
    }

    @Test fun lateFailureRedactsItsDiagnosticBeforeItLeavesTheProject() = runBlocking {
        val record = task.copy(gradleJobs = listOf(ref("failed")))
        val hold = runCatching {
            record.crossProjectGradleOutcome(b, { test("failed").copy(message = "fixture-secret") },
                { it }, { it.replace("fixture-secret", "[redacted]") }) { _, _ -> }
        }.exceptionOrNull()
        assertTrue(hold is TaskHold && hold.message.orEmpty().contains("[redacted]"))
        assertFalse(hold?.message.orEmpty().contains("fixture-secret"))
    }

    @Test fun diagnosticIsRedactedBeforeClippingWithoutChainingTheOriginalFailure() = runBlocking {
        val record = task.copy(gradleJobs = listOf(ref("failed")))
        val key = "fixture-only-long-value"
        val diagnostic = "x".repeat(165) + key
        val hold = runCatching {
            record.crossProjectGradleOutcome(b, { test("failed").copy(message = diagnostic) },
                { it }, { redactTaskText(it, key) }) { _, _ -> }
        }.exceptionOrNull() as TaskHold
        assertEquals(RunPhase.REVIEW, hold.phase)
        assertTrue(hold.message.orEmpty().contains("[credential]"))
        assertFalse(hold.stackTraceToString().contains("fixture-only"))
        assertNull(hold.cause)
        assertTrue(hold.stackTrace.any { it.methodName.contains("summarizeGradleJobs") })
    }

    @Test fun singleProjectAlsoRedactsBeforeLimitingTheDiagnostic() = runBlocking {
        val key = "fixture-only-long-value"
        val record = task.copy(gradleJobs = listOf(StudioGradleJobRef("failed", a.uri, task.changeId)))
        val hold = runCatching {
            record.selectGradleOutcome(a.uri, { redactTaskText(it, key) }) {
                test("failed").copy(message = "x".repeat(165) + key + "y".repeat(200))
            }
        }.exceptionOrNull() as TaskHold
        val message = hold.message.orEmpty()
        assertTrue(message.endsWith("[credential]yyy"))
        assertFalse(message.contains("fixture-only"))
    }

    @Test fun onlyExactGrantAndPostEditRefsMayCountAndUnknownCannotProveCompletion() = runBlocking {
        val changed = task.copy(run = task.run!!.withFacts(crossProjectFact(b.id, "lastJobBeforeEdit") to "boundary"),
            gradleJobs = listOf(ref("old"), ref("boundary"), ref("former", b.copy(grantGeneration = "former")),
                ref("new")))
        val called = mutableListOf<String>()
        val hold = runCatching { changed.crossProjectGradleOutcome(b, { id ->
            called += id
            null as GradleOutcomeStatus?
        }, { it }) { _, _ -> fail() } }.exceptionOrNull()
        assertTrue(hold is TaskHold && hold.message.orEmpty().contains(b.id))
        assertEquals(listOf("new"), called)
        assertNull(changed.crossProjectGradleOutcome(a, { list }, { it }) { _, _ -> fail() })
        assertEquals("已列出 Gradle 任务", changed.crossProjectGradleOutcome(b, { list }, { it }) { _, _ -> fail() })
    }
}
