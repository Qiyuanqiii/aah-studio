package dev.aah.lab

import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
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

    @Test fun partialPatchInvalidatesDeliveryAndOldJobsCannotReinstateIt() = runBlocking {
        for (uncertain in listOf(false, true)) {
            val task = execution(run.withFacts("goal" to "verify", "needsTests" to "true", "tests" to "ok",
                "version" to "v1", "verified" to "v1", "installed" to "v1", "apk" to "hash", "files" to "archive"))
            val dev = StudioDevelopment(task)
            task.recordDelivery(buildJsonObject { put("change_id", task.record.changeId) })
            task.recordGradleJob("before", requireNotNull(scope.target))
            val patch = ProjectPatchResult(
                changed = if (uncertain) emptyList() else listOf("A.kt"),
                failure = ProjectPatchFailure("B.kt", "interrupted", false, mayHaveChanged = uncertain),
                remaining = listOf("C.kt"),
            )
            assertEquals("partial", patch.status)
            val actor = ProjectToolCoordinator(task::invalidateSourceEvidence).actor()
            val result = actor.invoke("apply_project_patch", JsonObject(emptyMap()), {}) { patch.encode() }
            dev.result("apply_project_patch", false, result)
            assertNull(task.record.delivery)
            val saved = requireNotNull(store.load()?.run)
            for (key in listOf("version", "verified", "installed", "tests", "apk", "files")) assertNull(key, saved.fact(key))
            assertEquals("尚未构建本次 APK", missingDelivery(saved))
            dev.result("gradle_job_status", true, jobResult("before"))
            assertNull(task.record.run!!.fact("tests"))
            task.recordGradleJob("after", requireNotNull(scope.target))
            dev.result("gradle_job_status", true, jobResult("after"))
            assertEquals(jobResult("after"), task.record.run!!.fact("tests"))
        }
    }

    @Test fun rejectedPreflightPreservesTheLastVerifiedBuild() = runBlocking {
        val task = execution(run.withFacts("goal" to "apk", "version" to "current"))
        val patch = ProjectPatchResult(failure = ProjectPatchFailure("A.kt", "changed", true))
        val actor = ProjectToolCoordinator(task::invalidateSourceEvidence).actor()
        val result = actor.invoke("apply_project_patch", JsonObject(emptyMap()), {}) { patch.encode() }
        StudioDevelopment(task).result("apply_project_patch", false, result)
        actor.invoke("apply_project_patch", JsonObject(emptyMap()), {}) {
            ProjectPatchResult(unchanged = listOf("A.kt")).encode()
        }
        assertEquals("current", task.record.run!!.fact("version"))
    }

    @Test fun aSuccessfulGradleJobNeedsCompleteCountsAndAnExecutedTest() {
        val task = execution(run.withFacts("needsTests" to "true"))
        task.recordGradleJob("current", requireNotNull(scope.target))
        val dev = StudioDevelopment(task)
        for (status in listOf(jobResult("current", 3), jobResult("current", -1), jobResult("current", 4),
            jobResult("current", skipped = null), jobResult("current", errors = 1))) {
            dev.result("gradle_job_status", true, status)
            assertEquals(status, "未运行测试", missingDelivery(task.record.run!!))
        }
        dev.result("gradle_job_status", true, jobResult("current", 2))
        assertNull(missingDelivery(task.record.run!!))
    }

    private fun jobResult(id: String, skipped: Int? = 0, errors: Int = 0) = buildJsonObject {
        put("job_id", id)
        put("state", "succeeded")
        put("tests", 3)
        put("failures", 0)
        put("errors", errors)
        if (skipped != null) put("skipped", skipped)
    }.toString()

    @Test fun gradleApkNeedsWorkerCountersNotJustLogText() {
        val counts = mapOf("tests" to 2L, "failures" to 0L, "errors" to 0L, "skipped" to 1L)
        assertEquals("JUnit · 2 项测试 · 0 失败 · 0 错误 · 1 跳过", passedGradleTests(counts::get))
        for (key in counts.keys) assertNull(key, passedGradleTests((counts - key)::get))
        assertNull(passedGradleTests((counts + ("failures" to 1L))::get))
        assertNull(passedGradleTests((counts + ("skipped" to 2L))::get))
        assertNull(passedGradleTests((counts + ("tests" to 0L) + ("skipped" to 0L))::get))
    }

    @Test fun onlyTheCurrentDeliveryIsClearedAndHistoryRemainsReadable() = runBlocking {
        val task = execution(run.withFacts("tests" to "verified"))
        val previous = buildJsonObject { put("change_id", "previous") }
        task.recordDelivery(previous)
        task.recordGradleJob("old", requireNotNull(scope.target))
        val actor = ProjectToolCoordinator(task::invalidateSourceEvidence).actor()
        actor.invoke("write_file", buildJsonObject { put("path", "A.kt") }, {}) { "saved" }
        assertEquals(previous, task.record.delivery)
        assertEquals("old", task.record.gradleJobs.single().jobId)
        assertFalse(task.record.isCurrentGradleJob("old"))
        assertNull(task.record.run!!.fact("tests"))
        repeat(10) { task.recordGradleJob("new-$it", requireNotNull(scope.target)) }
        assertTrue(task.record.isCurrentGradleJob("new-9"))
        assertFalse(task.record.isCurrentGradleJob("old"))
    }

    @Test fun onlyPostEditJobsCanBlockCompletionWhenStatusIsUnavailable() = runBlocking {
        val task = execution(run)
        val uri = requireNotNull(scope.target)
        val lookups = mutableListOf<String>()
        suspend fun outcome() = task.record.currentGradleOutcome(uri) { lookups += it; null }
        assertNull(outcome())
        task.recordGradleJob("obsolete", uri)
        task.invalidateSourceEvidence()
        assertEquals("修改前提交的 Gradle 作业不计入当前验证", outcome())
        assertTrue(lookups.isEmpty())
        task.recordGradleJob("current", uri)
        val pending = runCatching { outcome() }.exceptionOrNull()
        assertTrue(pending is TaskHold && pending.phase == RunPhase.REVIEW)
        assertEquals(listOf("current"), lookups)
    }

    @Test fun listingTasksCannotReplaceTheCurrentBuildOrTestOutcome() = runBlocking {
        val task = execution(run)
        val uri = requireNotNull(scope.target)
        val statuses = mutableMapOf<String, GradleOutcomeStatus>()
        suspend fun outcome() = task.record.selectGradleOutcome(uri, lookup = statuses::get)
        val test = GradleOutcomeStatus("test", listOf(":core:test"), "", "succeeded", "成功", "4 项测试", "")
        val list = GradleOutcomeStatus("list", emptyList(), "", "succeeded", "成功", null, "")
        fun append(id: String, status: GradleOutcomeStatus) {
            statuses[id] = status
            task.recordGradleJob(id, uri)
        }
        append("listing-only", list)
        assertEquals("已列出 Gradle 任务", outcome())
        append("tests", test)
        append("latest-list", list)
        for ((state, label) in mapOf("failed" to "失败", "running" to "运行中", "cancelled" to "已取消")) {
            statuses["tests"] = test.copy(state = state, label = label)
            val hold = runCatching { outcome() }.exceptionOrNull()
            assertTrue(hold is TaskHold && hold.phase == RunPhase.REVIEW && ":core:test · $label" in hold.message.orEmpty())
        }
        statuses["tests"] = test
        assertEquals(":core:test · 成功 · 4 项测试", outcome())
    }

    @Test fun onlyARetryOfTheSameSelectionSupersedesAFailedCheck() = runBlocking {
        val task = execution(run)
        val uri = requireNotNull(scope.target)
        val statuses = mutableMapOf<String, GradleOutcomeStatus>()
        suspend fun outcome() = task.record.selectGradleOutcome(uri, lookup = statuses::get)
        val test = GradleOutcomeStatus("test", listOf(":core:test"), "", "succeeded", "成功", "4 项测试", "")
        fun append(id: String, status: GradleOutcomeStatus) {
            statuses[id] = status
            task.recordGradleJob(id, uri)
        }
        append("failed", test.copy(state = "failed", label = "失败"))
        for ((id, different) in listOf("module" to test.copy(tasks = listOf(":ui:test")),
            "filter" to test.copy(testFilter = "demo.One"), "operation" to test.copy(operation = "task"))) {
            append(id, different)
            assertTrue(runCatching { outcome() }.exceptionOrNull() is TaskHold)
        }
        append("retry", test)
        assertFalse(outcome().orEmpty().contains("失败"))
        assertTrue(outcome().orEmpty().contains(":ui:test"))
        task.invalidateSourceEvidence()
        append("after-edit", test.copy(tasks = listOf(":new:test")))
        assertEquals(":new:test · 成功 · 4 项测试", outcome())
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

    @Test fun commitLedgerUsesTheApprovedSelectionAndOnlySettlesTheAdmittedCall(): Unit = runBlocking {
        val task = execution(run)
        val ledger = StudioToolLedger(task, StudioDevelopment(task), {}, { it }) { null }
        val args = buildJsonObject {
            put("message", "Fix")
            put("author_name", "Tester")
            put("author_email", "tester@example.invalid")
        }
        val file = GitCommitFile("path.txt", GitCommitChange.MODIFY, GitCommitChange.MODIFY, "new", false, true, false)
        val snapshot = GitCommitSnapshot("repo", "refs/heads/main", "a".repeat(40), "index",
            GitCommitRequest.from(args).digest, listOf(file))
        fun approve(source: GitCommitSource): GitCommitApproval {
            val plan = GitCommitPlan(snapshot)
            return plan.select(plan.choice(mapOf(file.path to source)))
        }
        val first = approve(GitCommitSource.STAGED)
        val rejected = buildJsonObject { put("success", false) }
        val ok = buildJsonObject { put("success", true) }
        ledger.before("git_commit", args, "absent", null, commit = first)
        ledger.after("git_commit", JsonObject(args), rejected)
        assertEquals(setOf(first.operationId), task.record.run!!.pending.keys)
        ledger.after("git_commit", args, rejected)
        assertTrue(task.record.run!!.pending.isEmpty())
        assertTrue(task.record.run!!.executed.isEmpty())
        ledger.before("git_commit", args, "absent", null, commit = approve(GitCommitSource.STAGED))
        ledger.after("git_commit", args, ok)
        val duplicate = runCatching {
            ledger.before("git_commit", args, "absent", null, commit = approve(GitCommitSource.STAGED))
        }.exceptionOrNull()
        assertEquals(RunPhase.REVIEW, (duplicate as TaskHold).phase)
        val working = approve(GitCommitSource.WORKTREE)
        ledger.before("git_commit", args, "absent", null, commit = working)
        ledger.after("git_commit", args, ok)
        val saved = requireNotNull(store.load()?.run)
        assertEquals(setOf(first.operationId, working.operationId), saved.executed.keys)
        assertFalse("tester@example.invalid" in saved.json().toString())
    }

    @Test fun orderedUiActionsAreBoundToVersionAndCannotMixModes() {
        val step = buildJsonObject { put("tap_label", "Continue"); put("expected_text", "Finished") }
        fun sequence(n: Int) = buildJsonObject { put("steps", JsonArray(List(n) { step })) }
        assertEquals(uiSteps(step), uiSteps(sequence(1)))
        assertThrows(IllegalArgumentException::class.java) { uiSteps(sequence(uiStepLimit + 1)) }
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
