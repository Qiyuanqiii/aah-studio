package dev.aah.lab

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class StudioRunTest {
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/a", "https://example.org", "test")
    private val run = StudioRun(RunKind.MODEL, "example", ApprovalMode.AUTO)

    @Test fun pauseAtRoundLimitDoesNotEnlargeTotalBudgetAndExtraRequiresConsent() {
        val paused = run.copy(requests = 24, limit = 48, phase = RunPhase.PAUSED, repairs = 1)
        val next = paused.resumeAfterConfirmation(strict = true, extra = true)
        assertEquals(RunPhase.QUEUED, next.phase)
        assertEquals(ApprovalMode.REQUEST, next.approval)
        assertEquals(24, next.limit - next.requests)
        assertEquals(paused.minutes, next.minutes)
        assertEquals(paused.rounds, next.rounds)
        assertEquals(1, next.repairs)
        val exhausted = paused.copy(phase = RunPhase.BUDGET, limit = 24)
        assertEquals(exhausted, exhausted.resumeAfterConfirmation(strict = false, extra = false))
        val extended = exhausted.resumeAfterConfirmation(strict = false, extra = true)
        assertEquals(48, extended.limit)
        assertEquals(exhausted.minutes + 12, extended.minutes)
        assertEquals(exhausted.rounds + 1, extended.rounds)
        assertEquals(extended, extended.resumeAfterConfirmation(strict = false, extra = true))
    }

    @Test fun legacyRunsUseCodexAndUnknownEnginesCannotBeSilentlyReplaced() {
        val legacy = JsonObject(run.json() - "engine")
        assertEquals(AgentEngineKind.CODEX, StudioRun.read(legacy).engine)
        assertThrows(IllegalArgumentException::class.java) {
            StudioRun.read(JsonObject(legacy + ("engine" to JsonPrimitive("FUTURE"))))
        }
        for (manual in listOf(RunKind.BUILD, RunKind.TEST)) {
            val local = run.copy(kind = manual)
            assertFalse("engine" in local.json())
            assertEquals(local, StudioRun.read(local.json()))
        }
    }

    @Test fun legacyReceiptKeysSurviveLoadSaveAndManualRetry() {
        val args = Json.parseToJsonElement("""{"edits":[{"z":2,"a":1}]}""").jsonObject
        val legacyId = studioDigest("apply_project_patch" + JsonObject(args.toSortedMap()))
        val oldJson = JsonObject(run.copy(executed = mapOf(legacyId to "已执行")).json() - "receiptFormat")
        val decoded = StudioRun.read(oldJson)
        val retry = requireNotNull(StudioTaskRecord(scope, "Retry", status = StudioTaskStatus.FAILED, run = decoded)
            .retryRecord().run)
        for (state in listOf(decoded, StudioRun.read(decoded.json()), retry)) {
            assertEquals(StudioReceiptFormat.LEGACY, state.receiptFormat)
            assertTrue(operationId("apply_project_patch", args, null, state.receiptFormat) in state.executed)
        }
        assertNotEquals(legacyId, operationId("apply_project_patch", args, null))
        assertThrows(IllegalArgumentException::class.java) {
            StudioRun.read(JsonObject(oldJson + ("receiptFormat" to JsonPrimitive("UNKNOWN"))))
        }
    }

    @Test fun restartAndRetryKeepQueuedEngineWhileNextTurnCanSwitch() {
        val file = Files.createTempDirectory("studio-engines").resolve("tasks.json").toFile()
        val original = StudioTaskRecord(scope, "first", run = run.copy(engine = AgentEngineKind.KOTLIN))
        StudioTaskStore(file).start(original)
        val store = StudioTaskStore(file)
        val claimed = store.claim(store.load()!!)!!
        val recovered = claimed.run!!.interrupted(readOnly = true)
        assertEquals(RunPhase.QUEUED, recovered.phase)
        assertEquals(AgentEngineKind.KOTLIN, recovered.engine)
        val requeued = store.save(claimed.copy(run = recovered))
        val resumed = store.claim(requeued)!!
        val failed = store.save(resumed.copy(status = StudioTaskStatus.FAILED))
        val retry = store.start(failed.retryRecord())
        val retryRun = requireNotNull(retry.run)
        assertEquals(ApprovalMode.REQUEST, retryRun.approval)
        assertEquals(AgentEngineKind.KOTLIN, retryRun.engine)
        assertEquals(failed.changeId, retryRun.fact("retryOf"))
        val done = store.save(retry.complete("done", scope))
        val next = store.start(done.forNext("next", scope, false).copy(run = run))
        assertEquals(original.sessionId, next.sessionId)
        assertEquals(AgentEngineKind.CODEX, next.run!!.engine)
        val archived = StudioTaskStore(file).tasks().associateBy { it.changeId }
        assertEquals(AgentEngineKind.KOTLIN, archived.getValue(failed.changeId).run!!.engine)
        assertEquals(AgentEngineKind.KOTLIN, archived.getValue(retry.changeId).run!!.engine)
    }

    @Test fun restoredQueueHasOneClaimAndCancellationWinsOverLateResults() {
        val file = Files.createTempDirectory("studio-run").resolve("tasks.json").toFile()
        val store = StudioTaskStore(file)
        store.start(StudioTaskRecord(scope, "one", run = run))
        val execution = StudioTaskExecution(store, StudioTaskStore(file).load()!!)
        assertTrue(execution.claim())
        assertFalse(execution.claim())
        execution.checkpoint { it.copy(requests = 9, elapsed = 5000).note("Bearer sensitive") }
        execution.finish(StudioTaskStatus.CANCELLED)
        execution.complete("late", scope)
        val cancelled = store.load()!!
        assertEquals(RunPhase.CANCELLED, cancelled.phase)
        assertFalse(file.readText().contains("sensitive"))
        store.start(cancelled.forNext("new", scope, false).copy(run = run))
        assertEquals(2, store.tasks().size)
        assertEquals(9, store.tasks().single { it.changeId == cancelled.changeId }.run!!.requests)
    }

    @Test fun neverReplayUncertainWritesOrStaleApprovals() {
        val busy = run.copy(phase = RunPhase.ACTIVE, attempt = 1)
        assertEquals(RunPhase.QUEUED, busy.interrupted(true).phase)
        assertEquals(RunPhase.REVIEW, busy.copy(attempt = 2).interrupted(true).phase)
        val pending = busy.copy(pending = mapOf("hash" to "write_file"))
        assertEquals(RunPhase.REVIEW, StudioRun.read(pending.json()).interrupted(true).phase)
        assertEquals(RunPhase.WAITING, busy.copy(phase = RunPhase.WAITING).interrupted(true).phase)
        assertEquals(RunPhase.PAUSED, busy.copy(phase = RunPhase.PAUSING).interrupted(true).phase)
    }
}
