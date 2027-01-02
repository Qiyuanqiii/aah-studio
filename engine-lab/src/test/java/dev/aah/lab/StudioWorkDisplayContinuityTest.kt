package dev.aah.lab

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Only local display DTOs. No work is executed, persisted, or read from a device. */
class StudioWorkDisplayContinuityTest {
    private class Pages(val size: Int = 2, var end: Int = 4) {
        val missing = mutableSetOf<Long>()
        var outcome: StudioPublicWorkState? = null
        var stepKind = StudioPublicWorkKind.READ_FILE
        var stepState = StudioPublicWorkState.PASSED
        val requests = mutableListOf<StudioPublicWorkCursor?>()
        fun read(cursor: StudioPublicWorkCursor?): StudioPublicWorkPage {
            requests += cursor
            val ids = (1L..end.toLong()).filter { it !in missing && it <= (cursor?.rowId ?: Long.MAX_VALUE) }.takeLast(size)
            val rows = ids.map { StudioPublicWorkStep(it, stepKind, stepState) }
            return StudioPublicWorkPage(
                if (rows.isEmpty()) emptyList() else listOf(StudioPublicWorkAttempt(1, rows, outcome)),
                ids.firstOrNull()?.takeIf { it > 1L }?.let { StudioPublicWorkCursor(1, it - 1) },
            )
        }
    }

    private fun StudioPublicWorkPage?.ids() = requireNotNull(this).attempts.flatMap { it.steps }.map { it.id }

    @Test fun anOrderedNewerReadOfTheWholePinnedWindowCanRefreshLabelsWithoutAddingRows() = runBlocking {
        val rows = Pages()
        val source = StudioWorkDisplaySource(rows::read)
        val initial = source.readHead()
        val older = StudioWorkPaging().earlier(initial.page!!, rows::read)
        rows.end = 6
        val middle = source.navigate { older.later({ initial.page }, it) }
        assertEquals(listOf(3L, 4L), middle.page.ids())
        // The same rows can have *older* metadata even though the endpoint is identical.
        val staleFull = source.readHead()
        rows.stepState = StudioPublicWorkState.RUNNING
        val pinned = source.navigate { middle.later({ initial.page }, it) }
        assertEquals(listOf(5L, 6L), pinned.recoveredHead.ids())
        assertFalse(pinned.canRelease(staleFull.page, staleFull.sequence))
        assertFalse(pinned.canRelease(initial.page, initial.sequence))
        // Even an identical replay cannot release the pin before its observation.
        assertFalse(pinned.canRelease(pinned.recoveredHead, staleFull.sequence))
        rows.outcome = StudioPublicWorkState.PASSED
        rows.stepState = StudioPublicWorkState.PASSED
        rows.stepKind = StudioPublicWorkKind.LIST_FILES
        val final = source.readHead()
        assertTrue(pinned.canRelease(final.page, final.sequence))
        assertFalse(pinned.canRelease(final.page, staleFull.sequence))
        assertFalse(pinned.hasNewer(final.page))
        val complete = final.page!!
        val attempt = complete.attempts.single()
        assertEquals(StudioPublicWorkState.PASSED, attempt.outcome)
        assertEquals(StudioPublicWorkKind.READ_FILE, pinned.recoveredHead!!.attempts.single().steps.last().kind)
        assertEquals(StudioPublicWorkKind.LIST_FILES, attempt.steps.last().kind)
        assertEquals(StudioPublicWorkState.PASSED, attempt.steps.last().state)
        // A newer sample with the same last row is insufficient if another boundary differs.
        val changedBefore = complete.copy(before = StudioPublicWorkCursor(1, 3))
        val changedInside = complete.copy(attempts = listOf(attempt.copy(steps = listOf(
            attempt.steps.first().copy(id = 4), attempt.steps.last(),
        ))))
        val regrouped = complete.copy(attempts = listOf(
            attempt.copy(number = 0, steps = attempt.steps.take(1)), attempt.copy(steps = attempt.steps.drop(1)),
        ))
        for (differentWindow in listOf(changedBefore, changedInside, regrouped)) {
            assertFalse(pinned.canRelease(differentWindow, final.sequence))
        }
        rows.end = 7
        val beyond = source.readHead()
        assertFalse(pinned.canRelease(beyond.page, beyond.sequence))
        assertTrue(pinned.hasNewer(beyond.page))
    }

    @Test fun laterHeadReadDoesNotReleaseATrimmedSuffixOrAPartialSeam() = runBlocking {
        val rows = Pages(size = 4, end = 8)
        val source = StudioWorkDisplaySource(rows::read)
        val initial = source.readHead()
        val older = StudioWorkPaging().earlier(initial.page!!, rows::read)
        rows.missing += 6L
        val suffix = source.navigate { older.later({ initial.page }, it) }
        assertEquals(listOf(5L, 7L, 8L), suffix.recoveredHead.ids())
        rows.outcome = StudioPublicWorkState.PASSED
        val alignedEndOnly = source.readHead()
        assertEquals(listOf(4L, 5L, 7L, 8L), alignedEndOnly.page.ids())
        assertFalse(suffix.canRelease(alignedEndOnly.page, alignedEndOnly.sequence))
        assertFalse(suffix.canRelease(suffix.recoveredHead, initial.sequence))
        assertFalse(suffix.hasNewer(alignedEndOnly.page))
        rows.missing.clear()
        rows.missing += 4L
        val partial = StudioWorkPaging().earlier(initial.page, rows::read)
        assertTrue(partial.incomplete)
        val past = source.navigate { partial.later({ initial.page }, it) }
        val newer = source.readHead()
        assertTrue(past.incomplete)
        assertFalse(past.canRelease(newer.page, newer.sequence))
    }

    @Test fun overlappingHeadReadsKeepSourceOrderAndCancellationReleasesOnlyTheLocalGate() = runBlocking {
        val rows = Pages()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var calls = 0
        val source = StudioWorkDisplaySource { cursor ->
            calls++
            if (calls == 1) { entered.complete(Unit); resume.await() }
            rows.read(cursor)
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { source.readHead() }
        entered.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { source.readHead() }
        assertEquals(1, calls)
        first.cancelAndJoin()
        val one = second.await()
        val two = source.readHead()
        assertEquals(3, calls)
        assertNotNull(one.page)
        assertTrue(two.sequence > one.sequence)
    }

    @Test fun restoredInteriorRowDoesNotDisplaceTheFirstReadableRowOfASavedHop() = runBlocking {
        for (restore in listOf(false, true)) {
            val rows = Pages(end = 8)
            rows.missing += 5L
            val head = rows.read(null)
            val middle = StudioWorkPaging().earlier(head, rows::read)
            assertEquals(listOf(4L, 6L), middle.page.ids())
            var p = middle.earlier(head, rows::read)
            assertEquals(listOf(2L, 3L), p.page.ids())
            if (restore) rows.missing.clear()
            rows.requests.clear()
            p = p.later(head, rows::read)
            assertFalse(p.incomplete)
            assertEquals(if (restore) listOf(4L) else listOf(4L, 6L), p.visible(head).ids())
            assertEquals(if (restore) listOf(6L, 4L) else listOf(6L), rows.requests.map { it?.rowId })
            if (restore) {
                p = p.later(head, rows::read)
                assertEquals(listOf(5L, 6L), p.visible(head).ids())
            }
            assertTrue(p.later(head, rows::read).followsLive)
        }
    }

    @Test fun aWiderRestoredGapStaysOnTheLastConfirmedPageUntilItsAdjacentPrefixIsRead() = runBlocking {
        val rows = Pages(size = 2, end = 14)
        rows.missing += (5L..11L)
        val head = rows.read(null)
        var p = StudioWorkPaging()
        repeat(2) { p = p.earlier(head, rows::read) }
        assertEquals(listOf(2L, 3L), p.visible(head).ids())
        rows.missing.clear()
        val seen = mutableListOf<Long>()
        var taps = 0
        do {
            val before = p.visible(head).ids()
            rows.requests.clear()
            p = if (p.incomplete) p.retry({ head }, rows::read) else p.later(head, rows::read)
            val after = p.visible(head).ids()
            if (after != before) seen += after
            if (p.incomplete) assertEquals(before, after)
            assertTrue(++taps < 16)
        } while (!p.followsLive)
        assertEquals((4L..14L).toList(), seen)
    }
}
