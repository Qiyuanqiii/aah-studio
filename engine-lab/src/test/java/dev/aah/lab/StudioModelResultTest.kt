package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioModelResultTest {
    private val run = StudioRun(RunKind.MODEL, "Files", ApprovalMode.AUTO, requests = 24, limit = 25)
    private val note = "Choose a file first."
    private val failed = RunResult("failed", "")

    private fun hold(state: StudioRun, exhausted: Boolean, failure: RelayFailure?, turnRequests: Int = 0) =
        assertThrows(TaskHold::class.java) {
            state.requireCompletedModelResult(failed, exhausted, failure, "failed", turnRequests = turnRequests)
        }.phase

    private fun assertRejected(failure: RelayFailure, turnRequests: Int = 0) {
        assertFalse(failure.retryable)
        val error = assertThrows(IllegalStateException::class.java) {
            run.requireCompletedModelResult(failed, false, failure, "failed", turnRequests = turnRequests)
        }
        assertEquals(failure.detail, error.message)
    }

    @Test fun aValidatedRefusalRemainsAFailureEvenOnTheLastPermittedRequest() {
        for (state in listOf(run, run.copy(requests = 25))) {
            val failure = assertThrows(IllegalStateException::class.java) {
                state.requireCompletedModelResult(RunResult(AAH_REFUSED, note), true, null, "failed")
            }
            assertEquals(note, failure.message)
        }
    }

    @Test fun outputLimitAfterContinuationWaitsForConfirmation() {
        val failure = RelayFailure.stream(ResponsesStreamIssue.OUTPUT_LIMIT)
        assertEquals(RunPhase.PAUSED, hold(run, false, failure))
    }

    @Test fun throttlingWaitsForTheNetworkWithoutAnAutomaticRetry() {
        val failure = RelayFailure.upstream(429)
        assertFalse(failure.retryable)
        assertEquals(RunPhase.NETWORK, hold(run, false, failure))
    }

    @Test fun localRequestSizeLimitAfterTurnProgressRequiresConfirmationWithinBudget() {
        val failure = RelayFailure(RelayFailureKind.LOCAL_REQUEST, 413, "Request too large")
        assertFalse(failure.retryable)
        assertEquals(RunPhase.PAUSED, hold(run, false, failure, turnRequests = 1))
        assertEquals(RunPhase.BUDGET, hold(run.copy(requests = 25), false, failure, turnRequests = 1))
    }

    @Test fun oversizedFirstRequestsAndOtherRejectionsRemainFailures() {
        assertRejected(RelayFailure(RelayFailureKind.LOCAL_REQUEST, 413, "Request too large"), turnRequests = 0)
        assertRejected(RelayFailure.upstream(413), turnRequests = 1)
        assertRejected(RelayFailure(RelayFailureKind.LOCAL_REQUEST, 422, "Invalid request"), turnRequests = 1)
    }

    @Test fun taskBudgetTakesPriorityOverOutputLimitsAndThrottling() {
        for (failure in listOf(RelayFailure.stream(ResponsesStreamIssue.OUTPUT_LIMIT), RelayFailure.upstream(429))) {
            assertEquals(RunPhase.BUDGET, hold(run.copy(requests = 25), false, failure))
        }
    }

    @Test fun invalidResponsesAndRejectedRequestsRemainFailures() {
        assertRejected(RelayFailure.stream(ResponsesStreamIssue.INVALID_JSON))
        assertRejected(RelayFailure.stream(ResponsesStreamIssue.CONTENT_FILTER))
        assertRejected(RelayFailure.upstream(401))
        assertRejected(RelayFailure.upstream(400))
    }

    @Test fun otherFailuresKeepTheirQuotaAndNetworkHandling() {
        assertEquals(RunPhase.PAUSED, hold(run, true, null))
        assertEquals(RunPhase.BUDGET, hold(run.copy(requests = 25), false, null))
        assertEquals(RunPhase.NETWORK, hold(run, false, RelayFailure.upstream(503)))
        run.copy(requests = 25).requireCompletedModelResult(RunResult("completed", "done"), true, null, "failed")
    }
}
