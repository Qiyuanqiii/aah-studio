package dev.aah.lab

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
            watchStudioRunBudget(clock.awaitingDecision, { 60_000L - clock.elapsed(currentTime) }, { currentTime },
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

    @Test fun repeatedApprovalTransitionsCannotStarvePeriodicChecksOrMoveTheActiveCutoff() = runTest {
        val clock = RunClock(base = 0L, start = currentTime)
        val ticks = mutableListOf<Long>()
        var expiredAt: Long? = null
        val watch = launch {
            watchStudioRunBudget(clock.awaitingDecision, { 22_003L - clock.elapsed(currentTime) }, { currentTime },
                { ticks += currentTime }, { expiredAt = currentTime })
        }
        runCurrent()
        repeat(10) { i ->
            advanceTimeBy(4_000L)
            clock.transition(currentTime, if (i % 2 == 0) RunPhase.WAITING else RunPhase.ACTIVE)
            runCurrent()
        }
        assertEquals((5_000L..40_000L step 5_000L).toList(), ticks)
        assertNull(expiredAt)
        advanceTimeBy(2_002L)
        runCurrent()
        assertNull(expiredAt)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(42_003L, expiredAt)
        assertTrue(watch.isCompleted)
        assertEquals(42_003L, ticks.last())
    }

    @Test fun phaseChangeImmediatelyBeforeACheckDoesNotPostponeIt() = runTest {
        val clock = RunClock(base = 0L, start = currentTime)
        val ticks = mutableListOf<Long>()
        val watch = launch {
            watchStudioRunBudget(clock.awaitingDecision, { 60_000L - clock.elapsed(currentTime) }, { currentTime },
                { ticks += currentTime }, { fail("unexpected expiration") })
        }
        runCurrent()
        advanceTimeBy(4_999L)
        clock.transition(currentTime, RunPhase.WAITING)
        runCurrent()
        advanceTimeBy(2L)
        runCurrent()
        assertEquals(listOf(5_000L), ticks)
        watch.cancelAndJoin()
    }

    @Test fun regularCheckpointsAndAnAlreadyExhaustedBudgetStillWork() = runTest {
        val ticks = mutableListOf<Long>()
        var expirations = 0
        val watch = launch {
            watchStudioRunBudget(MutableStateFlow(false), { 12_300L - currentTime }, { currentTime },
                { ticks += currentTime }, { expirations++ })
        }
        watch.join()
        assertEquals(listOf(5_000L, 10_000L, 12_300L), ticks)
        assertEquals(1, expirations)

        watchStudioRunBudget(MutableStateFlow(true), { 0L }, { currentTime }, { fail("exhausted budget") }, { expirations++ })
        assertEquals(2, expirations)
    }

    @Test fun cancellingDuringASlowSynchronousCheckpointStopsAllFurtherCallbacks() = runTest {
        var blocked = 0L
        var ticks = 0
        var expirations = 0
        val watch = launch {
            watchStudioRunBudget(MutableStateFlow(true),
                // Bound the failing case too: a cancelled watchdog used to run four callbacks and expire.
                { if (ticks < 4) 1L else 0L }, { currentTime + blocked },
                onTick = {
                    ticks++
                    blocked += 5_001L // synchronous persistence consumes wall time without suspending
                    if (ticks == 1) cancel()
                },
                onExpired = { expirations++ })
        }
        watch.join()
        assertTrue(watch.isCancelled)
        assertEquals(1, ticks)
        assertEquals(0, expirations)
    }

    @Test fun cancellationAtTheFinalActiveCheckpointDoesNotExpireTheAttempt() = runTest {
        var checks = 0
        var expirations = 0
        val watch = launch {
            watchStudioRunBudget(MutableStateFlow(false), { 1L - currentTime }, { currentTime },
                onTick = { checks++; cancel() }, onExpired = { expirations++ })
        }
        watch.join()
        assertTrue(watch.isCancelled)
        assertEquals(1, checks)
        assertEquals(0, expirations)
    }

    @Test fun slowCheckpointSkipsElapsedSlotsButKeepsTheNextFiveSecondBoundary() = runTest {
        var blocked = 0L
        fun wall() = currentTime + blocked
        val ticks = mutableListOf<Long>()
        val watch = launch {
            watchStudioRunBudget(MutableStateFlow(true), { 1L }, { wall() },
                onTick = {
                    ticks += wall()
                    if (ticks.size == 1) blocked += 12_000L
                },
                onExpired = { fail("frozen budget") })
        }
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(17_000L, wall())
        assertEquals(listOf(5_000L), ticks)
        advanceTimeBy(2_999L)
        runCurrent()
        assertEquals(listOf(5_000L), ticks)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(5_000L, 20_000L), ticks)
        watch.cancelAndJoin()
    }

    @Test fun activeBudgetConsumedDuringACheckpointExpiresAsSoonAsItReturns() = runTest {
        var blocked = 0L
        fun wall() = currentTime + blocked
        val clock = RunClock(base = 0L, start = wall())
        val ticks = mutableListOf<Long>()
        var expiredAt: Long? = null
        watchStudioRunBudget(clock.awaitingDecision, { 6_000L - clock.elapsed(wall()) }, { wall() },
            onTick = { ticks += wall(); blocked += 4_000L }, onExpired = { expiredAt = wall() })
        assertEquals(listOf(5_000L), ticks)
        assertEquals(9_000L, expiredAt)
    }

    @Test fun cancellingWhileWaitingDoesNotWakeOrExpireTheRunner() = runTest {
        var checks = 0
        val watch = launch {
            watchStudioRunBudget(MutableStateFlow(true), { 1L }, { currentTime }, { checks++ }, { fail("unowned timer") })
        }
        runCurrent()
        watch.cancelAndJoin()
        advanceTimeBy(20_000L)
        assertEquals(0, checks)
    }
}
