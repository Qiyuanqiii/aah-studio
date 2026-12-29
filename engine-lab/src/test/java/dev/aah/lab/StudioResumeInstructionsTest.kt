package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioResumeInstructionsTest {
    @get:Rule val files = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/app", "https://fixture.invalid", "model")

    @Test fun longResumptionKeepsCurrentDecisionsAndRecentReceiptsWithoutTruncatingTheLedger() {
        val id = "current"
        val answer = "按方案二继续 🚀".repeat(80)
        val progress = StudioAgentTaskProgress(
            goal = "\\".repeat(300),
            todos = List(10) { StudioAgentTodo("\\".repeat(159) + it, StudioAgentTodoStatus.COMPLETED) },
            plan = StudioAgentPlan("plan", id, "\\".repeat(300), List(8) { "\\".repeat(219) + it },
                StudioAgentPlanReview.APPROVED),
            question = StudioAgentQuestion("question", id, "采用哪个方案？", emptyList(), StudioAgentAnswer(answer)),
        )
        val receipts = (1..512).associate { "operation-$it" to "write_file · 已执行 $it" }
        val log = "🚀" + "\\\"".repeat(1740) + "最新进展"
        val run = StudioRun(RunKind.MODEL, "App", ApprovalMode.REQUEST, attempt = 24, log = log, executed = receipts)
        val task = StudioTaskRecord(scope, "继续开发", restarted = true, changeId = id, agentProgress = progress,
            gradleJobs = listOf(StudioGradleJobRef("recent-job", requireNotNull(scope.target), id)), run = run)
        val text = task.resumeInstructions { it }
        assertTrue("Resume length = " + text.length, text.length <= EngineSession.MAX_TASK_TEXT)
        assertTrue(STUDIO_READ_TASK_PROGRESS in text)
        assertTrue("APPROVED" in text && answer in text)
        assertTrue("recent-job" in text && "已执行 512" in text && "最新进展" in text)
        assertEquals(progress, task.agentProgress)
        assertEquals(512, task.run!!.executed.size)
        assertEquals(1, task.modelHistory().size)
    }

    @Test fun resumeDataIsQuotedAndRedactedAndDoesNotPromoteAnotherTurnsAnswer() {
        val past = StudioAgentQuestion("q", "earlier", "old", emptyList(), StudioAgentAnswer("stale answer"))
        val run = StudioRun(RunKind.MODEL, "App", ApprovalMode.REQUEST, attempt = 2,
            log = "🚀" + "x".repeat(3479) + "sk-sample\n\"hello\"",
            executed = mapOf("1" to "private-value"))
        val task = StudioTaskRecord(scope, "继续", run = run, agentProgress = StudioAgentTaskProgress(question = past))
        val text = task.resumeInstructions { redactTaskText(it, "private-value") }
        assertFalse("sk-sample" in text || "private-value" in text || "stale answer" in text)
        assertTrue("[credential]" in text)
        assertEquals(text, text.toByteArray().decodeToString())
        val log = text.lineSequence().single { it.startsWith("Recent log: ") }.substringAfter(": ")
        assertTrue(Json.parseToJsonElement(log).jsonPrimitive.content.endsWith("[credential]\n\"hello\""))
    }

    @Test fun interruptedTestsCanBeApprovedAgainWithoutCreditingAnOldPass() = runBlocking {
        for (name in listOf("test_project", "compile_test")) {
            val target = if (name == "test_project") scope else scope.copy(mode = TaskMode.CODE, target = null)
            val run = StudioRun(RunKind.MODEL, "App", ApprovalMode.AUTO)
                .withFacts("needsTests" to "true", "tests" to "old", "liveTestReceipt" to "old")
            val file = files.root.resolve(name)
            val task = StudioTaskExecution(StudioTaskStore(file), StudioTaskRecord(target, "run tests", run = run))
            task.start()
            assertTrue(task.claim())
            fun ledger(owner: StudioTaskExecution) =
                StudioToolLedger(owner, StudioDevelopment(owner), {}, { it }) { error("No external jobs") }
            val args = buildJsonObject {}
            ledger(task).before(name, args, "", null)
            val reopened = StudioTaskStore(file)
            val saved = requireNotNull(reopened.load())
            val held = requireNotNull(reopened.restore(saved, saved.recoverRun(requireNotNull(saved.run))))
            assertEquals(RunPhase.REVIEW, held.phase)
            val resumed = StudioTaskExecution(reopened, held)
            assertFalse(resumed.claim())
            resumed.checkpoint { it.resumeAfterConfirmation(strict = false, extra = false) }
            assertTrue(resumed.claim())
            resumed.checkpoint { it.releaseInterruptedTests() }
            val next = requireNotNull(resumed.record.run)
            assertEquals(task.record.changeId, resumed.record.changeId)
            assertEquals(ApprovalMode.REQUEST, next.approval)
            assertTrue(next.executed.isEmpty() && next.pending.isEmpty())
            assertNull(next.fact("liveTestReceipt"))
            assertNotNull(missingDelivery(next))
            ledger(resumed).before(name, args, "", null)
            assertEquals(name, resumed.record.run!!.pending.values.single())
        }
    }

    @Test fun savingTheNewProjectAcknowledgesOnlyItsOwnOperation() {
        val args = buildJsonObject {
            put("directory_name", "Demo")
            put("application_id", "app.demo")
            put("app_name", "Sample")
        }
        val id = operationId("create_project", args, null)
        val uncertain = mapOf("write" to "write_file", "other" to "create_project",
            "job" to "gradle_start_job", "git" to "git_push", "click" to "click_screen")
        val run = StudioRun(RunKind.MODEL, "workspace", ApprovalMode.REQUEST,
            pending = uncertain + (id to "create_project") + ("test" to "test_project"))
        val saved = run.withCreatedProject("Demo", "app.demo", "Sample", "content://test/tree/app")
        val restored = StudioRun.read(saved.json()).releaseInterruptedTests()
        assertEquals("content://test/tree/app", restored.child)
        assertEquals("Demo", restored.project)
        assertEquals(uncertain, restored.pending)
        assertEquals(setOf(id), restored.executed.keys)
        assertEquals(run.pending, run.withCreatedProject("Demo", "app.other", "Sample", "other").pending)
    }
}
