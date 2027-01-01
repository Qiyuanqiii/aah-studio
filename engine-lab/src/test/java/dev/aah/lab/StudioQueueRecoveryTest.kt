package dev.aah.lab

import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioQueueRecoveryTest {
    @get:Rule val files = TemporaryFolder()
    private val active = MutableStateFlow<StudioTaskExecution?>(null)
    private val scope = StudioTaskScope(TaskMode.PROJECT, "project", "", "")
    private val run = StudioRun(RunKind.MODEL, "local", ApprovalMode.REQUEST, minutes = 1)
    private fun open() = StudioTaskStore(File(files.root, "sessions"))

    private fun claim(initial: StudioRun = run): StudioTaskExecution {
        val store = open()
        val task = StudioTaskExecution(store, store.start(StudioTaskRecord(scope, "long task", run = initial)))
        assertTrue(task.claim())
        return task
    }

    private fun StudioTaskExecution.reopen(): StudioTaskExecution {
        val store = open()
        val saved = requireNotNull(store.load(scope, record.sessionId))
        assertEquals(record.changeId, saved.changeId)
        return StudioTaskExecution(store, saved)
    }

    @Test fun setupFailureReleasesOwnerAndLeavesOriginalTaskForConfirmation() = runBlocking {
        val task = claim()
        val failure = IllegalStateException("foreground notification failed")
        try {
            active.runClaimed(task) {
                assertSame(task, active.value)
                throw failure
            }
            fail("the service must see the failure")
        } catch (actual: IllegalStateException) {
            assertEquals(failure.message, actual.message)
            // Coroutine stack-trace recovery can copy the exception and retain the original as its cause.
            assertSame(failure, generateSequence<Throwable>(actual) { it.cause }.last())
        }
        assertNull(active.value)
        val restored = task.reopen()
        assertEquals(RunPhase.REVIEW, restored.record.phase)
        assertNull(nextStudioQueued(listOf(restored)))
        restored.checkpoint { it.resumeAfterConfirmation(strict = true, extra = false) }
        assertTrue(restored.claim())
        assertEquals(2, restored.record.run!!.attempt)
    }

    @Test fun exhaustedClockCannotRaceTheRunnerOrLeaveAnUnownedActiveTask() = runBlocking {
        val task = claim(run.copy(elapsed = 60_000))
        active.runClaimed(task) { fail("must not start any work") }
        assertNull(active.value)
        val restored = task.reopen()
        assertEquals(RunPhase.BUDGET, restored.record.phase)
        restored.checkpoint { it.resumeAfterConfirmation(strict = true, extra = false) }
        assertFalse(restored.claim())
        restored.checkpoint { it.resumeAfterConfirmation(strict = true, extra = true) }
        assertTrue(restored.claim())
        assertEquals(60_000L, restored.record.run!!.elapsed)
    }

    @Test fun setupFailureCannotReopenACancelledTask() {
        val task = claim()
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                active.runClaimed(task) {
                    task.finish(StudioTaskStatus.CANCELLED, "用户已取消")
                    error("foreground notification failed")
                }
            }
        }
        assertNull(active.value)
        val restored = task.reopen()
        assertEquals(RunPhase.CANCELLED, restored.record.phase)
        assertEquals("用户已取消", restored.record.endNote)
        assertFalse(restored.claim())
    }

    @Test fun serviceCancellationRetainsLeaseUntilOldWorkerHasFinished() = runBlocking {
        val task = claim()
        val stopping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val service = launch(start = CoroutineStart.UNDISPATCHED) {
            active.runClaimed(task) {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            stopping.complete(Unit)
                            release.await()
                            task.checkpoint { it.copy(elapsed = 1234) }
                        }
                    }
                }
                awaitCancellation()
            }
        }
        service.cancel()
        try {
            withTimeout(5_000) { stopping.await() }
            assertSame(task, active.value)
            assertFalse(service.isCompleted)
        } finally {
            release.complete(Unit)
            service.join()
        }
        assertNull(active.value)
        val saved = task.reopen().record
        assertEquals(RunPhase.REVIEW, saved.phase)
        assertEquals(1234L, saved.run!!.elapsed)
    }

    @Test fun submissionDuringServiceCleanupWakesOnceAfterRelease() = runBlocking {
        val first = claim()
        val jobs = mutableListOf(first)
        val startup = StudioQueueStartup()
        var starts = 0
        fun start() {
            if (startup.requestService { active.value == null && nextStudioQueued(jobs) != null }) starts++
        }
        val stopping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val service = launch(start = CoroutineStart.UNDISPATCHED) {
            active.runClaimed(first) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        stopping.complete(Unit)
                        release.await()
                    }
                }
            }
        }
        val wake = wakeAfterServiceExit(service, {
            assertTrue(service.isCompleted)
            assertNull(active.value)
        }, ::start)
        service.cancel()
        try {
            withTimeout(5_000) { stopping.await() }
            val store = open()
            jobs.add(StudioTaskExecution(store, store.start(StudioTaskRecord(scope, "next task", run = run))))
            start()
            yield()
            assertEquals(0, starts)
            assertSame(first, active.value)
        } finally {
            release.complete(Unit)
            service.join()
            wake.join()
        }
        assertEquals(RunPhase.REVIEW, first.record.phase)
        assertEquals(1, starts)
        start()
        assertEquals(1, starts)
        assertTrue(requireNotNull(nextStudioQueued(jobs)).claim())
        assertEquals(RunPhase.ACTIVE, jobs.last().record.phase)
    }

    @Test fun leavingForegroundDuringCleanupPreservesQueueUntilResume() = runBlocking {
        val drain = Job()
        val store = open()
        val task = StudioTaskExecution(store, store.start(StudioTaskRecord(scope, "next task", run = run)))
        val startup = StudioQueueStartup()
        var foreground = true
        var starts = 0
        fun start() {
            if (startup.requestService { nextStudioQueued(listOf(task)) != null }) starts++
        }
        val wake = wakeAfterServiceExit(drain, {
            if (!foreground) throw TaskHold(RunPhase.WAITING, "请在前台重新确认")
        }, ::start)
        yield()
        foreground = false
        drain.cancel()
        wake.join()
        assertEquals(0, starts)
        assertEquals(RunPhase.QUEUED, task.reopen().record.phase)
        foreground = true
        start()
        assertEquals(1, starts)
        assertTrue(task.claim())
    }

    @Test fun noForegroundLeaseDoesNotRewriteOrReorderDurableSubmissions() {
        val store = open()
        val jobs = listOf("first", "second").map { name ->
            StudioTaskExecution(store, store.start(StudioTaskRecord(scope, name, run = run)))
        }
        val original = jobs.map { it.reopen().record }
        val startup = StudioQueueStartup()
        var unlocked = false
        var launches = 0
        fun wake() = startup.startWithForeground(
            { nextStudioQueued(jobs) != null }, { unlocked }, { launches++ }, {
                // Match the system-denial path; visiting it would remove both from normal FIFO.
                jobs.forEach { task -> task.checkpoint { it.copy(phase = RunPhase.REVIEW) } }
            },
        )
        repeat(2) { wake() }
        assertEquals(0, launches)
        assertEquals(original, jobs.map { it.reopen().record })
        unlocked = true
        repeat(2) { wake() }
        assertEquals(1, launches)
        assertSame(jobs[0], nextStudioQueued(jobs))
        assertTrue(jobs[0].claim())
        assertSame(jobs[1], nextStudioQueued(jobs))
    }

    @Test fun interruptedTurnPreservesCheckpointsAndNeedsManualContinuation() = runBlocking {
        val task = claim(run.copy(requests = 8, executed = mapOf("op" to "already done")))
        task.updateAgentProgress { it.copy(goal = "finish tests") }
        task.recordGradleJob("build-1", "project")
        active.runClaimed(task) {
            task.recordRunFailure(EngineTurnInterrupted("Codex connection lost"), "Codex connection lost", 4567)
        }
        val restored = task.reopen()
        assertEquals(StudioTaskStatus.RUNNING, restored.record.status)
        assertEquals(RunPhase.PAUSED, restored.record.phase)
        assertEquals("Codex connection lost", restored.record.run!!.reason)
        assertNull(nextStudioQueued(listOf(restored)))
        restored.checkpoint { it.resumeAfterConfirmation(strict = true, extra = false) }
        assertTrue(restored.claim())
        val next = restored.record
        val resumed = requireNotNull(next.run)
        assertEquals(2, resumed.attempt)
        assertEquals(4567L, resumed.elapsed)
        assertEquals(8, resumed.requests)
        assertEquals(run.limit, resumed.limit)
        assertEquals("already done", resumed.executed["op"])
        assertEquals("finish tests", next.agentProgress.goal)
        assertEquals("build-1", next.gradleJobs.single().jobId)
    }

    @Test fun turnBoundaryChecksFreshTimeAndRequestBudgetBeforePendingReceipts() {
        val pending = run.copy(pending = mapOf("op" to "git_push"))
        fun interrupted(initial: StudioRun, elapsed: Long): StudioTaskRecord {
            val task = claim(initial)
            task.recordRunFailure(EngineTurnInterrupted("limit"), "limit", elapsed)
            return task.reopen().record.also {
                assertEquals(pending.pending, it.run!!.pending)
                assertTrue(it.requiresManualReview)
            }
        }
        assertEquals(RunPhase.REVIEW, interrupted(pending, 59_999).phase)
        assertEquals(RunPhase.BUDGET, interrupted(pending, 60_000).phase)
        assertEquals(RunPhase.BUDGET, interrupted(pending.copy(requests = run.limit), 100).phase)
    }

    @Test fun manualCancelPersistsElapsedBeforeStoppingTheRunner() {
        val task = claim()
        val clock = StudioAttemptClock(task, 1, RunClock(base = 0, start = 100))
        var atStop: StudioTaskRecord? = null
        task.cancelFromQueue(null, clock, { 3_700L }) { atStop = task.reopen().record }
        val saved = requireNotNull(atStop)
        assertEquals(StudioTaskStatus.CANCELLED, saved.status)
        assertEquals(3_600L, saved.run!!.elapsed)

        task.recordRunFailure(CancellationException("late"), "late", 4_800L)
        task.complete("late", scope, outcome = "late", elapsed = 5_100L)
        assertEquals(saved, task.reopen().record)
    }

    @Test fun cancellingAResumedTaskCountsPriorWorkButNotDecisionTime() {
        val task = claim()
        task.checkpoint { it.copy(phase = RunPhase.PAUSED, elapsed = 1_200L) }
        task.checkpoint { it.resumeAfterConfirmation(strict = false, extra = false) }
        assertTrue(task.claim())
        val resumed = task.record.run!!
        val timing = RunClock(resumed.elapsed, start = 100)
        task.checkpoint { it.copy(phase = RunPhase.WAITING) }
        timing.transition(2_500L, RunPhase.WAITING)

        task.cancelFromQueue(null, StudioAttemptClock(task, resumed.attempt, timing), { 82_500L }) {}
        assertEquals(3_600L, task.reopen().record.run!!.elapsed)
    }

    @Test fun cancellationIgnoresClocksFromOtherTasksAndInactiveAttempts() {
        fun cancel(task: StudioTaskExecution, clock: StudioAttemptClock) {
            val prior = task.record.run!!.elapsed
            task.cancelFromQueue(null, clock, { error("unrelated clock") }) {}
            val saved = task.reopen().record
            assertEquals(RunPhase.CANCELLED, saved.phase)
            assertEquals(prior, saved.run!!.elapsed)
        }
        val timing = RunClock(base = 0, start = 100)
        val owner = claim()
        cancel(claim(), StudioAttemptClock(owner, 1, timing))
        assertEquals(RunPhase.ACTIVE, owner.reopen().record.phase)
        val resumed = claim(run.copy(attempt = 1, elapsed = 700L))
        cancel(resumed, StudioAttemptClock(resumed, 1, timing))
        for (phase in listOf(RunPhase.QUEUED, RunPhase.PAUSED)) {
            val task = claim()
            task.checkpoint { it.copy(phase = RunPhase.PAUSED, elapsed = 700L) }
            if (phase == RunPhase.QUEUED) task.checkpoint { it.resumeAfterConfirmation(false, false) }
            cancel(task, StudioAttemptClock(task, 1, timing))
        }
    }

    @Test fun cancellingCannotRollBackANewerCheckpoint() {
        val task = claim()
        val clock = StudioAttemptClock(task, 1, RunClock(base = 0, start = 100))
        task.checkpoint { it.copy(elapsed = 5_000L) }
        task.cancelFromQueue(null, clock, { 3_700L }) {}
        assertEquals(5_000L, task.reopen().record.run!!.elapsed)
    }

    @Test fun explicitCancellationDenialAndUnrelatedErrorsStayTerminal() = runBlocking {
        val cancelled = claim()
        active.runClaimed(cancelled) {
            cancelled.finish(StudioTaskStatus.CANCELLED)
            cancelled.recordRunFailure(EngineTurnInterrupted("late"), "late", 50)
        }
        assertEquals(RunPhase.CANCELLED, cancelled.reopen().record.phase)
        val denied = claim()
        denied.recordRunFailure(ToolApprovalDenied("denied"), "denied", 100)
        assertEquals(RunPhase.CANCELLED, denied.reopen().record.phase)
        val failed = claim()
        failed.recordRunFailure(IOException("invalid"), "invalid", 200)
        assertEquals(RunPhase.FAILED, failed.reopen().record.phase)
    }
}
