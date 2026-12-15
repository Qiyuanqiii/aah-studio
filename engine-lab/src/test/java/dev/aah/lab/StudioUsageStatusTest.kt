package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioUsageStatusTest {
    private val official = StudioTaskScope(TaskMode.CODE, null, "https://api.deepseek.com/responses", "deepseek-flash")
    private val run = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST, requests = 3, tokens = 28_000,
        latestMainInputTokens = 8192, latestMainTokensPerSecond = 40.0, inputCache = InputCache(26_000, 19_500, 2))
    private val record = StudioTaskRecord(official, "synthetic task", run = run)

    @Test fun onlyKnownOfficialRoutesAndAliasesGetAWindow() {
        for (id in listOf("deepseek-flash", "deepseek-v4-pro", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp")) {
            assertEquals(1_048_576L, official.copy(model = id).contextWindowTokens)
        }
        assertNull(official.copy(model = "deepseek-chat").contextWindowTokens)
        for (endpoint in listOf("http://api.deepseek.com/responses", "https://api.deepseek.com:8443/responses",
            "https://api.deepseek.com.example.test/responses", "https://example.test/responses", "")) {
            val other = official.copy(endpoint = endpoint)
            assertNull(other.contextWindowTokens)
            val status = studioUsageStatus(record.copy(scope = other), compact = true)
            assertEquals("8192/未知", status.context)
            assertNull(status.contextFraction)
        }
    }

    @Test fun distinguishesLatestSpeedAndInputFromTotalsAndLabelsPartialCacheCoverage() {
        val normal = studioUsageStatus(record, compact = false)
        assertEquals("40 tok/s", normal.speed)
        assertTrue("最近主请求输出速度 40 tok/s" in normal.description)
        assertFalse("28000" in normal.description)
        assertEquals("75% (2/3)", normal.cache)
        assertEquals("0.8% (8192/1048576)", normal.context)
        assertTrue("最近主请求输入 8192" in normal.description)
        assertTrue("已统计 2 / 3 次请求" in normal.description)
        assertFalse(record.task in normal.description)
        val compact = studioUsageStatus(record, compact = true)
        assertEquals("0.8% (8192/1M)", compact.context)
        assertEquals(normal.description, compact.description)
        assertTrue(normal.context in official.contextWindowSummary(8192))
    }

    @Test fun blankAndMissingReportsNeverBorrowCountersOrFabricateAZeroHitRate() {
        val empty = studioUsageStatus(null, true)
        assertEquals("— tok/s", empty.speed)
        assertEquals("—", empty.cache)
        assertEquals("—", empty.context)
        assertNull(empty.contextFraction)
        val missing = record.copy(run = run.copy(latestMainInputTokens = null, latestMainTokensPerSecond = null, inputCache = null))
        assertEquals("— tok/s", studioUsageStatus(missing, true).speed)
        assertEquals("—/1M", studioUsageStatus(missing, true).context)
        assertNull(studioUsageStatus(missing, true).contextFraction)
        assertEquals("—", studioUsageStatus(missing, true).cache)
        val local = record.copy(run = run.copy(kind = RunKind.BUILD))
        assertEquals(empty, studioUsageStatus(local, true))
        val zero = record.copy(run = run.copy(inputCache = InputCache(1000, 0, 3)))
        assertEquals("0%", studioUsageStatus(zero, true).cache)
    }

    @Test fun formatsOnlyMeasuredOutputRatesInCompactUnits() {
        for (rate in listOf(null, 0.0, -1.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN)) {
            assertEquals("— tok/s", rate.tokensPerSecondLabel())
        }
        assertEquals("<0.1 tok/s", 0.01.tokensPerSecondLabel())
        assertEquals("0.1 tok/s", 0.1.tokensPerSecondLabel())
        assertEquals("3 tok/s", 3.0.tokensPerSecondLabel())
        assertEquals("8.3 tok/s", 8.25.tokensPerSecondLabel())
        assertEquals("10 tok/s", 9.99.tokensPerSecondLabel())
        assertEquals("41 tok/s", 40.51.tokensPerSecondLabel())
    }

    @Test fun ringUsesTheMeasuredFractionNotRoundedLabelOrAnArtificialMinimum() {
        fun status(input: Long) = studioUsageStatus(record.copy(run = run.copy(latestMainInputTokens = input)), true)
        assertEquals(0f, status(0).contextFraction)
        assertEquals("0% (0/1M)", status(0).context)
        assertEquals(3000f / 1_048_576, status(3000).contextFraction)
        assertEquals("0.3% (3000/1M)", status(3000).context)
        val half = status(524_288)
        assertEquals(0.5f, half.contextFraction)
        assertTrue("窗口占用 50%" in half.description)
        assertEquals(1f, status(1_048_576).contextFraction)
        assertNull(status(1_048_577).contextFraction)
    }

    @Test fun verySmallAndOutOfRangeValuesAreNeverRoundedToAnEmptyOrFullWindow() {
        assertTrue("<0.1% (1/1048576)" in official.contextWindowSummary(1))
        assertTrue("100% (1048576/1048576)" in official.contextWindowSummary(1_048_576))
        val overflow = official.contextWindowSummary(1_048_577)
        assertTrue("1048577/1048576" in overflow && "超出" in overflow)
        assertFalse("100%" in overflow)
    }
}
