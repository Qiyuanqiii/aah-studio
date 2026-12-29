package dev.aah.lab

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StudioBudgetWatchdogTest {
    @Test fun approvalFreezesTheLastMillisecondWithoutHotPollingOrGrantingExtraTime() = runTest {
        val clock = RunClock(base = 59_990L, start = currentTime)
        var ticks = 0
        var expiredAt: Long? = null
        val watch = launch {
            watchStudioRunBudget(clock.awaitingDecision, { 60_000L - clock.elapsed(currentTime) },
                { ticks++ }, { expiredAt = currentTime })
        }
        runCurrent()
        advanceTimeBy(9L)
        clock.transition(currentTime, RunPhase.WAITING)
        runCurrent()
        advanceTimeBy(10_001L)
        runCurrent()
        assertEquals("one thermal check per five seconds while waiting", 2, ticks)
        assertNull(expiredAt)

        val resumedAt = currentTime
        clock.transition(currentTime, RunPhase.ACTIVE)
        runCurrent()
        advanceTimeBy(1L)
        runCurrent()
        assertTrue(watch.isCompleted)
        assertEquals(resumedAt + 1L, expiredAt)
    }

    @Test fun regularCheckpointsAndAnAlreadyExhaustedBudgetStillWork() = runTest {
        val ticks = mutableListOf<Long>()
        var expirations = 0
        val watch = launch {
            watchStudioRunBudget(MutableStateFlow(false), { 12_300L - currentTime },
                { ticks += currentTime }, { expirations++ })
        }
        watch.join()
        assertEquals(listOf(5_000L, 10_000L, 12_300L), ticks)
        assertEquals(1, expirations)

        watchStudioRunBudget(MutableStateFlow(true), { 0L }, { fail("exhausted budget") }, { expirations++ })
        assertEquals(2, expirations)
    }

    @Test fun cancellingWhileWaitingDoesNotWakeOrExpireTheRunner() = runTest {
        var checks = 0
        val watch = launch {
            watchStudioRunBudget(MutableStateFlow(true), { 1L }, { checks++ }, { fail("unowned timer") })
        }
        runCurrent()
        watch.cancelAndJoin()
        advanceTimeBy(20_000L)
        assertEquals(0, checks)
    }
}
