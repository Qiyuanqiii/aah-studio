package dev.aah.lab

import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ChatGptFailedUsageTest {
    private data class Seen(val totals: List<Long>, val details: List<ResponsesUsage>, val lines: List<String>)

    private fun failed(usage: String, status: String = "failed", type: String = "response.failed",
        plan: Boolean = true): Seen {
        val data = """{"type":"$type","response":{"status":"$status","usage":$usage,"error":{"code":"subscription_sharing_usage_limit_exceeded","message":"private-plan-message"}}}"""
        val totals = mutableListOf<Long>()
        val details = mutableListOf<ResponsesUsage>()
        val lines = mutableListOf<String>()
        val read = {
            readResponsesEvents(Buffer().writeUtf8("data: $data\n\n"), if (plan) PlanTools(emptySet()) else emptySet(),
                8192, usage = { totals.add(it) }, usageDetails = { details.add(it) }, writeLine = { lines.add(it) })
        }
        if (plan) {
            val error = assertThrows(PlanFailure::class.java) { read() }
            assertTrue(error.stopTask)
            assertFalse("private-plan-message" in error.message.orEmpty())
        } else {
            val error = assertThrows(ResponsesStreamException::class.java) { read() }
            assertEquals(ResponsesStreamIssue.FAILED_EVENT, error.issue)
        }
        return Seen(totals, details, lines)
    }

    @Test fun countsReportedCacheEvenOnAPlanFailureWithoutForwardingItsRawFrame() {
        for (hits in listOf(0, 28)) {
            val usage = """{"input_tokens":80,"input_tokens_details":{"cached_tokens":$hits},"output_tokens":20,"total_tokens":100}"""
            val seen = failed(usage)
            assertEquals(listOf(100L), seen.totals)
            assertEquals(listOf(ResponsesUsage(100, 80, hits.toLong(), completed = false)), seen.details)
            assertTrue(seen.lines.isEmpty())
            assertEquals(failed(usage, plan = false).details, seen.details)
        }
    }

    @Test fun doesNotInventUsageOrAcceptCountersFromANonFailedResponse() {
        val cacheOnly = """{"input_tokens":40,"input_tokens_details":{"cached_tokens":17}}"""
        assertEquals(emptyList<Long>(), failed(cacheOnly).totals)
        assertEquals(listOf(ResponsesUsage(null, 40, 17, completed = false)), failed(cacheOnly).details)
        for (sample in listOf(failed("null"), failed(cacheOnly, status = "completed"),
            failed(cacheOnly, type = "error"), failed("""{"input_tokens":10,"input_tokens_details":{"cached_tokens":15}}"""))) {
            assertTrue(sample.details.isEmpty() && sample.totals.isEmpty() && sample.lines.isEmpty())
        }
    }
}
