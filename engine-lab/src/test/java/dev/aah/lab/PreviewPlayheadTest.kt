package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class PreviewPlayheadTest {
    @Test fun newPreviewHasNoBookmarkAndFailedPreviewDropsIt() {
        val preview = PreviewPlayhead()
        preview.suspendAt(12000)
        assertEquals(0, PreviewPlayhead().bookmark)
        assertEquals(12000, preview.bookmark)
        preview.request(7000)
        preview.reset()
        assertFalse(preview.seeking)
        assertEquals(0, preview.bookmark)
    }

    @Test fun suspendBeforeRestoreCompletesOrPreparesAgainNeverSavesAStaleZero() {
        val preview = PreviewPlayhead()
        preview.suspendAt(12000)
        preview.suspendAt(null)
        assertEquals(12000, preview.bookmark)
        assertEquals(12000, preview.request(preview.bookmark))
        preview.suspendAt(0)
        assertEquals(12000, preview.bookmark)
        assertFalse(preview.seeking)
    }

    @Test fun onlyLatestDragIsIssuedAfterFirstAcknowledgement() {
        val preview = PreviewPlayhead()
        assertEquals(12000, preview.request(12000))
        assertNull(preview.request(7000))
        assertNull(preview.request(3500))
        assertEquals(3500, preview.onSeekComplete())
        assertTrue(preview.seeking)
        preview.suspendAt(12000)
        assertEquals(3500, preview.bookmark)
    }

    @Test fun sameTargetNeedsOnlyOneSeekAndSettledPlayheadCanMoveNormally() {
        val preview = PreviewPlayhead()
        assertEquals(3500, preview.request(3500))
        assertNull(preview.request(3500))
        assertNull(preview.onSeekComplete())
        assertFalse(preview.seeking)
        preview.suspendAt(4830)
        assertEquals(4830, preview.bookmark)
        preview.suspendAt(0)
        assertEquals(0, preview.bookmark)
    }
}
