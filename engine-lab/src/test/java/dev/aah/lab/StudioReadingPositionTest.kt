package dev.aah.lab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class StudioReadingPositionTest {
    @get:Rule val root = TemporaryFolder()
    private val middle = StudioReadingPosition("turn2", 200, 800, 600, false, "turn3", false)

    @Test fun archiveAndReplyPageSurviveRestart() {
        val saved = middle.copy(cursors = listOf("older", "oldest"), section = 3)
        assertEquals(saved, StudioReadingPosition.decode(saved.encode()))
    }

    @Test fun restoredArchiveKeepsBothDirectionsContinuousAfterNewTurns() = runBlocking {
        val store = StudioTaskStore(root.root.resolve("task.json"))
        val scope = StudioTaskScope(TaskMode.CODE, null, "https://fixture.invalid", "fixture")
        var latest = store.save(StudioTaskRecord(scope, "T1").complete("A1", scope))
        fun append(n: Int) {
            latest = store.save(latest.forNext("T$n", scope, false).complete("A$n", scope))
        }
        fun page(cursor: String?) = store.conversationPage(scope, latest.sessionId, latest.changeId, cursor)
        suspend fun StudioReadingPosition.restore() = restoreCursors(latest.changeId) { page(it) }

        for (n in 2..11) append(n)
        val anchor = requireNotNull(page(null).before)
        assertEquals("T2", page(anchor).turns.last().task)
        val saved = middle.copy(turn = anchor, seen = latest.changeId, cursors = listOf(anchor), section = 3)
        val recent = middle.copy(turn = page(null).turns.first().changeId, seen = latest.changeId)
        assertEquals(saved.cursors, saved.restore().cursors)

        suspend fun verify(mark: StudioReadingPosition, n: Int, unread: String): List<String> {
            val position = requireNotNull(StudioReadingPosition.decode(mark.encode()))
            val (path, restored) = position.restore()
            val marks = setOf(StudioBookmark(anchor, false))
            assertEquals(store.bookmarkRows(scope, latest.sessionId, latest.changeId, marks).single().cursors, path)
            val pages = (listOf(null) + path).asReversed().map(::page)
            assertEquals(pages.first(), restored)
            assertEquals((1 until n).map { "T$it" }, pages.flatMap { it.turns }.map { it.task })
            assertEquals(path, pages.asReversed().mapNotNull { it.before })
            assertEquals(unread, position.firstUnread(pages.last().turns.map { it.changeId }, latest.changeId))
            return path
        }

        append(12)
        val firstNew = latest.changeId
        // T3 has moved off the newest page and now shares a page with T2.
        assertEquals(verify(saved, 12, firstNew), recent.restore().cursors)
        for (n in 13..19) append(n)
        val deep = saved.copy(cursors = verify(saved, 19, firstNew), seen = latest.changeId)
        append(20)
        verify(deep, 20, latest.changeId)
        assertEquals(StudioHistoryPage(emptyList(), page(null)), saved.copy(turn = "missing").restore())
    }

    @Test fun restorationStopsAtBrokenLinksAndPropagatesCancellation() = runBlocking {
        val mark = middle.copy(cursors = listOf("stale"))
        val row = StudioConversationTurn("other", "Q", "A", StudioTaskStatus.COMPLETED, false)
        val first = StudioConversationPage(listOf(row), "loop")
        val fallback = StudioHistoryPage(emptyList(), first)
        val reads = mutableSetOf<String?>()
        assertEquals(fallback, mark.copy(cursors = emptyList()).restoreCursors(mark.turn) { assertNull(it); first })
        val retry = fallback.copy(needsRetry = true)
        assertEquals(retry, mark.restoreCursors("new") {
            check(reads.add(it)) { "Repeated cursor" }
            first
        })
        assertEquals(setOf(null, "loop"), reads)
        assertEquals(retry, mark.restoreCursors("new") {
            if (it == null) first else StudioConversationPage(emptyList(), null, incomplete = true)
        })

        val restore = launch {
            mark.restoreCursors("new") {
                assertNull("Read another page after cancellation", it)
                cancel()
                first
            }
            fail("Restore returned after cancellation")
        }
        restore.join()
        assertTrue(restore.isCancelled)
    }

    @Test fun onlyAnOlderReadFailureFallsBackToTheOriginalFirstPage() {
        val mark = middle.copy(cursors = listOf("stale"))
        val row = StudioConversationTurn("turn4", "Q", "A", StudioTaskStatus.COMPLETED, false)
        val first = StudioConversationPage(listOf(row), "turn3")
        fun restore(read: suspend (String?) -> StudioConversationPage) =
            runBlocking { mark.restoreCursors("turn5", read) }

        for (failure in listOf(IOException("Read failed"), SerializationException("Invalid turn JSON"))) {
            val reads = mutableListOf<String?>()
            val restored = restore { cursor ->
                reads += cursor
                when (cursor) {
                    null -> first
                    "turn3" -> StudioConversationPage(listOf(row.copy(changeId = cursor)), "turn2")
                    else -> throw failure
                }
            }
            assertEquals(listOf(null, "turn3", "turn2"), reads)
            assertSame(first, restored.page)
            assertTrue(restored.cursors.isEmpty())
        }
        assertThrows(IOException::class.java) { restore { throw IOException("Unreadable first page") } }
        assertThrows(CancellationException::class.java) {
            restore { if (it == null) first else throw CancellationException("Switched conversations") }
        }
    }

    @Test fun malformedOrInvalidMarkIsIgnored() {
        assertNull(StudioReadingPosition.decode(null))
        assertNull(StudioReadingPosition.decode("{"))
        assertNull(StudioReadingPosition.decode(middle.copy(height = 0).encode()))
        assertNull(StudioReadingPosition.decode(middle.copy(offset = -1).encode()))
        assertNull(StudioReadingPosition.decode(middle.copy(section = -1).encode()))
    }

    @Test fun growingReplyDoesNotPullReaderDown() {
        assertEquals(350, middle.target(150, 2000, 600, 1800, "turn3"))
        assertEquals(470, middle.target(270, 2000, 600, 1800, "turn4"))
    }

    @Test fun resizeScalesWithinTurnAndClampsToViewport() {
        assertEquals(400, middle.target(100, 1200, 400, 900, "turn3"))
        assertEquals(100, middle.target(100, 1200, 400, 100, "turn3"))
        assertEquals(0, middle.target(100, 1200, 400, 0, "turn3"))
    }

    @Test fun rotationWithAllContentVisibleDoesNotCountAsReadingToEnd() {
        val original = ReadingSample(700, 1100, false, false, emptyMap())
        assertFalse(original.copy(y = 0, end = 0).movedSince(original))
        assertFalse(original.copy(y = 420, end = 420).movedSince(original))
        assertTrue(original.copy(y = 420, end = 420, scrolling = true).movedSince(original))
        assertTrue(original.copy(y = 950).movedSince(original))
        assertFalse(original.movedSince(null))
    }

    @Test fun endTracksOnlySameCompletedTurn() {
        val end = middle.copy(atEnd = true)
        assertEquals(1200, end.target(100, 800, 600, 1200, "turn3"))
        assertEquals(300, end.target(100, 800, 600, 1200, "turn4"))
        assertEquals(300, end.copy(pendingReply = true).target(100, 800, 600, 1200, "turn3"))
    }

    @Test fun dividerStartsAtFirstUnseenTurn() {
        assertNull(middle.firstUnread(listOf("turn2"), "turn3"))
        assertEquals("turn4", middle.firstUnread(listOf("turn2", "turn3"), "turn4"))
        assertEquals("turn4", middle.firstUnread(listOf("turn3", "turn4", "turn5"), "turn6"))
        assertEquals("turn5", middle.firstUnread(listOf("turn5"), "turn6"))
        assertEquals("turn6", middle.firstUnread(listOf("turn1", "turn2"), "turn6", olderPage = true))
    }
}
