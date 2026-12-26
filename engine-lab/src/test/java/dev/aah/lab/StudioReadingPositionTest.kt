package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioReadingPositionTest {
    private val middle = StudioReadingPosition("turn2", 200, 800, 600, false, "turn3", false)

    @Test fun archiveAndReplyPageSurviveRestart() {
        val saved = middle.copy(cursors = listOf("older", "oldest"), section = 3)
        assertEquals(saved, StudioReadingPosition.decode(saved.encode()))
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
