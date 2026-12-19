package dev.aah.lab

import java.util.concurrent.Executors
import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResponsesUsageTest {
    @get:Rule val temp = TemporaryFolder()
    private val run = StudioRun(RunKind.MODEL, "sample", ApprovalMode.AUTO)

    private fun event(usage: String, type: String = "response.completed", output: String = "[]") =
        """data: {"type":"$type","response":{"output":$output,"usage":$usage}}""" + "\n\n"

    private fun read(usage: String, totals: MutableList<Long> = mutableListOf()): ResponsesUsage {
        val reports = mutableListOf<ResponsesUsage>()
        readResponsesEvents(Buffer().writeUtf8(event(usage)), emptySet(), 4096,
            usage = { totals.add(it) }, usageDetails = { reports.add(it) }) {}
        return reports.single()
    }

    private fun StudioRun.record(usage: String, main: Boolean = true) =
        recordModelRequest(main).withResponseUsage(read(usage), main)

    private fun delta(kind: String = "output_text", text: String = "x") =
        """data: {"type":"response.$kind.delta","delta":"$text"}""" + "\n\n"

    private fun timed(vararg frames: Pair<Long, String>): ResponsesUsage {
        val source = Buffer().writeUtf8(frames.joinToString("") { it.second })
        val times = frames.iterator()
        val reports = mutableListOf<ResponsesUsage>()
        readResponsesEvents(source, emptySet(), 8192, usageDetails = { reports.add(it) },
            nanoTime = { times.next().first * 1_000_000L }) {}
        return reports.single()
    }

    @Test fun measuresOutputFromFirstRealDeltaToCompletionWithoutAddingReasoningTwice() {
        val usage = """{"input_tokens":400,"output_tokens":60,"output_tokens_details":{"reasoning_tokens":40},"total_tokens":460}"""
        for (kind in listOf("output_text", "reasoning_text", "reasoning_summary_text", "function_call_arguments")) {
            val report = timed(0L to event("null", "response.created"), 100L to delta(text = ""),
                200L to delta("unrelated"), 80_000L to delta(kind), 82_500L to delta(),
                83_000L to event(usage))
            assertEquals(ResponsesUsage(460, 400, null, 20.0), report)
        }
    }

    @Test fun measuresFromRequestStartToFirstNonemptyDeltaEvenWithoutTokenCounts() {
        fun sample(start: Long, vararg frames: Pair<Long, String>): ResponsesUsage {
            val clock = frames.iterator()
            val reports = mutableListOf<ResponsesUsage>()
            readResponsesEvents(Buffer().writeUtf8(frames.joinToString("") { it.second }), emptySet(), 8192,
                usageDetails = { reports.add(it) }, nanoTime = { clock.next().first * 1_000_000L },
                requestStartNanos = start * 1_000_000L) {}
            return reports.single()
        }
        assertEquals(120L, sample(30, 40L to delta(text = ""), 80L to delta("unrelated"),
            150L to delta("function_call_arguments"), 180L to event("null")).firstOutputMs)
        assertNull(sample(0, 50L to event("null")).firstOutputMs)
        assertNull(sample(30, 20L to delta(), 50L to event("null")).firstOutputMs)
        assertNull(sample(0, 20L to delta(), 10L to event("null")).firstOutputMs)
    }

    @Test fun bufferedBurstsAndMissingOrInvalidOutputNeverProduceSpeeds() {
        val terminal = event("""{"output_tokens":60}""")
        assertNull(timed(900L to terminal).tokensPerSecond)
        assertNull(timed(0L to delta(), 5000L to terminal).tokensPerSecond)
        for (gap in listOf(0L, 1L, 49L)) {
            assertNull(timed(0L to delta(), gap to delta(), 5000L to terminal).tokensPerSecond)
        }
        assertNull(timed(0L to delta(), 80L to delta(), 50L to terminal).tokensPerSecond)
        assertEquals(20.0, timed(0L to delta(), 50L to delta(), 3000L to terminal).tokensPerSecond)
        for (unusable in listOf("null", """{"input_tokens":40,"total_tokens":60}""", """{"output_tokens":0}""",
            """{"output_tokens":-2}""", """{"output_tokens":"60"}""", """{"output_tokens":1.25}""",
            """{"input_tokens":11,"output_tokens":5,"total_tokens":10}""",
            """{"input_tokens":100,"output_tokens":60,"total_tokens":110}""")) {
            assertNull(timed(0L to delta(), 300L to delta(), 500L to event(unusable)).tokensPerSecond)
        }
    }

    @Test fun onlyTheMostRecentMainRequestCanSupplySpeedAndFailureCannotLeaveAStaleValue() {
        val report = timed(0L to delta(), 200L to delta(), 2000L to event("""{"output_tokens":25}"""))
        val main = run.recordModelRequest(true).withResponseUsage(report, main = true)
        assertEquals(12.5, main.latestMainTokensPerSecond)
        assertEquals(main, StudioRun.read(main.json()))
        val child = main.recordModelRequest(false).withResponseUsage(report.copy(tokensPerSecond = 300.0), main = false)
        assertEquals(12.5, child.latestMainTokensPerSecond)
        val failed = child.recordModelRequest(true)
        assertNull(failed.latestMainTokensPerSecond)
        assertFalse("latestMainTokensPerSecond" in failed.json())
        assertThrows(ResponsesStreamException::class.java) {
            timed(0L to delta(), 200L to delta(), 3000L to event("""{"output_tokens":75}""", "response.failed"))
        }
        assertNull(main.record("""{"output_tokens":60}""").latestMainTokensPerSecond)
        val corrupt = JsonObject(main.json() + ("latestMainTokensPerSecond" to JsonPrimitive("NaN")))
        assertNull(StudioRun.read(corrupt).latestMainTokensPerSecond)
    }

    @Test fun onlyTheFirstValidatedCompletionReportsUsageAndPassesThroughUnchanged() {
        val usage = """{"input_tokens":7,"input_tokens_details":{"cached_tokens":0},"output_tokens":11,"total_tokens":18}"""
        val stream = event(usage, "response.created") + event(usage)
        val reports = mutableListOf<ResponsesUsage>()
        val totals = mutableListOf<Long>()
        val wire = buildString {
            readResponsesEvents(Buffer().writeUtf8(stream + event(usage)), emptySet(), 4096,
                usage = { totals.add(it) }, usageDetails = { reports.add(it) }) { appendLine(it) }
        }
        assertEquals(stream, wire)
        assertEquals(listOf(18L), totals)
        assertEquals(listOf(ResponsesUsage(18, 7, 0)), reports)
        for (invalid in listOf(event(usage, "response.created"), event(usage, "error"),
            event(usage, output = """[{"type":"function_call","name":"unknown"}]"""))) {
            assertThrows(ResponsesStreamException::class.java) {
                readResponsesEvents(Buffer().writeUtf8(invalid), emptySet(), 4096,
                    usage = { fail("invalid response counted") }, usageDetails = { fail("invalid report") }) {}
            }
        }
    }

    @Test fun unsuccessfulResponsesCountExplicitUsageWithoutChangingLatestCompletedContext() {
        val usage = """{"input_tokens":7,"input_tokens_details":{"cached_tokens":0},"total_tokens":18}"""
        val completed = run.record(usage)
        for ((type, reason, issue) in listOf(
            Triple("incomplete", "max_output_tokens", ResponsesStreamIssue.OUTPUT_LIMIT),
            Triple("incomplete", "content_filter", ResponsesStreamIssue.CONTENT_FILTER),
            Triple("failed", "", ResponsesStreamIssue.FAILED_EVENT),
        )) {
            val request = """data: {"type":"response.$type","response":{"status":"$type","incomplete_details":{"reason":"$reason"},"output":[{"type":"function_call","name":"unknown"}],"usage":$usage}}""" + "\n\n"
            val source = Buffer().writeUtf8(request + request)
            val reports = mutableListOf<ResponsesUsage>()
            val totals = mutableListOf<Long>()
            val failure = assertThrows(ResponsesStreamException::class.java) {
                readResponsesEvents(source, emptySet(), 4096, { totals.add(it) }, { reports.add(it) }) {}
            }
            assertEquals(issue, failure.issue)
            assertEquals(request, source.readUtf8())
            assertEquals(listOf(18L), totals)
            assertEquals(ResponsesUsage(18, 7, 0, completed = false), reports.single())
            val accounted = completed.recordModelRequest(true).withResponseUsage(reports.single().copy(inputTokens = 8), true)
            assertEquals(36L, accounted.tokens)
            assertEquals(7L, accounted.latestMainInputTokens)
            assertNull(accounted.latestMainTokensPerSecond)
            assertEquals(InputCache(15, 0, 2), accounted.inputCache)
        }
    }

    @Test fun failedResponsesWithoutUsableExplicitUsageDoNotCountAsCovered() {
        val billed = """{"input_tokens":9,"total_tokens":12}"""
        for (frame in listOf(event("null", "response.incomplete"), event("{}", "response.failed"),
            event("""{"input_tokens":42}""", "response.failed"), event(billed, "error"),
            """data: {"type":"response.failed","response":{"status":"completed","usage":$billed}}""" + "\n\n")) {
            assertThrows(ResponsesStreamException::class.java) {
                readResponsesEvents(Buffer().writeUtf8(frame), emptySet(), 4096,
                    usage = { fail("invalid terminal total") }, usageDetails = { fail("invalid terminal usage") }) {}
            }
        }
        val reports = mutableListOf<ResponsesUsage>()
        assertThrows(ResponsesStreamException::class.java) {
            readResponsesEvents(Buffer().writeUtf8(event(billed, "response.incomplete")), emptySet(), 4096,
                usageDetails = { reports.add(it) }) {}
        }
        val next = run.recordModelRequest(true).withResponseUsage(reports.single(), main = true)
        assertEquals(12L, next.tokens)
        assertNull(next.inputCache)
        assertNull(next.latestMainInputTokens)
    }

    @Test fun weightsCoveredInputsOnlyAndKeepsTheLastMainContextSeparate() {
        val first = run.record("""{"input_tokens":100,"input_tokens_details":{"cached_tokens":100},"total_tokens":150}""")
        val second = first.record("""{"input_tokens":900,"input_tokens_details":{"cached_tokens":0},"total_tokens":990}""", main = false)
        assertEquals(100L, second.latestMainInputTokens)
        val third = second.record("""{"input_tokens":600,"total_tokens":700}""")
        assertEquals(1840L, third.tokens)
        assertEquals(600L, third.latestMainInputTokens)
        assertEquals(InputCache(1000, 100, 2), third.inputCache)
        assertEquals("输入缓存命中 100 / 1000 tokens（10%） · 已统计 2 / 3 次请求", third.inputCacheSummary())
        assertEquals(third, StudioRun.read(third.json()))
        val missing = third.record("null")
        assertNull(missing.latestMainInputTokens)
        assertEquals(third.inputCache, missing.inputCache)
        assertEquals(run.limit, missing.limit)
    }

    @Test fun distinguishesExplicitMissesFromUnreportedUsageAndNeverInfersTotalTokens() {
        val totals = mutableListOf<Long>()
        val noTotal = read("""{"input_tokens":15,"input_tokens_details":{"cached_tokens":0,"cache_write_tokens":12}}""", totals)
        val result = run.copy(requests = 1).withResponseUsage(noTotal, main = true)
        assertEquals("0%", result.inputCache?.hitPercent)
        assertEquals(0L, result.tokens)
        for (value in listOf("null", "{}", """{"total_tokens":0}""", """{"total_tokens":-1}""",
            """{"prompt_tokens":10,"prompt_cache_hit_tokens":8,"prompt_cache_miss_tokens":2}""")) {
            assertEquals(ResponsesUsage(null, null, null), read(value, totals))
        }
        assertEquals(ResponsesUsage(123, null, null), read("""{"total_tokens":"123"}""", totals))
        assertEquals(listOf(123L), totals)
        assertEquals("输入缓存命中 —", run.inputCacheSummary())
        assertFalse("inputCache" in run.json())
        assertFalse("latestMainInputTokens" in run.json())
        assertEquals(run, StudioRun.read(run.json()))
    }

    @Test fun malformedOrContradictoryCountersCannotPolluteTheRateOrBreakTotalAccounting() {
        for (bad in listOf("-1", "11", "null", "false", "1.5", "{}", "[]", "\"3\"", "9223372036854775808")) {
            val usage = read("""{"input_tokens":10,"input_tokens_details":{"cached_tokens":$bad},"total_tokens":12}""")
            assertEquals(ResponsesUsage(12, 10, null), usage)
        }
        for (bad in listOf("-1", "13", "null", "true", "2.5", "\"8\"", "2147483648")) {
            assertEquals(ResponsesUsage(12, null, null),
                read("""{"input_tokens":$bad,"input_tokens_details":{"cached_tokens":1},"total_tokens":12}"""))
        }
        for (bad in listOf("0", "-1", "false", "{}", "9223372036854775808")) {
            assertEquals(ResponsesUsage(null, null, null),
                read("""{"input_tokens":10,"input_tokens_details":{"cached_tokens":10},"total_tokens":$bad}"""))
        }
        assertNull(run.record("""{"input_tokens":0,"input_tokens_details":{"cached_tokens":0}}""").inputCache)
        assertEquals("<0.1%", tokenPercent(1, 10_000))
        assertEquals(">99.9%", tokenPercent(9_999, 10_000))
        assertEquals("100%", tokenPercent(100, 100))
        assertEquals("—", tokenPercent(0, 0))
        val large = """{"input_tokens":2147483647,"input_tokens_details":{"cached_tokens":100},"total_tokens":9223372036854775807}"""
        val summed = run.record(large).record(large)
        assertEquals(Long.MAX_VALUE, summed.tokens)
        assertEquals(InputCache(4294967294L, 200L, 2), StudioRun.read(summed.json()).inputCache)
        val corrupt = JsonObject(summed.json() + ("inputCache" to InputCache(100, 101, 2).json()))
        assertNull(StudioRun.read(corrupt).inputCache)
    }

    @Test fun inconsistentInputAndOutputCannotInflateCacheCoverageOrReplaceContext() {
        val valid = run.record("""{"input_tokens":10,"input_tokens_details":{"cached_tokens":0},"output_tokens":50,"total_tokens":60}""")
        val invalid = """{"input_tokens":1000,"input_tokens_details":{"cached_tokens":1000},"output_tokens":500,"total_tokens":1001}"""
        val current = valid.record(invalid)
        assertEquals(InputCache(10, 0, 1), current.inputCache)
        assertEquals("输入缓存命中 0 / 10 tokens（0%） · 已统计 1 / 2 次请求", current.inputCacheSummary())
        assertNull(current.latestMainInputTokens)
        assertNull(current.latestMainTokensPerSecond)
        // Preserve the provider's explicit total for billing, even when the breakdown is invalid.
        assertEquals(1061L, current.tokens)
        val auxiliary = valid.record(invalid, main = false)
        assertEquals(10L, auxiliary.latestMainInputTokens)
        assertEquals(valid.inputCache, auxiliary.inputCache)
        assertEquals(current, StudioRun.read(current.json()))
        // Accept exact equality, and add with Long arithmetic at the largest input sizes.
        assertEquals(InputCache(1010, 1000, 2), valid.record(invalid.replace("1001", "1500")).inputCache)
        assertEquals(ResponsesUsage(4_294_967_293, null, null), read(
            """{"input_tokens":2147483647,"input_tokens_details":{"cached_tokens":1},"output_tokens":2147483647,"total_tokens":4294967293}"""))
    }

    @Test fun concurrentReportsShareOneCheckpointEachWithoutChangingTheLogEvidenceOrModelHistory() {
        val file = temp.root.resolve("tasks.json")
        val store = StudioTaskStore(file)
        val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/a", "https://example.org", "test")
        val started = store.start(StudioTaskRecord(scope, "test", run = run.copy(requests = 4)))
        val updates = mutableListOf<StudioTaskRecord>()
        val execution = StudioTaskExecution(store, started) { updates.add(it) }
        val pool = Executors.newFixedThreadPool(2)
        try {
            List(4) { n ->
                pool.submit {
                    val report = read("""{"input_tokens":20,"input_tokens_details":{"cached_tokens":5},"total_tokens":25,"other":"not retained"}""")
                    execution.checkpoint { it.withResponseUsage(report, main = n == 0) }
                }
            }.forEach { it.get() }
        } finally { pool.shutdownNow() }
        val loaded = requireNotNull(StudioTaskStore(file).load())
        val result = requireNotNull(loaded.run)
        assertEquals(4, updates.size)
        assertEquals(100L, result.tokens)
        assertEquals(InputCache(80, 20, 4), result.inputCache)
        assertEquals(20L, result.latestMainInputTokens)
        assertEquals(run.evidence, result.evidence)
        assertEquals(run.log, result.log)
        assertEquals(started.modelHistory(), loaded.modelHistory())
        assertFalse(file.readText().contains("not retained"))
        val retried = requireNotNull(loaded.copy(status = StudioTaskStatus.FAILED).retryRecord().run)
        assertNull(retried.inputCache)
        assertNull(retried.latestMainInputTokens)
    }
}
