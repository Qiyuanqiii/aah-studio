package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class AahPlanEnvelopeTest {
    @Test fun onlyLocalPlanExpansionCanRepackAnUnsentRequest() = runBlocking {
        val names = setOf("read_file")
        fun turn(padding: Int) = aahTestTurn(mode = TaskMode.PROJECT, toolNames = names,
            restored = listOf(aahTestMessage("x".repeat(padding))))
        val overhead = AahResponses(turn(0)).request().wireBytes()
        var authorizations = 0
        val settings = ProviderSettings(ChatGptConnection("profile", "fixture") {
            authorizations++
            "fixture"
        })
        var preparations = 0
        val result = AahEngine { request ->
            preparations++
            val input = request.toString().toByteArray()
            val builder = Request.Builder()
            try {
                builder.configureModelRequest(settings, input, names)
            } catch (failure: PlanFailure) {
                assertEquals(1, preparations)
                assertEquals(0, authorizations)
                assertNull(failure.localRepack(null))
                val retry = requireNotNull(failure.localRepack(input.size))
                assertEquals(413, retry.status)
                val excess = requireNotNull(failure.actualBytes) - input.size
                assertTrue(excess > 0)
                assertEquals(MAX_MODEL_REQUEST_BYTES - excess, retry.localInputLimit)
                throw retry
            }
            val body = requireNotNull(builder.build().body)
            assertTrue(body.isOneShot() && body.contentLength() <= MAX_MODEL_REQUEST_BYTES)
            assertTrue("history was shortened" in request.aahProgress())
            JsonArray(listOf(aahTestMessage("done")))
        }.run(turn(MAX_MODEL_REQUEST_BYTES - overhead - 50))
        assertEquals(RunResult("completed", "done"), result)
        assertEquals(2, preparations)
        assertEquals(1, authorizations)
        assertNull(planResponseFailure(413, null).localRepack(100))
    }

    @Test fun failedPlanStreamsReportUsageOnceWithoutOverwritingTheLastCompletedContext() {
        val usage = """{"input_tokens":50,"input_tokens_details":{"cached_tokens":30},"output_tokens":5,"total_tokens":55}"""
        val event = """data: {"type":"response.failed","response":{"status":"failed","usage":$usage,"error":{"code":"$PLAN_USAGE_LIMIT","message":"private"}}}""" + "\n\n"
        val buffer = Buffer().writeUtf8(event + event)
        val reports = mutableListOf<ResponsesUsage>()
        val totals = mutableListOf<Long>()
        val failure = assertThrows(PlanFailure::class.java) {
            readResponsesEvents(buffer, PlanTools(emptySet()), 8192, usage = { totals.add(it) },
                usageDetails = { reports.add(it) }) { fail("No raw plan failure should be relayed") }
        }
        assertTrue(failure.usageLimit)
        assertFalse("private" in failure.message.orEmpty())
        assertEquals(event, buffer.readUtf8())
        assertEquals(listOf(55L), totals)
        assertEquals(ResponsesUsage(55, 50, 30, completed = false), reports.single())
        val next = StudioRun(RunKind.MODEL, "task", ApprovalMode.AUTO, latestMainInputTokens = 19)
            .recordModelRequest(true).withResponseUsage(reports.single(), true)
        assertEquals(19L, next.latestMainInputTokens)
        assertEquals(InputCache(50, 30, 1), next.inputCache)
        assertNull(next.latestMainTokensPerSecond)
    }
}
