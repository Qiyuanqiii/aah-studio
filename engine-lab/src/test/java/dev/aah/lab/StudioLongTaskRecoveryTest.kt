package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioLongTaskRecoveryTest {
    @get:Rule val files = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/project", "https://test.invalid", "test")

    private fun store() = StudioTaskStore(files.root.resolve("tasks.json"))

    private fun startTask(): StudioTaskExecution {
        val run = StudioRun(RunKind.MODEL, "Project", ApprovalMode.AUTO, requests = 27, elapsed = 520_000L)
        return StudioTaskExecution(store(), StudioTaskRecord(scope, "Update the source and verify it", run = run))
            .apply { start(); assertTrue(claim()) }
    }

    private fun ledger(task: StudioTaskExecution) =
        StudioToolLedger(task, StudioDevelopment(task), {}, { it }) { error("No Gradle jobs") }

    private suspend fun resumeAfterRestart(task: StudioTaskExecution, hold: TaskHold): StudioTaskExecution {
        task.checkpoint { it.copy(phase = hold.phase, reason = hold.message.orEmpty()) }
        val reopened = store()
        val saved = StudioQueueRestore(reopened.tasks()).pending.single()
        val restored = requireNotNull(reopened.restore(saved, saved.recoverRun(requireNotNull(saved.run))))
        val resumed = StudioTaskExecution(reopened, restored)
        assertEquals(hold.phase, resumed.record.phase)
        assertFalse(resumed.claim())
        resumed.checkpoint { it.resumeAfterConfirmation(strict = true, extra = false) }
        assertTrue(resumed.claim())
        StudioAgentInteractionController(promptTimeoutMillis = 0).restore(resumed)
        return resumed
    }

    @Test fun outputLimitKeepsTheApprovedPlanAndWriteReceiptUntilConfirmedResume() = runBlocking {
        val task = startTask()
        val id = task.record.changeId
        val plan = StudioAgentPlan("plan", id, "Update source", listOf("Write A.kt", "Verify A.kt"),
            StudioAgentPlanReview.APPROVED)
        task.updateAgentProgress { it.copy(plan = plan) }
        val args = buildJsonObject { put("path", "app/src/main/A.kt"); put("content", "class A") }
        val operation = operationId("write_file", args, null)
        ledger(task).apply {
            before("write_file", args, "absent", null)
            after("write_file", args, buildJsonObject { put("success", true) })
        }
        val run = requireNotNull(task.record.run)
        assertTrue(operation in run.executed)
        val hold = assertThrows(TaskHold::class.java) {
            run.requireCompletedModelResult(RunResult("failed", ""), false,
                RelayFailure.stream(ResponsesStreamIssue.OUTPUT_LIMIT), "failed")
        }
        assertEquals(RunPhase.PAUSED, hold.phase)
        val resumed = resumeAfterRestart(task, hold)
        val next = requireNotNull(resumed.record.run)
        assertEquals(id, resumed.record.changeId)
        assertEquals(plan, resumed.record.agentProgress.plan)
        assertEquals(ApprovalMode.REQUEST, next.approval)
        assertEquals(run.attempt + 1, next.attempt)
        assertEquals(run.elapsed, next.elapsed)
        assertEquals(run.requests, next.requests)
        assertEquals(run.executed, next.executed)
        val replay = try {
            ledger(resumed).before("write_file", args, studioDigest("class A"), null)
            error("Replayed a completed write")
        } catch (blocked: TaskHold) { blocked }
        assertEquals(RunPhase.REVIEW, replay.phase)
        val reviewed = resumeAfterRestart(resumed, replay)
        assertTrue(requireNotNull(reviewed.record.run).pending.isEmpty())
        reviewed.beforeTool("read_file")
        reviewed.complete("Verified A.kt", scope)
        val done = store().tasks().single()
        assertEquals(id, done.changeId)
        assertEquals(RunPhase.DONE, done.phase)
        assertEquals(run.executed, done.run?.executed)
    }

    @Test fun cancellationDuringNetworkHoldWinsOverAnInFlightRestore() {
        val task = startTask()
        val hold = assertThrows(TaskHold::class.java) {
            requireNotNull(task.record.run).requireCompletedModelResult(RunResult("failed", ""), false,
                RelayFailure.upstream(429), "failed")
        }
        task.checkpoint { it.copy(phase = hold.phase) }
        val reopened = store()
        val snapshot = StudioQueueRestore(reopened.tasks()).pending.single()
        assertEquals(RunPhase.NETWORK, snapshot.phase)
        task.finish(StudioTaskStatus.CANCELLED)
        assertNull(reopened.restore(snapshot, snapshot.recoverRun(requireNotNull(snapshot.run))))
        assertTrue(StudioQueueRestore(reopened.tasks()).pending.isEmpty())
        assertEquals(RunPhase.CANCELLED, reopened.load()?.phase)
    }
}
