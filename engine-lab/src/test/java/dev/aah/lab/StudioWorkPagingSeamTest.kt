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

    @Test fun anOverlappingTerminalSuffixNeverReplaysTheFullWindow() = runBlocking {
        for (size in listOf(2, 3, 4, 5, 8, 16)) for (gap in 1 until size) {
            val rows = Pages(size, (1L..2L * size).toList())
            val initial = rows.read(null)
            val older = StudioWorkPaging().earlier(initial, rows::read)
            rows.missing += (size + gap).toLong()
            val now = rows.read(null)
            val suffix = older.later(now, rows::read)
            val expected = now.ids().filter { it > size }
            assertEquals(expected, suffix.visible(now)!!.ids())
            assertFalse("size=$size gap=$gap offers a replay", suffix.hasNewer(now))
            assertEquals(expected, suffix.later(now, rows::read).visible(now)!!.ids())
            val previous = suffix.earlier(now, rows::read)
            assertEquals(older.visible(initial), previous.visible(now))
            assertEquals(expected, previous.later(now, rows::read).visible(now)!!.ids())
        }
    }

    @Test fun aRecoveredHeadOffersOnlyStrictlyNewRowsAsItsDisplayCacheCatchesUp() = runBlocking {
        for (size in listOf(2, 3, 4, 5, 8, 16)) {
            for (growth in (0..size + 1) + (2 * size + 1)) {
                val rows = Pages(size, (1L..2L * size).toList())
                val stale = rows.read(null)
                val older = StudioWorkPaging().earlier(stale, rows::read)
                val end = 2L * size + 1
                rows.ids = (1L..end).toList()
                val tip = older.later({ stale }, rows::read).later({ stale }, rows::read)
                assertEquals((end - size + 1..end).toList(), tip.visible(stale)!!.ids())
                assertFalse(tip.hasNewer(stale))
                assertFalse(tip.hasNewer(null))
                assertEquals(tip.visible(stale), tip.later({ stale }, rows::read).visible(stale))
                rows.ids = (1L..end + growth).toList()
                val current = rows.read(null)
                val seen = mutableListOf<Long>()
                var paging = tip
                while (paging.hasNewer(current)) {
                    assertTrue("non-advancing newer at size=$size growth=$growth", seen.size < growth)
                    paging = paging.later(current, rows::read)
                    seen += paging.visible(current)!!.ids()
                }
                assertEquals((end + 1..end + growth).toList(), seen)
            }
        }
    }

    @Test fun newerFillsTheUnreadTailOfAPartialReturnHopBeforeTakingTheNextSavedLink() = runBlocking {
        for (ids in listOf((1L..8L).toList(), listOf(5L, 11L, 23L, 43L, 71L, 113L, 173L, 251L))) {
            val rows = Pages(2, ids)
            val head = rows.read(null)
            var oldest = StudioWorkPaging()
            repeat(3) { oldest = oldest.earlier(head, rows::read) }
            rows.missing += ids[3]
            val partial = oldest.later(head, rows::read)
            assertTrue(partial.incomplete)
            assertEquals(listOf(ids[2]), partial.visible(head)!!.ids())
            val pastGap = partial.later(head, rows::read)
            assertEquals(ids.slice(4..5), pastGap.visible(head)!!.ids())
            assertTrue("a skipped boundary must stay retryable", pastGap.incomplete)
            rows.missing.clear()
            assertEquals(listOf(ids[3]), pastGap.retry({ head }, rows::read).visible(head)!!.ids())
            val filled = partial.later(head, rows::read)
            assertEquals(listOf(ids[3]), filled.visible(head)!!.ids())
            assertFalse(filled.incomplete)
            assertEquals(ids.slice(4..5), filled.later(head, rows::read).visible(head)!!.ids())
            assertEquals(ids.slice(2..3), partial.retry({ head }, rows::read).visible(head)!!.ids())
        }
    }

    @Test fun anEarlierPartialPageRetainsItsOwnUpperBoundBeforeAnySavedReturnLink() = runBlocking {
        val rows = Pages(2, listOf(5L, 11L, 23L, 43L, 71L, 113L, 173L, 251L))
        val head = rows.read(null)
        val middle = StudioWorkPaging().earlier(head, rows::read).earlier(head, rows::read)
        rows.missing += 11L
        val partial = middle.earlier(head, rows::read)
        assertEquals(listOf(5L), partial.visible(head)!!.ids())
        assertTrue(partial.incomplete)
        rows.missing.clear()
        val filled = partial.later(head, rows::read)
        assertEquals(listOf(11L), filled.visible(head)!!.ids())
        assertFalse(filled.incomplete)
        assertEquals(listOf(23L, 43L), filled.later(head, rows::read).visible(head)!!.ids())
    }

    @Test fun aPartialCursorDiscoveredByTheBackwardWalkIsStillVisitedOnTheWayForward() = runBlocking {
        val rows = Pages(2, (1L..4L).toList())
        val initial = rows.read(null)
        val older = StudioWorkPaging().earlier(initial, rows::read)
        rows.ids = (1L..10L).toList()
        rows.missing += 4L
        val head = rows.read(null)
        val partial = older.later(head, rows::read)
        assertEquals(listOf(3L), partial.visible(head)!!.ids())
        assertTrue(partial.incomplete)
        rows.missing.clear()
        val filled = partial.later(head, rows::read)
        assertEquals(listOf(4L), filled.visible(head)!!.ids())
        assertFalse(filled.incomplete)
        assertEquals(listOf(5L, 6L), filled.later(head, rows::read).visible(head)!!.ids())
    }
}
