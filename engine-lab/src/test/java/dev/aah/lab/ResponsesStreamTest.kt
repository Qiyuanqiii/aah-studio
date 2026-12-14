package dev.aah.lab

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsesStreamTest {
    private val allowed = setOf("write_file")
    private val completed = """{"type":"response.completed","response":{"output":[]}}"""

    @Test
    fun relaysOpenAiFormatResponsesEventsIncludingDeepSeekReasoning() {
        val sse = ": heartbeat\n\n" + event(
            """{"type":"response.reasoning_text.delta","delta":"test","sequence_number":2}""",
        ) + event(
            """{"type":"response.output_item.added","item":{"type":"function_call","name":"write_file"},"sequence_number":3}""",
        ) + event(
            """{"type":"response.completed","response":{"output":[{"type":"reasoning"},{"type":"function_call","name":"write_file"},{"type":"message"}]}}""",
        )
        assertEquals(sse, read(sse.replace("\n", "\r\n"), 10_000))
    }

    @Test
    fun honorsTheServersIdleWindowWithoutChangingUnadvertisedConnections() {
        assertEquals(4_000L, modelKeepAliveMillis("timeout=5, max=100"))
        assertEquals(19_000L, modelKeepAliveMillis("max=123, Timeout = \"20\""))
        assertEquals(0L, modelKeepAliveMillis("timeout=1"))
        assertEquals(0L, modelKeepAliveMillis("timeout=0"))
        listOf(null, "", "max=30", "timeout=-3", "timeout=unknown", "timeout=5000000000")
            .forEach { assertEquals(null, modelKeepAliveMillis(it)) }
    }

    @Test
    fun returnsOnlyCompletedOutputAndRejectsContradictoryTerminalStatus() {
        val response = """{"type":"response.completed","response":{"status":"completed","output":[{"type":"message"}]}}"""
        val output = readResponsesEvents(Buffer().writeUtf8(event(response)), allowed, 4096) {}
        assertEquals("""[{"type":"message"}]""", output.toString())
        for (status in listOf("failed", "incomplete", "in_progress")) {
            assertIssue(ResponsesStreamIssue.INVALID_JSON, event(response.replace("\"completed\"", "\"$status\"")))
        }
    }

    @Test
    fun distinguishesAnExceededByteBudgetFromAStreamThatEndedEarly() {
        val stream = event(completed)
        val bytes = stream.toByteArray().size.toLong()
        assertEquals(stream, read(stream, bytes))
        assertIssue(ResponsesStreamIssue.BYTE_LIMIT, stream, bytes - 1)
        assertIssue(ResponsesStreamIssue.BYTE_LIMIT, "a".repeat(32), 16)
        assertIssue(ResponsesStreamIssue.ENDED_EARLY, "event: response.created\n\n")
        assertIssue(ResponsesStreamIssue.ENDED_EARLY, "data: ${completed.take(24)}")
    }

    @Test
    fun refusesAnOversizedSingleEventEvenWithALargeStreamBudget() {
        val source = Buffer()
        val field = "data: " + "x".repeat(8192) + "\n"
        repeat(1025) { source.writeUtf8(field) }
        source.writeUtf8("\n" + event(completed))
        val failure = assertThrows(ResponsesStreamException::class.java) {
            readResponsesEvents(source, allowed, 256L * 1024 * 1024) { }
        }
        assertEquals(ResponsesStreamIssue.BYTE_LIMIT, failure.issue)
    }

    @Test
    fun reportsOnlyDocumentedIncompleteReasons() {
        fun incomplete(reason: String) = event(
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"$reason"}}}""",
        )
        assertIssue(ResponsesStreamIssue.OUTPUT_LIMIT, incomplete("max_output_tokens"))
        assertIssue(ResponsesStreamIssue.CONTENT_FILTER, incomplete("content_filter"))
        val undisclosed = "sensitive unpublished upstream reason"
        val error = assertIssue(ResponsesStreamIssue.INCOMPLETE, incomplete(undisclosed))
        assertFalse(error.message.orEmpty().contains(undisclosed))
    }

    @Test
    fun keepsTheItemAndFunctionAllowlistsWithoutEchoingServiceData() {
        val deniedType = "sensitive-upstream-type"
        val unsupported = assertIssue(
            ResponsesStreamIssue.UNSUPPORTED_OUTPUT,
            event("""{"type":"response.completed","response":{"output":[{"type":"$deniedType"}]}}"""),
        )
        assertFalse(unsupported.message.orEmpty().contains(deniedType))
        val deniedName = "sensitive-upstream-tool"
        val unauthorized = assertIssue(
            ResponsesStreamIssue.UNAUTHORIZED_TOOL,
            event("""{"type":"response.output_item.added","item":{"type":"function_call","name":"$deniedName"}}"""),
        )
        assertFalse(unauthorized.message.orEmpty().contains(deniedName))
        assertIssue(
            ResponsesStreamIssue.UNAUTHORIZED_TOOL,
            event("""{"type":"response.completed","response":{"output":[{"type":"function_call","name":"write_file","namespace":"unknown"}]}}"""),
        )
    }

    @Test
    fun reportsMalformedFieldsAndFailedEventsWithoutEchoingPayloads() {
        assertIssue(ResponsesStreamIssue.INVALID_JSON, "data: {unclosed\n\n")
        assertIssue(ResponsesStreamIssue.INVALID_JSON, event("""{"type":"response.completed","response":{}}"""))
        val error = assertIssue(
            ResponsesStreamIssue.FAILED_EVENT,
            event("""{"type":"error","message":"sensitive upstream error"}"""),
        )
        assertFalse(error.message.orEmpty().contains("sensitive upstream error"))
    }

    @Test
    fun marksOnlySelectedUpstreamStatusesRetryable() {
        for (status in listOf(502, 503, 504)) {
            val failure = RelayFailure.upstream(status)
            assertTrue(failure.retryable)
            assertEquals(RelayFailureKind.UPSTREAM_TEMPORARY, failure.kind)
            assertEquals(status, failure.status)
            assertEquals(status as Int?, failure.upstreamStatus)
        }
        val terminal = mapOf(
            401 to RelayFailureKind.UPSTREAM_AUTH,
            403 to RelayFailureKind.UPSTREAM_AUTH,
            429 to RelayFailureKind.UPSTREAM_THROTTLED,
            302 to RelayFailureKind.UPSTREAM_REJECTED,
            408 to RelayFailureKind.UPSTREAM_REJECTED,
            500 to RelayFailureKind.UPSTREAM_REJECTED,
        )
        for ((status, reason) in terminal) {
            val failure = RelayFailure.upstream(status)
            assertEquals(reason, failure.kind)
            assertFalse(failure.retryable)
            assertEquals(422, failure.status)
            assertEquals(status as Int?, failure.upstreamStatus)
        }
    }

    @Test
    fun distinguishesOutputLimitsFromTransportAndPermanentStreamFailures() {
        val interrupted = RelayFailure.stream(ResponsesStreamIssue.ENDED_EARLY)
        assertTrue(interrupted.retryable)
        assertEquals(RelayFailureKind.TRANSPORT_TEMPORARY, interrupted.kind)
        assertEquals(502, interrupted.status)
        val truncated = RelayFailure.stream(ResponsesStreamIssue.OUTPUT_LIMIT)
        assertEquals(RelayFailureKind.MODEL_OUTPUT_LIMIT, truncated.kind)
        assertFalse(truncated.retryable)
        assertEquals(422, truncated.status)
        for (issue in ResponsesStreamIssue.entries - setOf(ResponsesStreamIssue.ENDED_EARLY, ResponsesStreamIssue.OUTPUT_LIMIT)) {
            val failure = RelayFailure.stream(issue)
            assertEquals(RelayFailureKind.LOCAL_RESPONSE_VALIDATION, failure.kind)
            assertFalse(failure.retryable)
            assertEquals(422, failure.status)
        }
    }

    @Test
    fun stopsTemporaryFailuresFromRetryingAfterTheSharedRequestBudgetIsSpent() {
        val temporary = RelayFailure.upstream(503)
        assertEquals(temporary, temporary.withinBudget(true))
        val exhausted = temporary.withinBudget(false)
        assertEquals(RelayFailureKind.MODEL_BUDGET, exhausted.kind)
        assertFalse(exhausted.retryable)
        assertEquals(422, exhausted.status)
        assertEquals(503 as Int?, exhausted.upstreamStatus)
        val throttle = RelayFailure.upstream(429)
        assertEquals(throttle, throttle.withinBudget(false))
    }

    private fun event(json: String): String = "event: test\ndata: $json\n\n"

    private fun read(sse: String, limit: Long): String = buildString {
        readResponsesEvents(Buffer().writeUtf8(sse), allowed, limit) { appendLine(it) }
    }

    private fun assertIssue(
        expected: ResponsesStreamIssue,
        stream: String,
        budget: Long = 8_000,
    ): ResponsesStreamException = assertThrows(ResponsesStreamException::class.java) {
        read(stream, budget)
    }.also { assertEquals(expected, it.issue) }
}
