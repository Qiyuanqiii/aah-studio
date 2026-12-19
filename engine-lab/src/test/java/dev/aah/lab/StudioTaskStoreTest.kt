package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioTaskStoreTest {
    @get:Rule val files = TemporaryFolder()

    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/project", "https://example.test/responses", "model")

    @Test fun restorationCannotRequeueAClaimedOrCancelledTurn() {
        val store = store()
        val run = StudioRun(RunKind.MODEL, "A", ApprovalMode.REQUEST)
        val saved = store.start(StudioTaskRecord(scope, "Check A", run = run))
        val active = requireNotNull(store.claim(saved))
        assertNull(store.restore(saved, run))
        assertEquals(active, store.load())
        val cancelled = store.save(active.copy(status = StudioTaskStatus.CANCELLED))
        assertNull(store.restore(active, run))
        assertEquals(cancelled, store.load())
    }

    @Test fun stablePausedTurnIsNotRewrittenAndARecoveredCheckpointIsDurable() {
        val store = store()
        val active = StudioRun(RunKind.MODEL, "A", ApprovalMode.REQUEST, phase = RunPhase.PAUSING)
        val item = store.start(StudioTaskRecord(scope, "Check A", run = active))
        val paused = requireNotNull(store.restore(item, item.recoverRun(active)))
        assertEquals(RunPhase.PAUSED, paused.phase)
        assertEquals(paused, store.load())
        assertEquals(paused, store.restore(paused, requireNotNull(paused.run)))
    }

    @Test fun failedRecoveryPreservesTheDurableTurnAndCanBeRetried() {
        val store = store()
        val run = StudioRun(RunKind.MODEL, "A", ApprovalMode.REQUEST, phase = RunPhase.PAUSING)
        val saved = store.start(StudioTaskRecord(scope, "Check A", run = run))
        val next = saved.recoverRun(run)
        val obstacle = taskFile().resolveSibling(taskFile().name + ".new")
        assertTrue(obstacle.mkdir())
        assertThrows(java.io.IOException::class.java) { store.restore(saved, next) }
        assertEquals(saved, store().load())
        assertFalse(obstacle.exists())
        val paused = requireNotNull(store().restore(saved, next))
        assertEquals(RunPhase.PAUSED, paused.phase)
        assertEquals(paused, store().load())
        assertNull(store.restore(saved, next))
    }

    @Test fun preservesEarlierDeviceConversationsInThePrivateWorkspace() {
        val store = store()
        val legacy = scope.copy(mode = TaskMode.DEVICE, target = null)
        val record = StudioTaskRecord(legacy, "Read the screen").complete("Counter showed zero", legacy)
        store.save(record)

        val privateScope = legacy.copy(mode = TaskMode.CODE)
        val restored = requireNotNull(store.load(privateScope, record.sessionId))
        val followUp = restored.forNext("Write a test for that counter", privateScope, false)
        assertEquals(record.sessionId, followUp.sessionId)
        assertEquals("Counter showed zero", followUp.reply())
        assertNull(store.load(scope, record.sessionId))
    }

    @Test fun neverRestartsATurnAfterItsAttachmentSelectionIsLost() {
        val store = store()
        store.start(StudioTaskRecord(scope, "Read the attached export", hasTurnAttachments = true))

        val saved = requireNotNull(store.load())
        assertTrue(saved.hasTurnAttachments)
        assertFalse(saved.canRestart(scope))
        assertFalse(saved.forNext("Continue without an attachment", scope, false).hasTurnAttachments)
    }

    @Test fun restoresCompletedTurnsOnlyInTheSameConversationAndScope() {
        val store = store()
        StudioTaskExecution(store, StudioTaskRecord(scope, "first request")).apply {
            start()
            complete("first reply", scope)
        }
        val completed = requireNotNull(store.load())
        assertEquals(StudioTaskStatus.COMPLETED, completed.status)
        assertFalse(completed.canRestart(scope))
        assertEquals("first reply", completed.reply())
        val followUp = completed.forNext("follow-up", scope, false)
        assertEquals(completed.sessionId, followUp.sessionId)
        assertNotEquals(completed.changeId, followUp.changeId)
        assertEquals(listOf(JsonPrimitive("user"), JsonPrimitive("assistant")), followUp.modelHistory().map { it["role"] })
        assertNotEquals(completed.sessionId, completed.forNext("new task", scope, true).sessionId)
        assertTrue(completed.forNext("new task", scope, true).modelHistory().isEmpty())
        assertTrue(completed.forNext("new project", scope.copy(target = "content://other"), false).modelHistory().isEmpty())
        assertTrue(completed.forNext("other model", scope.copy(model = "other"), false).modelHistory().isEmpty())
    }

    @Test fun restoresReadReceiptAndConsumesTheSingleColdRestart() {
        val store = store()
        StudioTaskExecution(store, StudioTaskRecord(scope, "read the file")).apply {
            start()
            beforeTool("read_file")
            toolResult("read_file", buildJsonObject { put("path", "Counter.kt") }, buildJsonObject {
                put("success", true)
                put("contentItems", JsonArray(listOf(buildJsonObject { put("text", "original source") })))
            })
        }
        val saved = requireNotNull(store.load())
        assertTrue(saved.canRestart(scope))
        assertFalse(saved.canRestart(null))
        assertFalse(saved.canRestart(scope.copy(endpoint = "https://other.test/responses")))
        StudioTaskExecution(store, saved.copy(restarted = true)).start()
        val resumed = requireNotNull(store.load())
        val items = resumed.modelHistory()
        assertFalse(resumed.canRestart(scope))
        assertEquals(listOf("message", "function_call", "function_call_output").map(::JsonPrimitive), items.map { it["type"] })
        assertEquals(items[1]["call_id"], items[2]["call_id"])
        assertEquals(JsonPrimitive("original source"), items[2]["output"])

        val duplicate = StudioTaskExecution(store(), saved.copy(restarted = true))
        assertThrows(IllegalStateException::class.java) { duplicate.start() }
        duplicate.finish(StudioTaskStatus.FAILED)
        assertEquals(resumed, store.load())
    }

    @Test fun cancellationReasonStaysWithItsTurnWhenChangingSessions() {
        val store = store()
        val record = StudioTaskRecord(scope, "Draw an SVG")
        val execution = StudioTaskExecution(store, record)
        execution.start()
        val reason = "任务未获批准 · 等待审批超时"
        execution.finish(StudioTaskStatus.CANCELLED, reason)
        store.save(StudioTaskRecord(scope, "Review").complete("ok", scope))
        val restored = requireNotNull(store.select(scope, record.sessionId))
        assertEquals(reason, restored.endNote)
        assertFalse(restored.canRestart(scope))
        assertNull(restored.forNext("Continue", scope, false).endNote)
    }

    @Test fun neverColdRestartsPotentialSideEffectsOrCancelledTasks() {
        val store = store()
        val execution = StudioTaskExecution(store, StudioTaskRecord(scope, "update the source"))
        execution.start()
        execution.beforeTool("replace_in_file")
        var saved = requireNotNull(store.load())
        assertEquals(StudioTaskStatus.RUNNING, saved.status)
        assertEquals("replace_in_file", saved.sideEffect)
        assertFalse(saved.canRestart(scope))

        execution.finish(StudioTaskStatus.CANCELLED)
        execution.complete("late answer", scope)
        saved = requireNotNull(store.load())
        assertEquals(StudioTaskStatus.CANCELLED, saved.status)
        assertFalse(saved.canRestart(scope))
        assertTrue(saved.modelHistory().isEmpty())
    }

    @Test fun keepsRecentContextWithinTheRelayBudgetForLargeEscapedContent() {
        val store = store()
        val large = "\u0000".repeat(11_000)
        var record = StudioTaskRecord(scope, "start $large")
        repeat(6) { turn ->
            record = record.complete("reply $turn $large", scope).forNext("turn $turn $large", scope, false)
        }
        val run = StudioTaskExecution(store, record)
        run.start()
        repeat(6) { read ->
            run.toolResult("read_file", buildJsonObject { put("path", "$read.txt") }, buildJsonObject {
                put("success", true)
                put("contentItems", JsonArray(listOf(buildJsonObject { put("text", large) })))
            })
        }
        val recovered = JsonArray(requireNotNull(store.load()).copy(restarted = true).modelHistory()).toString()
        assertTrue(recovered.toByteArray(Charsets.UTF_8).size < 400 * 1024)
        assertTrue("reply 5" in recovered)
        assertTrue("5.txt" in recovered)
        assertTrue("reply 0" in recovered)
        assertFalse("reply 0" in JsonArray(requireNotNull(store.load()).history).toString())
        assertFalse("0.txt" in recovered)
    }

    @Test fun persistsPendingExcerptsAndSavedSummaryAcrossReopen() {
        repeat(8) { turn ->
            val store = store()
            val record = store.load(scope)?.forNext("question $turn", scope, false) ?: StudioTaskRecord(scope, "question $turn")
            StudioTaskExecution(store, record).apply {
                start()
                complete(if (turn == 0) "Keep the Lavender theme. Bearer secret-test-key" else "reply $turn", scope)
            }
        }

        val saved = requireNotNull(store().load(scope))
        assertEquals(12, saved.history.size)
        assertEquals(2, saved.memory.pending.size)
        val (consumed, prompt) = requireNotNull(saved.memory.summaryInput())
        assertEquals(2, consumed)
        assertTrue(prompt.contains("Lavender theme"))
        assertFalse(prompt.contains("secret-test-key"))
        assertTrue(JsonArray(saved.modelHistory()).toString().contains("Lavender theme"))

        StudioTaskExecution(store(), saved.forNext("next request", scope, false)).apply {
            start()
            saveConversationSummary(saved.memory, consumed, "Keep Lavender. The initial decision was confirmed.")
        }
        val resumed = requireNotNull(store().load(scope))
        assertEquals(saved.sessionId, resumed.sessionId)
        assertEquals("Keep Lavender. The initial decision was confirmed.", resumed.memory.summary)
        assertNull(resumed.memory.summaryInput())
        assertEquals(saved.history, resumed.history)
        assertTrue(JsonArray(resumed.copy(restarted = true).modelHistory()).toString().contains("Keep Lavender"))
        assertTrue(resumed.forNext("new session", scope, true).modelHistory().isEmpty())
        assertTrue(resumed.forNext("other endpoint", scope.copy(endpoint = "https://other.test/responses"), false).modelHistory().isEmpty())
    }

    @Test fun keepsTheSummaryRequestWithinTheEngineLimitWithEscapedText() {
        val escaped = "\"".repeat(1400)
        val memory = StudioConversationMemory()
            .archive(listOf("older")).compacted(1, "\\".repeat(2600))
            .archive(List(12) { escaped })
        val (consumed, prompt) = requireNotNull(memory.summaryInput())
        assertEquals(1, consumed)
        assertTrue(prompt.length <= 10_000)
        assertEquals(11, memory.compacted(consumed, "New summary").pending.size)
    }

    @Test fun migratesLegacyCheckpointWithoutReplacingRunningResumePointer() {
        val history = StudioTaskRecord(scope, "earlier request").complete("earlier reply", scope).history
        val receipt = buildJsonObject {
            put("name", "git_status")
            put("arguments", buildJsonObject {})
            put("output", "clean")
        }
        taskFile().writeText(buildJsonObject {
            put("mode", scope.mode.name)
            put("target", scope.target)
            put("endpoint", scope.endpoint)
            put("model", scope.model)
            put("task", "read project")
            put("changeId", "legacy-change-id")
            put("status", "RUNNING")
            put("restarted", false)
            put("history", JsonArray(history))
            put("receipts", JsonArray(listOf(receipt)))
        }.toString())
        val legacy = requireNotNull(store().load())
        val other = scope.copy(target = "content://test/tree/other")
        val inactive = StudioTaskRecord(other, "other request").complete("other reply", other)
        store().save(inactive)

        val restored = requireNotNull(store().load())
        assertEquals(legacy, restored)
        assertEquals("legacy-change-id", restored.changeId)
        assertEquals(history, restored.history)
        assertEquals(listOf(receipt), restored.receipts)
        assertTrue(restored.canRestart(scope))
        assertFalse(restored.canRestart(other))
        assertEquals(inactive.sessionId, store().load(other)?.sessionId)
    }

    @Test fun selectsOlderConversationOnlyUnderExactScopeAcrossStoreInstances() {
        val first = store().save(StudioTaskRecord(scope, "project changes\nlong description").complete("first reply", scope))
        store().save(first.forNext("yes", scope, false).complete("follow-up reply", scope))
        val second = store().save(StudioTaskRecord(scope, "second conversation").complete("second reply", scope))

        assertEquals(listOf(second.sessionId, first.sessionId), store().recent(scope).map { it.sessionId })
        val wrongModel = scope.copy(model = "other")
        assertNull(store().select(wrongModel, first.sessionId))
        assertNull(store().load(scope.copy(target = "content://other"), first.sessionId))
        assertEquals(second.sessionId, store().load()?.sessionId)
        assertEquals("follow-up reply", store().select(scope, first.sessionId)?.reply())
        assertEquals(first.sessionId, store().load()?.sessionId)
        assertEquals(first.sessionId, store().load(scope)?.sessionId)
        assertEquals("project changes", store().recent(scope).first().task)
    }

    @Test fun rejectsAStaleWriteOverTheCurrentTurnOfAConversation() {
        val first = store().save(StudioTaskRecord(scope, "first").complete("initial reply", scope))
        val running = store().start(first.forNext("second", scope, false))
        assertThrows(IllegalStateException::class.java) { store().save(first) }
        assertThrows(IllegalStateException::class.java) { store().start(first.forNext("duplicate", scope, false)) }
        assertEquals(running, store().load())
    }

    @Test fun keepsBuildReferencesAcrossAnInterruptedTaskAndFollowUp() {
        val execution = StudioTaskExecution(store(), StudioTaskRecord(scope, "build the project"))
        execution.start()
        val active = execution.record
        val project = requireNotNull(scope.target)
        assertThrows(IllegalStateException::class.java) { execution.recordGradleJob("other-job", "content://other") }
        repeat(9) { index ->
            store().recordGradleJob(scope, active.sessionId, StudioGradleJobRef("job-$index", project, active.changeId))
        }
        val running = requireNotNull(store().load(scope, active.sessionId))
        assertEquals("gradle_start_job", running.sideEffect)
        assertFalse(running.canRestart(scope))
        assertEquals((1..8).map { "job-$it" }, running.gradleJobs.map { it.jobId })
        execution.finish(StudioTaskStatus.INTERRUPTED)

        val interrupted = requireNotNull(store().load(scope, active.sessionId))
        assertEquals(StudioTaskStatus.INTERRUPTED, interrupted.status)
        assertEquals(running.gradleJobs, interrupted.gradleJobs)
        val followUp = store().start(interrupted.forNext("check the build", scope, false))
        assertEquals(running.gradleJobs, followUp.gradleJobs)
        assertTrue(followUp.canRestart(scope))
        assertTrue(interrupted.forNext("new session", scope, true).gradleJobs.isEmpty())
    }

    @Test fun movesTheCreatedProjectSessionFromWorkspaceToProjectScope() {
        val workspace = scope.copy(mode = TaskMode.NEW_PROJECT, target = "content://test/tree/workspace")
        val execution = StudioTaskExecution(store(), StudioTaskRecord(workspace, "create project"))
        execution.start()
        val sessionId = execution.record.sessionId
        execution.complete("project created", scope)
        assertNull(store().load(workspace, sessionId))
        assertEquals("project created", store().load(scope, sessionId)?.reply())
    }

    @Test fun treatsGitAndGradleQueriesAsRecoverableReads() {
        val execution = StudioTaskExecution(store(), StudioTaskRecord(scope, "check repo and builds"))
        execution.start()
        val reads = listOf("git_diff", "git_log", "gradle_list_jobs", "gradle_job_status", "gradle_job_log")
        reads.forEach { name ->
            execution.beforeTool(name)
            execution.toolResult(name, buildJsonObject {}, buildJsonObject {
                put("success", true)
                put("contentItems", JsonArray(listOf(buildJsonObject { put("text", name) })))
            })
        }
        assertEquals(reads.map(::JsonPrimitive), store().load()?.receipts?.map { it["name"] })
        assertTrue(execution.record.canRestart(scope))
        execution.beforeTool("gradle_cancel_job")
        assertEquals("gradle_cancel_job", store().load()?.sideEffect)
        assertTrue(execution.record.receipts.isEmpty())
    }

    @Test fun skillReadsRetainPriorReceiptsAndAllowOneReadOnlyRestartUntilAWrite() {
        val local = scope.copy(mode = TaskMode.CODE, target = null)
        val run = StudioRun(RunKind.MODEL, "local", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 1)
        val execution = StudioTaskExecution(store(), StudioTaskRecord(local, "check guidelines", run = run))
        execution.start()
        val reads = listOf("read_file", "list_skills", "read_skill")
        for (name in reads) {
            execution.beforeTool(name)
            assertNull(execution.record.sideEffect)
            execution.toolResult(name, buildJsonObject {}, buildJsonObject {
                put("success", true)
                put("contentItems", JsonArray(listOf(buildJsonObject { put("text", name) })))
            })
        }
        val saved = requireNotNull(store().load())
        assertEquals(reads.map(::JsonPrimitive), saved.receipts.map { it["name"] })
        assertEquals(RunPhase.QUEUED, requireNotNull(saved.run).interrupted(saved.canRestart(local)).phase)
        assertFalse(saved.copy(restarted = true).canRestart(local))
        execution.beforeTool("write_file")
        execution.beforeTool("read_skill")
        assertEquals("write_file", execution.record.sideEffect)
        assertTrue(execution.record.receipts.isEmpty())
        assertFalse(execution.record.canRestart(local))
    }

    @Test fun preservesPublicWorkAcrossPauseRetryAndReopenWithoutExtendingModelHistory() {
        val queued = StudioRun(RunKind.MODEL, "project", ApprovalMode.REQUEST, phase = RunPhase.QUEUED, attempt = 0)
        val execution = StudioTaskExecution(store(), StudioTaskRecord(scope, "check project", run = queued))
        execution.start()
        assertTrue(execution.claim())
        val read = StudioTimelineEntry(1, "读取工程文件", StudioTimelineState.PASSED, "private path and output")
        execution.recordPublicWork(StudioPublicWorkAttempt.capture(1, listOf(read)))
        assertEquals(StudioPublicWorkKind.READ_FILE,
            store().load()?.publicWork?.single()?.steps?.single()?.kind)
        execution.checkpointWithPublicWork(StudioPublicWorkAttempt.capture(1, listOf(read), StudioPublicWorkState.BLOCKED)) {
            it.copy(phase = RunPhase.PAUSED)
        }
        execution.checkpoint { it.copy(phase = RunPhase.QUEUED) }
        assertTrue(execution.claim())
        val stale = StudioTimelineEntry(2, "安装工程 APK", StudioTimelineState.PASSED)
        execution.recordPublicWork(StudioPublicWorkAttempt.capture(1, listOf(stale)))
        val test = StudioTimelineEntry(1, "运行工程 JUnit", StudioTimelineState.PASSED)
        execution.complete("confirmed final answer", scope,
            work = StudioPublicWorkAttempt.capture(2, listOf(test), StudioPublicWorkState.PASSED))

        val restored = requireNotNull(store().load(scope, execution.record.sessionId))
        assertEquals(listOf(1, 2), restored.publicWork.map { it.number })
        assertEquals(listOf(StudioPublicWorkState.BLOCKED, StudioPublicWorkState.PASSED),
            restored.publicWork.map { it.outcome })
        assertEquals(listOf(StudioPublicWorkKind.READ_FILE, StudioPublicWorkKind.JUNIT),
            restored.publicWork.flatMap { it.steps }.map { it.kind })
        assertEquals(restored.publicWork, restored.publicWorkForConversation(null))
        assertEquals("confirmed final answer", restored.reply())
        assertEquals(restored.copy(publicWork = emptyList()).modelHistory(), restored.modelHistory())
        val wire = taskFile().readText()
        assertFalse(wire.contains("private path"))
        assertFalse(wire.contains("INSTALL"))

        val next = restored.forNext("next script", scope, false).copy(run = queued)
        store().start(next)
        assertTrue(requireNotNull(store().load(scope, restored.sessionId)).publicWork.isEmpty())
        assertEquals(restored.publicWork, store().tasks().first { it.changeId == restored.changeId }.publicWork)
        val other = restored.forNext("separate conversation", scope, true)
        assertTrue(other.publicWork.isEmpty())
    }

    @Test fun cancelledWorkReopensWithoutClaimingUnconfirmedToolResults() {
        val queued = StudioRun(RunKind.MODEL, "project", ApprovalMode.REQUEST, phase = RunPhase.QUEUED)
        val execution = StudioTaskExecution(store(), StudioTaskRecord(scope, "try build", run = queued))
        execution.start()
        assertTrue(execution.claim())
        val rows = listOf(StudioTimelineEntry(1, "构建 APK", StudioTimelineState.RUNNING))
        execution.finish(StudioTaskStatus.CANCELLED, "user cancelled",
            StudioPublicWorkAttempt.capture(1, rows, StudioPublicWorkState.CANCELLED))
        val reopened = requireNotNull(store().load(scope, execution.record.sessionId))
        assertEquals(StudioTaskStatus.CANCELLED, reopened.status)
        val work = reopened.publicWorkForConversation(null).single()
        assertEquals(StudioPublicWorkState.CANCELLED, work.outcome)
        assertEquals(StudioPublicWorkState.UNCONFIRMED, work.steps.single().state)
    }

    private fun taskFile() = files.root.resolve("studio-task.json")

    private fun store() = StudioTaskStore(taskFile())
}
