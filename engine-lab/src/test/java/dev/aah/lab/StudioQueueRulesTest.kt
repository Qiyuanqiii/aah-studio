package dev.aah.lab

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StudioQueueRulesTest {
    private val a = StudioProjectRoot.newGrant("a", "Sample", "content://local/tree/team%3AA", 11)
    private val b = StudioProjectRoot.newGrant("b", "Sample", "content://local/tree/team%3AB%2B1", 12)
    private val alias = "content://local/tree/team%3A/document/team%3AB+1"
    private val run = StudioRun(RunKind.MODEL, "Sample", ApprovalMode.AUTO)
    private val record = StudioTaskRecord(
        StudioTaskScope(TaskMode.PROJECT, a.uri, "", ""), "edit both",
        run = run, projects = StudioTaskProjects(a, listOf(b)),
    )

    @Test fun existingSaveCompletesBeforeRunnerAndOtherProjectsRemainIndependent() = runBlocking {
        val writers = StudioProjectWriters()
        var started = false
        val job = writers.write(alias, { false }) {
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                writers.awaitPriorWrites(record)
                started = true
            }
            assertFalse(started)
            assertThrows(ProjectAccessException::class.java) {
                writers.write(b.uri, { false }) { fail("same document entered twice") }
            }
            assertEquals(1, writers.write("content://remote/tree/team%3AB%2B1", { false }) { 1 })
            assertEquals(2, writers.write("content://local/tree/team%3AB%201", { false }) { 2 })
            waiter
        }
        job.join()
        assertTrue(started)
    }

    @Test fun reservationIsCheckedAtExecutionTimeAndFailedSavesDoNotLeak() {
        val writers = StudioProjectWriters()
        val waiting = record.copy(run = run.copy(phase = RunPhase.WAITING))
        assertFalse(studioProjectReserved(alias, null, listOf(waiting)))
        for (active in listOf(waiting, record.copy(status = StudioTaskStatus.CANCELLED))) {
            assertThrows(ProjectAccessException::class.java) {
                writers.write(alias, { studioProjectReserved(alias, active, emptyList()) }) { fail("still owned") }
            }
        }
        assertThrows(IllegalStateException::class.java) { writers.write(alias, { false }) { error("provider failed") } }
        assertEquals("saved", writers.write(b.uri, { false }) { "saved" })
    }

    @Test fun neverReplayUnknownMultiProjectOrGitWriteAfterProcessLoss() {
        val prior = run.copy(phase = RunPhase.ACTIVE, pending = mapOf("id" to "${b.id} · apply_project_patch"))
        val task = record.copy(run = prior)
        val restored = task.recoverRun(prior)
        assertEquals(RunPhase.REVIEW, restored.phase)
        assertEquals(prior.pending, restored.pending)
        assertTrue(task.copy(run = restored).requiresManualReview)
        for (name in listOf("git_push", "git_commit")) {
            assertTrue(task.copy(projects = null, run = prior.copy(pending = mapOf("key" to name))).requiresManualReview)
        }
        // The single-project ledger has its own file reconciliation path.
        assertFalse(task.copy(projects = null).requiresManualReview)
        assertFalse(record.requiresManualReview)
    }

    @Test fun relaunchKeepsHumanAndBudgetDecisionsAndDoesNotStartPaidWork() {
        for (phase in RunPhase.entries.filterNot { it.ended }) {
            val prior = run.copy(phase = phase, requests = 14, repairs = 1)
            val restored = record.copy(run = prior).recoverRun(prior)
            assertEquals(if (phase.group == 0) RunPhase.REVIEW else phase, restored.phase)
            assertEquals(14, restored.requests)
            assertEquals(1, restored.repairs)
        }
    }

    @Test fun rejectFilesBeforeStartingAFrozenTurnIncludingRetry() {
        record.checkTurnAttachments(false)
        assertThrows(IllegalArgumentException::class.java) { record.checkTurnAttachments(true) }
        assertThrows(IllegalArgumentException::class.java) {
            record.copy(hasTurnAttachments = true).checkTurnAttachments(false)
        }
        record.copy(projects = null).checkTurnAttachments(true)
    }
}
