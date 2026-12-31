package dev.aah.lab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioWorkPagingTest {
    @get:Rule val folders = TemporaryFolder()
    private val ledger by lazy { StudioConversationLedger(folders.newFolder()) }
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://fixture.invalid/responses", "fixture")
    private val record = StudioTaskRecord(scope, "work history")

    private fun append(attempt: Int, ids: Iterable<Long>) {
        for (id in ids) ledger.work(record, attempt,
            StudioPublicWorkStep(id, StudioPublicWorkKind.READ_FILE, StudioPublicWorkState.PASSED))
    }

    private fun reader(limit: Int): StudioWorkPageReader = { before ->
        ledger.publicWorkPage(scope, record.sessionId, record.changeId, before, limit)
    }

    private fun StudioPublicWorkPage.rows() = attempts.flatMap { attempt ->
        attempt.steps.map { attempt.number to it.id }
    }

    @Test fun returningAfterMoreThanOnePageOfGrowthShowsEveryStepOnce() = runBlocking {
        val read = reader(16)
        append(1, 1L..32L)
        val original = read(null)
        assertEquals((17L..32L).map { 1 to it }, original.rows())
        var paging = StudioWorkPaging().earlier(original, read)
        assertEquals((1L..16L).map { 1 to it }, requireNotNull(paging.page).rows())

        append(1, 33L..49L)
        val head = read(null)
        val expected = (17L..49L).map { 1 to it }
        val seen = mutableListOf<Pair<Int, Long>>()
        do {
            paging = paging.later(head, read)
            val rows = (paging.page ?: head).rows()
            assertTrue(rows.size in 1..16)
            seen += rows
            assertTrue("Failed to reach live head: $seen", seen.size <= expected.size)
        } while (paging.page != null)
        assertEquals(expected, seen)
    }

    @Test fun unchangedHeadAllowsRoundTripAcrossAnAttemptBoundary() = runBlocking {
        val read = reader(3)
        append(1, 1L..4L)
        ledger.finishAttempt(record, 1, StudioPublicWorkState.BLOCKED)
        append(2, 1L..3L)
        val head = read(null)
        val middle = StudioWorkPaging().earlier(head, read)
        val previous = requireNotNull(middle.page)
        assertEquals(listOf(1 to 2L, 1 to 3L, 1 to 4L), previous.rows())
        assertEquals(StudioPublicWorkState.BLOCKED, previous.attempts.single().outcome)
        val oldest = middle.earlier(head, read)
        val first = requireNotNull(oldest.page)
        assertEquals(listOf(1 to 1L), first.rows())
        assertNull(first.before)
        assertEquals(first, oldest.earlier(head) { error("past oldest") }.page)
        val back = oldest.later(head, read)
        assertEquals(previous, back.page)
        val latest = back.later(head, read)
        assertNull(latest.page)
        assertNull(latest.later(head) { error("past latest") }.page)
    }

    @Test fun cancelledReturnCanRetryWithSparseIdsReusedAcrossAttempts() = runBlocking {
        val read = reader(3)
        append(1, listOf(1L, 10L, 20L, 30L))
        ledger.finishAttempt(record, 1, StudioPublicWorkState.BLOCKED)
        append(2, listOf(1L, 10L))
        val older = StudioWorkPaging().earlier(read(null), read)
        append(2, listOf(20L, 30L, 40L, 50L))
        val head = read(null)
        val cancelled = CancellationException("reader closed")
        val result = runCatching {
            older.later(head) { cursor ->
                if (cursor?.attempt == 1) throw cancelled
                read(cursor)
            }
        }
        assertSame(cancelled, result.exceptionOrNull())

        val first = older.later(head, read)
        assertEquals(older.page, first.earlier(head, read).page)
        val second = first.later(head, read)
        val rows = requireNotNull(first.page).rows() + requireNotNull(second.page).rows()
        assertEquals(listOf(1 to 30L, 2 to 1L, 2 to 10L, 2 to 20L), rows)
        assertNull(second.later(head, read).page)
    }

    @Test fun returningWithoutALiveHeadKeepsTheFreshlyReadPage() = runBlocking {
        val read = reader(2)
        append(1, 1L..4L)
        val older = StudioWorkPaging().earlier(read(null), read)
        ledger.finishAttempt(record, 1, StudioPublicWorkState.PASSED)

        val back = older.later({ null }, read)
        assertNull(back.page)
        assertEquals(read(null), back.recoveredHead)
    }

    @Test fun stepAddedDuringAttemptBoundaryReadDoesNotDisplaceTheFirstRetryStep() = runBlocking {
        val read = reader(2)
        append(1, 1L..2L)
        ledger.finishAttempt(record, 1, StudioPublicWorkState.BLOCKED)
        append(2, 1L..2L)
        var head = read(null)
        val older = StudioWorkPaging().earlier(head, read)
        val resume = CompletableDeferred<Unit>()
        val returning = async(start = CoroutineStart.UNDISPATCHED) {
            older.later({ head }) { cursor ->
                if (cursor == StudioPublicWorkCursor(1, null)) resume.await()
                read(cursor)
            }
        }
        assertFalse(returning.isCompleted)
        append(2, listOf(3L))
        head = read(null)
        resume.complete(Unit)

        val back = returning.await()
        assertEquals(listOf(2 to 1L), requireNotNull(back.page).rows())
        assertNull(back.later(head, read).page)
    }
}
