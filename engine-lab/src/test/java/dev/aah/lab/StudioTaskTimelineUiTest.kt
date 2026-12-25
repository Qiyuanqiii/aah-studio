package dev.aah.lab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioTaskTimelineUiTest {
    @Test fun jumpAppearsOnlyOutsideTheFollowMargin() {
        assertFalse(studioAwayFromTail(Int.MAX_VALUE, 0, 64))
        assertFalse(studioAwayFromTail(0, 0, 64))
        assertFalse(studioAwayFromTail(1000, 936, 64))
        assertTrue(studioAwayFromTail(1000, 935, 64))
        assertFalse(studioAwayFromTail(500, 800, 64))
    }

    @Test fun archivedAndUnchangedTextDoNotSignalNewReplies() {
        val first = StudioReplyUpdate(false, "摘要")
        assertFalse(StudioReplyUpdate(false, "归档全文").addsReplyAfter(first))
        val streaming = StudioReplyUpdate(true, "部分回答")
        assertFalse(streaming.addsReplyAfter(streaming))
        assertFalse(StudioReplyUpdate(false, "部分回答").addsReplyAfter(streaming))
        assertFalse(StudioReplyUpdate(true, "  ").addsReplyAfter(streaming))
    }

    @Test fun streamingAndFinalOnlyAnswersSignalNewContent() {
        val start = StudioReplyUpdate(true, "")
        val first = StudioReplyUpdate(true, "第一行")
        val last = StudioReplyUpdate(false, "第一行\n第二行")
        assertTrue(first.addsReplyAfter(start))
        assertTrue(first.copy(text = "第一行\n第二").addsReplyAfter(first))
        assertTrue(last.addsReplyAfter(first))
        assertTrue(last.addsReplyAfter(start))
    }

    @Test fun onlyNearTailFollowsGrowth() {
        assertTrue(studioFollowTail(1000, 1280, 950, 64, false))
        assertTrue(studioFollowTail(0, 240, 0, 64, false))
        assertFalse(studioFollowTail(1000, 1280, 250, 64, false))
        assertFalse(studioFollowTail(1000, 1280, 985, 64, true))
    }

    @Test fun initialAndShrinkingLayoutsDoNotJump() {
        assertFalse(studioFollowTail(Int.MAX_VALUE, 850, 0, 64, false))
        assertFalse(studioFollowTail(850, Int.MAX_VALUE, 840, 64, false))
        assertFalse(studioFollowTail(850, 840, 840, 64, false))
        assertFalse(studioFollowTail(850, 850, 850, 64, false))
    }
}
