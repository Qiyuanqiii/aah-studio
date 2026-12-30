package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioCrossProjectRecoveryTest {
    @get:Rule val files = TemporaryFolder()

    private fun root(id: String) = StudioProjectRoot.newGrant(
        "fixture:$id", "Same", "content://com.android.externalstorage.documents/tree/primary%3Afixture-$id", 42L)
    private val a = root("a")
    private val b = root("b")
    private val roots = listOf(a, b)
    private val roster = StudioTaskProjects(a, listOf(b))
    private val scope = StudioTaskScope(TaskMode.PROJECT, a.uri, "https://example.invalid/responses", "model")
    private fun store() = StudioTaskStore(files.root.resolve("sessions.json"))
    private fun execution(rounds: Int = 3) = StudioTaskExecution(store(),
        StudioTaskRecord(scope, "Correct both projects", projects = roster,
            run = StudioRun(RunKind.MODEL, "Same", ApprovalMode.REQUEST, rounds = rounds))).apply {
        start()
        assertTrue(claim())
    }
    private fun reopen(task: StudioTaskExecution): StudioTaskExecution {
        task.checkpoint { it.copy(phase = RunPhase.QUEUED) }
        return StudioTaskExecution(store(), requireNotNull(store().load(scope, task.record.sessionId))).apply {
            assertTrue(claim())
        }
    }
    private val StudioTaskExecution.state get() = requireNotNull(record.run)
    private fun patch(path: String = "Same.kt", before: String = "old") = buildJsonObject {
        put("edits", buildJsonArray { add(buildJsonObject {
            put("path", path)
            put("expected", before)
            put("content", "new")
        }) })
    }
    private fun dispatch(task: StudioTaskExecution, tools: SampleTools, approves: MutableList<String> = mutableListOf()):
        suspend (String, JsonObject) -> JsonObject {
        val recovery = StudioCrossProjectRecovery(task, b)
        return EngineSession.projectWorkflowDispatch(TaskMode.PROJECT, tools, false, false, emptyList(),
            recovery.gate(ProjectToolCoordinator().actor()), {},
            onToolResult = { name, _, result ->
                recovery.settle(name, result["success"] == JsonPrimitive(true), result["scopeChanged"] == JsonPrimitive(true))
            }, admitTool = { name, args ->
                task.beforeTool(name)
                recovery.admit(name, args)
            }, authorize = { name, _ -> approves += name })
    }

    @Test fun preflightConflictCanBeReadAndReapprovedAfterReopening(): Unit = runBlocking {
        val task = execution()
        val approvals = mutableListOf<String>()
        val tools = object : SampleTools {
            override fun readFile(path: String) = "actual"
            override fun applyProjectPatch(edits: List<ProjectPatchEdit>): String {
                val edit = edits.single()
                return if (edit.expected == "actual") ProjectPatchResult(changed = listOf(edit.path)).encode()
                    else ProjectPatchResult(failure = ProjectPatchFailure(edit.path, "conflict", true)).encode()
            }
        }
        val name = "apply_project_patch"
        assertEquals(JsonPrimitive(false), dispatch(task, tools, approvals)(name, patch())["success"])
        assertTrue(task.state.pending.isEmpty())
        assertTrue(task.state.executed.isEmpty())
        assertTrue("未写入" in task.state.log)
        val resumed = reopen(task)
        resumed.state.requireCrossProjectReceipts()
        val call = dispatch(resumed, tools, approvals)
        assertEquals(JsonPrimitive(true), call("read_file", buildJsonObject { put("path", "Same.kt") })["success"])
        val corrected = patch(before = "actual")
        assertEquals(JsonPrimitive(true), call(name, corrected)["success"])
        assertEquals(listOf(name, "read_file", name), approvals)
        assertEquals(setOf(crossProjectOperationId(b, name, corrected)), resumed.state.executed.keys)
        assertFalse(crossProjectOperationId(a, name, corrected) in resumed.state.executed)
    }

    @Test fun partialUnknownOrForgedFailureNeverReleasesTheOperation(): Unit = runBlocking {
        val name = "apply_project_patch"
        val noWrite = ProjectPatchResult(failure = ProjectPatchFailure("Same.kt", "error", false)).encode()
        assertTrue(patchProvesNoWrite(noWrite))
        assertFalse(patchProvesNoWrite(noWrite.replace("\"may_have_changed\":false", "\"other\":false")))
        assertFalse(patchProvesNoWrite(noWrite.replace("\"changed\":[]", "\"changed\":[\"Same.kt\"]")))
        assertFalse(patchProvesNoWrite(noWrite.dropLast(1)))
        for (failure in listOf(
            ProjectPatchResult(listOf("First.kt"), failure = ProjectPatchFailure("Same.kt", "conflict", true)),
            ProjectPatchResult(failure = ProjectPatchFailure("Same.kt", "uncertain", false, true)),
            null,
        )) {
            val task = execution()
            val call = dispatch(task, object : SampleTools {
                override fun applyProjectPatch(edits: List<ProjectPatchEdit>) = failure?.encode() ?: error(noWrite)
            })
            val hold = runCatching { call(name, patch()) }.exceptionOrNull() as TaskHold
            assertEquals(RunPhase.REVIEW, hold.phase)
            val saved = requireNotNull(store().load(scope, task.record.sessionId)?.run)
            assertEquals(setOf(crossProjectOperationId(b, name, patch())), saved.pending.keys)
            assertTrue(saved.executed.isEmpty())
            assertThrows(TaskHold::class.java) { saved.requireCrossProjectReceipts() }
        }
    }

    @Test fun patchReceiptsIgnoreEditMemberOrderButRemainScopedToTheGrant() {
        val task = execution()
        val name = "apply_project_patch"
        val args = patch()
        val reordered = Json.parseToJsonElement(
            """{"edits":[{"content":"new","expected":"old","path":"Same.kt"}]}"""
        ).jsonObject
        StudioCrossProjectRecovery(task, b).apply { admit(name, args); settle(name, true, false) }
        val again = reopen(task)
        assertThrows(TaskHold::class.java) { StudioCrossProjectRecovery(again, b).admit(name, reordered) }
        StudioCrossProjectRecovery(again, a).admit(name, reordered)
        assertEquals(1, requireNotNull(again.record.run).pending.size)
    }

    @Test fun lostReceiptRetainsGuardEvenWhenInterruptedBetweenAdmissionAndReturn() {
        val task = execution()
        StudioCrossProjectRecovery(task, b).admit("apply_project_patch", patch())
        val restored = requireNotNull(store().load()?.run).interrupted(readOnly = false)
        assertEquals(RunPhase.REVIEW, restored.phase)
        assertEquals(1, restored.pending.size)
        assertThrows(TaskHold::class.java) { restored.requireCrossProjectReceipts() }
        assertThrows(TaskHold::class.java) { StudioCrossProjectRecovery(task, a).admit("apply_project_patch", patch()) }
        assertEquals(restored.pending, task.state.pending)
    }

    @Test fun repairRoundsAreSharedAcrossRootsAndRecoveredMidRound() {
        val task = execution(rounds = 1)
        val dev = StudioDevelopment(task)
        dev.facts(crossProjectFact(a.id, "input") to "a1", crossProjectFact(b.id, "input") to "b1")
        dev.crossProjectResult(a, "build_apk", false, "bad type")
        dev.crossProjectResult(b, "build_apk", true, "ok")
        dev.beforeCrossProject(b, "apply_project_patch", patch())
        assertEquals(0, task.state.repairs)
        val prompt = requireNotNull(dev.continueCrossProjectRepair(roots))
        assertTrue(a.id in prompt && "bad type" in prompt)
        assertFalse(b.id in prompt)
        dev.beforeCrossProject(a, "apply_project_patch", patch())
        assertEquals(1, task.state.repairs)
        val resumed = reopen(task)
        val next = StudioDevelopment(resumed)
        next.checkCrossProjectResume(roots)
        assertEquals("a1", resumed.state.fact(crossProjectFact(a.id, "failedInput:build_apk")))
        next.beforeCrossProject(a, "build_apk", buildJsonObject {})
        next.crossProjectResult(a, "build_apk", true, "ok")
        assertNull(next.continueCrossProjectRepair(roots))
        assertEquals(1, resumed.state.repairs)
        val exhausted = assertThrows(TaskHold::class.java) { next.crossProjectResult(b, "build_apk", false, "bad type") }
        assertEquals(RunPhase.BUDGET, exhausted.phase)
        assertThrows(TaskHold::class.java) { next.beforeCrossProject(b, "apply_project_patch", patch()) }
        assertEquals(1, resumed.state.repairs)
    }

    @Test fun zeroRoundsAndNonRepairableFailuresNeverTriggerAutomaticRepair() {
        val task = execution(rounds = 0)
        val dev = StudioDevelopment(task)
        for (problem in listOf("目录授权已失效", "缺少编译依赖", "No cached version of lib:x:1 available for offline mode.")) {
            val hold = assertThrows(TaskHold::class.java) { dev.crossProjectResult(a, "build_apk", false, problem) }
            assertEquals(RunPhase.REVIEW, hold.phase)
            assertNull(dev.continueCrossProjectRepair(roots))
        }
        val hold = assertThrows(TaskHold::class.java) { dev.crossProjectResult(b, "build_apk", false, "bad type") }
        assertEquals(RunPhase.BUDGET, hold.phase)
        assertThrows(TaskHold::class.java) { dev.continueCrossProjectRepair(roots) }
        val resumed = reopen(task)
        assertThrows(TaskHold::class.java) { StudioDevelopment(resumed).checkCrossProjectResume(roots) }
        assertEquals(0, resumed.state.repairs)
    }

    @Test fun sameInputAndErrorStopWhileDifferentInputIsFreshEvidence() {
        val task = execution()
        val dev = StudioDevelopment(task)
        val input = crossProjectFact(a.id, "input")
        dev.facts(input to "v1")
        dev.crossProjectResult(a, "build_apk", false, "android-build-123 broken in 50 ms")
        dev.beforeCrossProject(a, "apply_project_patch", patch())
        dev.facts(input to "v2")
        dev.crossProjectResult(a, "build_apk", false, "android-build-456 broken in 12 ms")
        val resumed = reopen(task)
        val next = StudioDevelopment(resumed)
        next.beforeCrossProject(a, "build_apk", buildJsonObject {})
        val hold = assertThrows(TaskHold::class.java) {
            next.crossProjectResult(a, "build_apk", false, "android-build-789 broken in 90 ms")
        }
        assertEquals(RunPhase.REVIEW, hold.phase)
        assertTrue("相同输入" in hold.message.orEmpty())
        assertEquals(2, resumed.state.repairs)
    }

    @Test fun failedTestsCannotBeWeakenedOrSatisfiedByAnotherProjectOrCheck() {
        val task = execution()
        val dev = StudioDevelopment(task)
        dev.crossProjectResult(a, "test_project", false, ProjectTestReceipt("failed", 1, 1).durableJson())
        dev.crossProjectResult(b, "test_project", true, ProjectTestReceipt("passed", 1, 0).durableJson())
        dev.crossProjectResult(a, "build_apk", true, "ok")
        dev.crossProjectResult(a, "test_project", false, ProjectTestReceipt("no_tests", 0, 0).durableJson())
        for (tool in listOf("apply_project_patch", "replace_in_file", "write_file")) {
            for (path in listOf("app/src/test/java/Example.java", "src/androidTest/kotlin/Example.kt")) {
                val args = if (tool == "apply_project_patch") patch(path) else buildJsonObject { put("path", path) }
                assertEquals(RunPhase.REVIEW, assertThrows(TaskHold::class.java) { dev.beforeCrossProject(a, tool, args) }.phase)
            }
        }
        assertEquals(0, task.state.repairs)
        assertNotNull(dev.continueCrossProjectRepair(roots))
        assertThrows(TaskHold::class.java) { dev.continueCrossProjectRepair(roots) }
        task.requestTestsOnly(task.record.changeId, task.state.attempt)
        assertNull(dev.continueCrossProjectRepair(roots))
        dev.crossProjectResult(a, "test_project", false, ProjectTestReceipt("failed", 1, 1).durableJson())
        assertEquals(0, task.state.repairs)
    }

    @Test fun workerOnlyIdentifiesFailuresWhenAnExitCodeWasReturned() {
        val unknown = assertThrows(IllegalStateException::class.java) { checkGradleBuildExit(Int.MIN_VALUE, "failed") }
        assertFalse(unknown is GradleBuildFailed)
        checkGradleBuildExit(0, "")
        val failed = assertThrows(GradleBuildFailed::class.java) { checkGradleBuildExit(1, "e: No such method") }
        assertEquals(1, failed.exitCode)
        assertTrue("No such method" in failed.message.orEmpty())
        assertEquals(-1, assertThrows(GradleBuildFailed::class.java) { checkGradleBuildExit(-1, "setup") }.exitCode)
    }

    @Test fun gradlePollsMustMatchTheProjectJobAndUnmodifiedRevision() {
        val task = execution()
        val dev = StudioDevelopment(task)
        fun submit(root: StudioProjectRoot, id: String) {
            task.recordGradleJob(id, root.uri, root)
            dev.facts(crossProjectFact(root.id, "testJob") to id)
        }
        fun poll(root: StudioProjectRoot, id: String, state: String, skipped: Int = 0) {
            dev.crossProjectResult(root, "gradle_job_status", true, buildJsonObject {
                put("job_id", id)
                put("state", state)
                put("message", "broken")
                put("tests", 1)
                put("failures", 0)
                put("errors", 0)
                put("skipped", skipped)
            }.toString())
        }
        submit(a, "old")
        submit(b, "current-b")
        dev.facts(crossProjectFact(a.id, "lastJobBeforeEdit") to "old")
        poll(a, "old", "failed")
        poll(a, "current-b", "failed")
        assertNull(dev.continueCrossProjectRepair(roots))
        submit(a, "current-a")
        poll(a, "current-a", "failed")
        poll(a, "current-a", "failed")
        poll(b, "current-b", "succeeded")
        assertTrue(a.id in requireNotNull(dev.continueCrossProjectRepair(roots)))
        assertEquals(0, task.state.repairs)
        dev.beforeCrossProject(a, "gradle_start_job", buildJsonObject { put("operation", "test") })
        submit(a, "new-a")
        poll(a, "new-a", "running")
        poll(a, "new-a", "succeeded", skipped = 1)
        assertTrue(dev.crossProjectProblems(roots).isNotEmpty())
        poll(a, "new-a", "succeeded")
        assertNull(dev.continueCrossProjectRepair(roots))
        assertEquals(1, task.state.repairs)
    }

    @Test fun turnExhaustionOnlyRequiresMoreBudgetWhenNoRequestsRemain() {
        val run = StudioRun(RunKind.MODEL, "Same", ApprovalMode.AUTO, requests = 24, limit = 25)
        assertNull(run.modelQuotaHold(false))
        assertEquals(RunPhase.PAUSED, run.modelQuotaHold(true)?.phase)
        assertEquals(RunPhase.BUDGET, run.copy(requests = 25).modelQuotaHold(true)?.phase)
        assertEquals(RunPhase.BUDGET, run.copy(requests = 25).modelQuotaHold(false)?.phase)
    }
}
