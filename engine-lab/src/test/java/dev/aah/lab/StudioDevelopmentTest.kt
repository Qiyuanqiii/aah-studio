package dev.aah.lab

import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StudioDevelopmentTest {
    private val run = StudioRun(RunKind.MODEL, "test", ApprovalMode.AUTO)
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/root", "https://example.org", "test")
    private val store = StudioTaskStore(Files.createTempDirectory("studio-plan").resolve("tasks.json").toFile())

    private fun execution(initial: StudioRun) = StudioTaskExecution(store, store.start(
        StudioTaskRecord(scope, "change", run = initial))).also { assertTrue(it.claim()) }

    @Test fun staleNotificationCannotCancelANewAttempt() {
        val active = StudioTaskRecord(scope, "sample", run = run.copy(phase = RunPhase.ACTIVE, attempt = 2))
        assertTrue(active.acceptsControl(active.changeId, 2))
        assertFalse(active.acceptsControl(active.changeId, 1))
        assertFalse(active.acceptsControl("other", 2))
        assertFalse(active.copy(status = StudioTaskStatus.CANCELLED).acceptsControl(active.changeId, 2))
    }

    @Test fun concurrentClaimsHaveExactlyOneOwner() {
        val record = store.start(StudioTaskRecord(scope, "build", run = run))
        val start = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val workers = List(2) {
                pool.submit<Boolean> {
                    val task = StudioTaskExecution(store, record)
                    start.await()
                    task.claim()
                }
            }
            assertEquals(1, workers.count { it.get() })
            assertEquals(1, store.load()!!.run!!.attempt)
        } finally { pool.shutdownNow() }
    }

    @Test fun retryPreservesOriginalTaskAndPriorReceipts() {
        val task = execution(run.copy(executed = mapOf("stamp" to "written")))
        task.finish(StudioTaskStatus.FAILED, "interrupted")
        val old = task.record
        val next = executionRetry(old)
        assertEquals(2, store.tasks().size)
        assertEquals(old.sessionId, next.sessionId)
        assertEquals(old.changeId, next.run!!.fact("retryOf"))
        assertEquals(ApprovalMode.REQUEST, next.run.approval)
        assertEquals(old.run!!.executed, next.run.executed)
        assertEquals(StudioTaskStatus.FAILED, store.tasks().single { it.changeId == old.changeId }.status)
    }

    private fun executionRetry(old: StudioTaskRecord): StudioTaskRecord {
        val next = StudioTaskExecution(store, store.start(old.retryRecord()))
        assertTrue(next.claim())
        return next.record
    }

    @Test fun lostReceiptNeedsObservedContentOrUnchangedBaseline() {
        assertEquals(WriteOutcome.CONFIRMED, checkPendingWrite("old", "new", "new"))
        assertEquals(WriteOutcome.UNCHANGED, checkPendingWrite("old", "new", "old"))
        assertEquals(WriteOutcome.UNCHANGED, checkPendingWrite("absent", "new", null))
        assertEquals(WriteOutcome.UNKNOWN, checkPendingWrite("old", "new", "another edit"))
        assertEquals(WriteOutcome.UNKNOWN, checkPendingWrite(null, "new", null))
    }

    @Test fun approvalAndSubsequentWaitDoNotUseRunningTime() {
        val clock = RunClock(400, 100)
        clock.transition(300, RunPhase.WAITING)
        clock.transition(80500, RunPhase.WAITING)
        assertEquals(600L, clock.elapsed(90000))
        clock.transition(95000, RunPhase.ACTIVE)
        assertEquals(800L, clock.elapsed(95200))
    }

    @Test fun identicalFailureStopsBeforeFurtherModelTurns() {
        val task = execution(run.withFacts("goal" to "apk", "input" to "a"))
        val dev = StudioDevelopment(task)
        dev.result("build_apk", false, "bad argument in 33 ms")
        assertTrue(dev.continueRepair()!!.contains("bad argument"))
        dev.before("build_apk", JsonObject(emptyMap()))
        val error = assertThrows(TaskHold::class.java) { dev.result("build_apk", false, "bad argument in 12 ms") }
        assertEquals(RunPhase.REVIEW, error.phase)
        assertEquals(1, task.record.run!!.repairs)
        assertNotEquals(failureKey("a", "build", "broken"), failureKey("b", "build", "broken"))
    }

    @Test fun permissionAndDependencyFailuresDoNotSpendRepairBudget() {
        val task = execution(run)
        val dev = StudioDevelopment(task)
        listOf("缺少运行依赖", "请启用无障碍服务", "请重新授权", "No cached version of lib:absent:1.0 available for offline mode.").forEach {
            assertEquals(RunPhase.REVIEW, assertThrows(TaskHold::class.java) { dev.result("build_apk", false, it) }.phase)
        }
        assertEquals(0, task.record.run!!.repairs)
    }

    @Test fun budgetAndNoProgressStopUnboundedRepair() {
        val task = execution(run.copy(rounds = 0))
        val dev = StudioDevelopment(task)
        assertEquals(RunPhase.BUDGET, assertThrows(TaskHold::class.java) { dev.result("build_apk", false, "compile") }.phase)
        assertNotNull(dev.continueRepair())
        assertThrows(TaskHold::class.java) { dev.continueRepair() }
    }

    @Test fun newBuildNeverInheritsEvidenceFromOlderApk() {
        val current = run.withFacts("goal" to "verify", "needsTests" to "true", "tests" to "ok",
            "version" to "v1", "verified" to "v1", "installed" to "v1", "visual" to "example")
        assertNull(missingDelivery(current))
        val task = execution(current)
        val dev = StudioDevelopment(task)
        dev.before("build_apk", JsonObject(emptyMap()))
        assertNull(task.record.run!!.fact("visual"))
        assertNull(task.record.run!!.fact("verified"))
        assertNull(task.record.run!!.fact("tests"))
        dev.facts("version" to "v2")
        assertEquals("未运行测试", missingDelivery(task.record.run!!))
        dev.facts("tests" to "ok")
        assertEquals("已构建，安装待完成", missingDelivery(task.record.run!!))
        dev.facts("installed" to "v2")
        assertEquals("已构建，界面验收待完成", missingDelivery(task.record.run!!))
    }

    @Test fun uiFailuresRequireRebuildReinstallAndRetest() {
        val task = execution(run.withFacts("goal" to "verify", "version" to "old", "installed" to "old"))
        val dev = StudioDevelopment(task)
        dev.result("verify_project_ui", false, "Expected first step")
        assertThrows(TaskHold::class.java) {
            dev.before("write_file", buildJsonObject { put("path", "app/src/test/kotlin/Foo.kt") })
        }
        dev.before("build_apk", JsonObject(emptyMap()))
        dev.facts("version" to "new")
        dev.result("build_apk", true, "ok")
        assertNotNull(dev.continueRepair())
        dev.facts("installed" to "new", "verified" to "new")
        dev.result("verify_project_ui", true, "ok")
        assertNull(dev.continueRepair())
        assertEquals(1, task.record.run!!.repairs)
    }

    @Test fun cannotAddInstallToFilesOrApkOnlyGoals() {
        for (goal in listOf("files", "apk", "source")) {
            val dev = StudioDevelopment(execution(run.withFacts("goal" to goal)))
            assertThrows(ToolApprovalDenied::class.java) { dev.before("install_project_apk", JsonObject(emptyMap())) }
        }
    }

    @Test fun orderedUiActionsAreBoundToVersionAndCannotMixModes() {
        val step = buildJsonObject { put("tap_label", "Continue"); put("expected_text", "Finished") }
        fun sequence(n: Int) = buildJsonObject { put("steps", JsonArray(List(n) { step })) }
        assertEquals(uiSteps(step), uiSteps(sequence(1)))
        assertThrows(IllegalArgumentException::class.java) { uiSteps(sequence(9)) }
        assertThrows(IllegalArgumentException::class.java) { uiSteps(JsonObject(step + sequence(1))) }
        assertNotEquals(operationId("verify_project_ui", step, "new"), operationId("verify_project_ui", step, "old"))
        assertEquals(operationId("click_screen", step, "new"), operationId("click_screen", step, "old"))
    }

    @Test fun svgRequiresCompleteDocumentWithoutEntityDeclarations() {
        checkSvgDocument("""<svg xmlns="http://www.w3.org/2000/svg"><circle r="4"/></svg>""")
        assertThrows(Exception::class.java) { checkSvgDocument("""<svg xmlns="http://www.w3.org/2000/svg">""") }
        assertThrows(IllegalArgumentException::class.java) { checkSvgDocument("<!DOCTYPE svg><svg/>") }
        assertThrows(IllegalArgumentException::class.java) { checkSvgDocument("<html/>") }
    }
}
