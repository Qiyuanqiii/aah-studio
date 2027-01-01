package dev.aah.lab

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** In-memory view of already-recorded rows. A cursor is inclusive and can still point to a missing row. */
class StudioWorkPagingSeamTest {
    private class Pages(val size: Int = 16, var ids: List<Long> = (1L..32L).toList()) {
        val missing = mutableSetOf<Long>()
        fun read(cursor: StudioPublicWorkCursor?): StudioPublicWorkPage {
            require(cursor == null || cursor.attempt == 1)
            val end = cursor?.rowId ?: Long.MAX_VALUE
            val selected = ids.filter { it <= end && it !in missing }.takeLast(size)
            val predecessor = selected.firstOrNull()?.let { ids.getOrNull(ids.indexOf(it) - 1) }
            val steps = selected.map { StudioPublicWorkStep(it, StudioPublicWorkKind.READ_FILE, StudioPublicWorkState.PASSED) }
            return StudioPublicWorkPage(
                if (steps.isEmpty()) emptyList() else listOf(StudioPublicWorkAttempt(1, steps)),
                predecessor?.let { StudioPublicWorkCursor(1, it) },
            )
        }
    }

    private fun StudioPublicWorkPage.ids() = attempts.flatMap { it.steps }.map { it.id }

    @Test fun missingInclusiveCursorDoesNotHideFifteenReadableRows() = runBlocking {
        val rows = Pages()
        val original = rows.read(null)
        rows.missing += 16L
        val earlier = StudioWorkPaging().earlier(original, rows::read)
        assertEquals((1L..15L).toList(), requireNotNull(earlier.page).ids())
    }

    @Test fun staleNonNullDisplayCacheCannotSkipStep33() = runBlocking {
        val rows = Pages()
        val cached = rows.read(null)
        val older = StudioWorkPaging().earlier(cached, rows::read)
        val resume = CompletableDeferred<Unit>()
        val returning = async(start = CoroutineStart.UNDISPATCHED) {
            older.later({ cached }) { cursor -> if (cursor == null) resume.await(); rows.read(cursor) }
        }
        rows.ids = (1L..49L).toList()
        resume.complete(Unit)
        var paging = returning.await()
        val actual = rows.read(null)
        val seen = (paging.page ?: paging.recoveredHead ?: cached).ids().toMutableList()
        if (paging.page == null && paging.recoveredHead == null) seen += actual.ids()
        while (paging.page != null) {
            paging = paging.later(actual, rows::read)
            seen += (paging.page ?: paging.recoveredHead ?: actual).ids()
            assertTrue("did not reach latest: $seen", seen.size <= 33)
        }
        assertEquals((17L..49L).toList(), seen)
    }

    @Test fun retryRereadsTheMissingBoundaryWithoutAdvancingOrFabricatingARow() = runBlocking {
        val rows = Pages(size = 4, ids = listOf(1, 4, 9, 16, 25, 36, 49, 64))
        val cached = rows.read(null)
        rows.missing += 16L
        val partial = StudioWorkPaging().earlier(cached, rows::read)
        assertTrue(partial.incomplete)
        assertEquals(listOf(1L, 4L, 9L), partial.visible(cached)!!.ids())
        assertTrue(partial.retry({ cached }, rows::read).incomplete)
        val failure = java.io.IOException("synthetic read failure")
        assertSame(failure, runCatching { partial.retry({ cached }) { throw failure } }.exceptionOrNull())
        rows.missing.clear()
        val restored = partial.retry({ cached }, rows::read)
        assertFalse(restored.incomplete)
        assertEquals(listOf(1L, 4L, 9L, 16L), restored.visible(cached)!!.ids())
        assertTrue(restored.later(cached, rows::read).followsLive)
    }

    @Test fun aDisappearedSavedReturnHopDoesNotBlockTheRemainingPages() = runBlocking {
        val rows = Pages(1, (1L..4L).toList())
        val head = rows.read(null)
        var oldest = StudioWorkPaging()
        repeat(3) { oldest = oldest.earlier(head, rows::read) }
        assertEquals(listOf(1L), oldest.visible(head)!!.ids())
        rows.missing += 2L
        val partial = oldest.later(head, rows::read)
        assertTrue(partial.incomplete)
        assertEquals(listOf(3L), partial.visible(head)!!.ids())
        assertEquals(listOf(4L), partial.later(head, rows::read).visible(head)!!.ids())
        rows.missing.clear()
        val repaired = partial.retry({ head }, rows::read)
        assertFalse(repaired.incomplete)
        assertEquals(listOf(2L), repaired.visible(head)!!.ids())
    }

    @Test fun missingSeamOnTheWayBackKeepsTheReadableLatestAndCanRetry() = runBlocking {
        val rows = Pages()
        val head = rows.read(null)
        rows.missing += 16L
        val oldest = StudioWorkPaging().earlier(head, rows::read)
        val newer = oldest.later(head, rows::read)
        assertTrue(newer.incomplete)
        assertFalse(newer.canRelease(head))
        assertFalse(newer.hasNewer(head))
        assertEquals((17L..32L).toList(), newer.visible(head)!!.ids())
        rows.missing.clear()
        val recovered = newer.retry({ head }, rows::read)
        assertFalse(recovered.incomplete)
        assertEquals(listOf(16L), recovered.visible(head)!!.ids())
        assertEquals((17L..32L).toList(), recovered.later(head, rows::read).visible(head)!!.ids())
    }

    @Test fun recoveredPageStaysVisibleUntilTheCacheMatchesOrTheReaderNavigates() = runBlocking {
        val rows = Pages()
        val cached = rows.read(null)
        val older = StudioWorkPaging().earlier(cached, rows::read)
        rows.ids = (1L..33L).toList()
        val first = older.later({ cached }, rows::read)
        assertEquals(listOf(17L), first.visible(cached)!!.ids())
        val recovered = first.later({ cached }, rows::read)
        assertFalse(recovered.followsLive)
        assertFalse(recovered.canRelease(cached))
        assertEquals((18L..33L).toList(), recovered.visible(cached)!!.ids())
        assertTrue(recovered.canRelease(rows.read(null)))
        rows.ids = (1L..49L).toList()
        val newer = rows.read(null)
        assertFalse(recovered.canRelease(newer))
        assertEquals((18L..33L).toList(), recovered.visible(newer)!!.ids())
        assertEquals((34L..49L).toList(), recovered.later(newer, rows::read).visible(newer)!!.ids())
    }

    @Test fun sparseHealthyRowsDoNotCreateFalsePartialPages() = runBlocking {
        for (size in listOf(1, 2, 3, 4, 7, 16)) for (growth in listOf(0, 1, size, size + 1, 3 * size + 1)) {
            val initial = (1L..(2L * size)).map { it * 11 }
            val rows = Pages(size, initial)
            val cached = rows.read(null)
            var paging = StudioWorkPaging().earlier(cached, rows::read)
            rows.ids = (1L..(2L * size + growth)).map { it * 11 }
            val current = rows.read(null)
            val seen = mutableListOf<Long>()
            do {
                paging = paging.later(current, rows::read)
                assertFalse(paging.incomplete)
                seen += paging.visible(current)!!.ids()
                assertTrue(seen.size <= size + growth)
            } while (paging.page != null)
            assertEquals(rows.ids.drop(size), seen)
        }
    }
}
