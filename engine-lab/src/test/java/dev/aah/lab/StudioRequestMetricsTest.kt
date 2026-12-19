package dev.aah.lab

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StudioRequestMetricsTest {
    private val base = StudioRun(RunKind.MODEL, "demo", ApprovalMode.AUTO)
    private val main = ModelRequestKind.MAIN
    private val summary = ModelRequestKind.SUMMARY

    @Test fun separateConcurrentPurposesAndWeightOnlyReportedTokens() {
        val run = base.recordModelRequest(main).recordModelRequest(summary)
            .withResponseUsage(ResponsesUsage(120, 100, 100, 2.0, firstOutputMs = 80), summary)
            .withResponseUsage(ResponsesUsage(1100, 900, 0, 7.0, firstOutputMs = 10), main)
            .recordModelRequest(ModelRequestKind.VISION)
            .withResponseUsage(ResponsesUsage(19, 15, null), ModelRequestKind.VISION)
            .recordModelRequest(ModelRequestKind.CHILD)
            .recordModelRequest(main)
            .withResponseUsage(ResponsesUsage(50, 42, null, firstOutputMs = 40), main)
        assertEquals(5, run.requests)
        assertEquals(1289L, run.tokens)
        assertEquals(InputCache(1000, 100, 2), run.inputCache)
        assertEquals("10%", run.inputCache!!.hitPercent)
        assertEquals(42L, run.latestMainInputTokens)
        assertEquals(StudioRequestMetrics(2, InputCache(900, 0, 1), 2, 50), run.requestMetrics[main])
        assertEquals(StudioRequestMetrics(1, InputCache(100, 100, 1), 1, 80), run.requestMetrics[summary])
        assertEquals(StudioRequestMetrics(1), run.requestMetrics[ModelRequestKind.CHILD])
        assertTrue(run.requestMetricLines().first().contains("25 ms"))
        assertTrue(run.requestMetricLines().last().contains("命中 —"))
        assertEquals(run, StudioRun.read(run.json()))
        assertEquals("", run.log)
    }

    @Test fun noReportIsDistinctFromAnObservedZeroHit() {
        val run = base.recordModelRequest(main).withResponseUsage(ResponsesUsage(42, 35, null), main)
        assertEquals("输入缓存命中 — · 已统计 0 / 1 次请求", run.inputCacheSummary())
        assertTrue(run.requestMetricLines().isEmpty())
    }

    @Test fun oldTasksKeepTotalsAndStartBreakdownOnlyForNewRequests() {
        val legacy = base.recordModelRequest(true).withResponseUsage(ResponsesUsage(40, 20, 5), true)
        assertFalse("requestMetrics" in legacy.json())
        val run = StudioRun.read(legacy.json()).recordModelRequest(main)
            .withResponseUsage(ResponsesUsage(19, 10, 0, completed = false, firstOutputMs = 6), main)
        assertEquals(InputCache(30, 5, 2), run.inputCache)
        assertEquals(StudioRequestMetrics(1, InputCache(10, 0, 1)), run.requestMetrics[main])
        assertEquals(20L, run.latestMainInputTokens)
        assertFalse(run.requestMetricLines().single().contains("首段"))
    }

    @Test fun malformedExtraStatsCannotPreventOpeningTaskOrChangeBudget() {
        val run = base.recordModelRequest(main).withResponseUsage(ResponsesUsage(20, 10, 1), main)
        for (value in listOf("null", "[]", "true", """{"UNKNOWN":{}}""",
            """{"MAIN":{"requests":2,"firstOutputCount":1,"firstOutputMs":10}}""",
            """{"MAIN":{"requests":1,"firstOutputCount":0,"firstOutputMs":10}}""")) {
            val bad = JsonObject(run.json() + ("requestMetrics" to Json.parseToJsonElement(value)))
            assertEquals(run.copy(requestMetrics = emptyMap()), StudioRun.read(bad))
        }
    }
}
