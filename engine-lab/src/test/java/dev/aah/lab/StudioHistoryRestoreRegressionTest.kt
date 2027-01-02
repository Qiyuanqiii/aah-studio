package dev.aah.lab

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StudioHistoryRestoreRegressionTest {
    private val middle = StudioReadingPosition("2", 200, 800, 600, false, "3", false)

    @Test fun activeTurnKeepsTheSelectedArchiveAndNewerPath() = runBlocking {
        fun row(id: String) = StudioConversationTurn(id, "Q", "A", StudioTaskStatus.COMPLETED, false)
        val pages = mapOf(
            null to StudioConversationPage(listOf(row("5"), row("6")), "4"),
            "4" to StudioConversationPage(listOf(row("3"), row("4")), "2"),
            "2" to StudioConversationPage(listOf(row("1"), row("2")), null),
        )
        val selected = middle.copy(turn = "7", cursors = listOf("4", "2"))
        val reads = mutableListOf<String?>()
        val restored = selected.restoreCursors("7") { reads += it; pages.getValue(it) }
        assertEquals(listOf(null, "4", "2"), reads)
        assertEquals(selected.cursors, restored.cursors)
        assertEquals(pages.getValue("2"), restored.page)
        assertEquals(pages.getValue("4"), pages.getValue(restored.cursors.dropLast(1).lastOrNull()))
        assertEquals(selected, restored.restoredPosition(selected, "7"))

        // A previously saved cursor is a turn ID, not a reliable current page boundary.
        val shifted = selected.copy(cursors = listOf("5", "3"))
        assertEquals(listOf("4"), shifted.restoreCursors("7") { pages.getValue(it) }.cursors)
        val gone = selected.copy(cursors = listOf("missing")).restoreCursors("7") { pages.getValue(it) }
        assertFalse(gone.needsRetry)
        assertTrue(gone.cursors.isEmpty())
    }

    @Test fun transientFallbackDoesNotReplaceTheMarkAndCanRetry() = runBlocking {
        val row = StudioConversationTurn("4", "Q", "A", StudioTaskStatus.COMPLETED, false)
        val first = StudioConversationPage(listOf(row), "3")
        val older = StudioConversationPage(listOf(row.copy(changeId = "3")), null)
        for (turn in listOf("3", "5")) {
            val saved = middle.copy(turn = turn, seen = "5", cursors = listOf("3"), section = 2)
            val failed = saved.restoreCursors("5") {
                if (it == null) first else throw IOException("temporary archive read failure")
            }
            assertSame(first, failed.page)
            assertTrue(failed.needsRetry)
            assertEquals(saved, failed.restoredPosition(saved, "5"))
            assertFalse(failed.archiveLoad().ready)

            val retried = saved.restoreCursors("5") { if (it == null) first else older }
            assertSame(older, retried.page)
            assertEquals(saved, retried.restoredPosition(saved, "5"))
            assertTrue(retried.archiveLoad().ready)
        }
        val gone = middle.copy(turn = "missing")
        val exhausted = gone.restoreCursors("5") { if (it == null) first else older }
        assertFalse(exhausted.needsRetry)
        assertNull(exhausted.restoredPosition(gone, "5"))
    }

    @Test fun aPartialPageCanLocateAnAnchorWithoutConfirmingItsReadingPosition() = runBlocking {
        val row = StudioConversationTurn("3", "Q", "A", StudioTaskStatus.COMPLETED, false)
        val first = StudioConversationPage(listOf(row.copy(changeId = "4")), "3")
        val older = StudioConversationPage(listOf(row), null)
        // A broken first row leaves the current turn visible by itself. A broken link
        // after a readable older row can still leave the saved historical turn on screen.
        for (current in listOf(true, false)) {
            val saved = middle.copy(turn = if (current) "5" else "3", seen = "2",
                cursors = if (current) emptyList() else listOf("obsolete"), section = 2)
            val path = if (current) emptyList() else listOf("3")
            val partial = if (current) StudioConversationPage(emptyList(), null, incomplete = true)
                else older.copy(incomplete = true)
            val result = saved.restoreCursors("5") { if (current || it != null) partial else first }
            assertEquals(path, result.cursors)
            assertSame(partial, result.archiveLoad().page)
            assertTrue(result.archiveLoad().unavailable)
            assertFalse(result.archiveLoad().ready)
            assertSame(saved, result.restoredPosition(saved, "5"))
            val recovered = saved.restoreCursors("5") { if (it == null) first else older }
            assertTrue(recovered.archiveLoad().ready)
            assertEquals(saved.copy(cursors = path), recovered.restoredPosition(saved, "5"))
        }
    }

    @Test fun freshAndExplicitPagesKeepReadableRowsWithoutStartingTracking() = runBlocking {
        val row = StudioConversationTurn("3", "Q", "A", StudioTaskStatus.COMPLETED, false)
        // An unmarked first visit can return either an incomplete empty page or a truly empty history.
        // A non-null request overrides even a valid saved mark and retains any readable rows.
        for (path in listOf(null, emptyList(), listOf("4", "3"))) {
            val rows = if (path == null) emptyList() else listOf(row)
            val partial = StudioConversationPage(rows, null, incomplete = true)
            val complete = partial.copy(incomplete = false)
            val saved = if (path == null) null else middle
            val reads = mutableListOf<String?>()
            suspend fun load(page: StudioConversationPage) = loadStudioHistoryPage(path, saved, "5") {
                reads += it
                page
            }
            val result = load(partial)
            assertEquals(path.orEmpty(), result.cursors)
            assertSame(partial, result.archiveLoad().page)
            assertTrue(result.archiveLoad().unavailable)
            assertFalse(result.archiveLoad().ready)
            val recovered = load(complete)
            assertSame(complete, recovered.archiveLoad().page)
            assertTrue(recovered.archiveLoad().ready)
            assertEquals(listOf(path?.lastOrNull(), path?.lastOrNull()), reads)
        }
    }
}
