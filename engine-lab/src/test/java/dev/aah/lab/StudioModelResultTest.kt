package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioModelResultTest {
    private val run = StudioRun(RunKind.MODEL, "Files", ApprovalMode.AUTO, requests = 24, limit = 25)
    private val note = "Choose a file first."

    @Test fun aValidatedRefusalRemainsAFailureEvenOnTheLastPermittedRequest() {
        for (state in listOf(run, run.copy(requests = 25))) {
            val failure = assertThrows(IllegalStateException::class.java) {
                state.requireCompletedModelResult(RunResult(AAH_REFUSED, note), true, null, "failed")
            }
            assertEquals(note, failure.message)
        }
    }

    @Test fun otherFailuresKeepTheirQuotaAndNetworkHandling() {
        val result = RunResult("failed", "")
        fun hold(state: StudioRun, exhausted: Boolean, failure: RelayFailure?) =
            assertThrows(TaskHold::class.java) {
                state.requireCompletedModelResult(result, exhausted, failure, "failed")
            }.phase
        assertEquals(RunPhase.PAUSED, hold(run, true, null))
        assertEquals(RunPhase.BUDGET, hold(run.copy(requests = 25), false, null))
        assertEquals(RunPhase.NETWORK, hold(run, false, RelayFailure.upstream(503)))
        run.copy(requests = 25).requireCompletedModelResult(RunResult("completed", "done"), true, null, "failed")
    }
}
