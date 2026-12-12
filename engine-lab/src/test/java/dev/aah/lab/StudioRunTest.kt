package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class StudioRunTest {
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/a", "https://example.org", "test")
    private val run = StudioRun(RunKind.MODEL, "example", ApprovalMode.AUTO)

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
