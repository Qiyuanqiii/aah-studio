package dev.aah.lab

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioComposerLayoutTest {
    @Test fun expandInputRequiresBothToolbarRoomAndReadingSpace() {
        assertNull(studioExpandedComposerHeight(599.dp, 800.dp, 1f))
        assertNull(studioExpandedComposerHeight(740.dp, 439.dp, 1f))
        assertNull(studioExpandedComposerHeight(360.dp, 800.dp, .85f))
        assertNull(studioExpandedComposerHeight(740.dp, 800.dp, 1.25f))
        assertNull(studioExpandedComposerHeight(720.dp, 480.dp, 1.2f))
        assertEquals(164.dp, studioExpandedComposerHeight(600.dp, 440.dp, 1f))
        assertEquals(204.dp, studioExpandedComposerHeight(720.dp, 600.dp, 1.2f))
        assertEquals(260.dp, studioExpandedComposerHeight(740.dp, 1200.dp, 1f))
    }

    @Test fun narrowKeyboardWindowMovesAttachmentsAboveInputWhenHeightAllows() {
        // 320 dp window minus 8 dp on each side of the card and 6 dp inside each edge.
        val width = 292.dp
        assertNull(compactAttachmentWidth(width, 140.dp, hasTools = true))
        val inline = requireNotNull(compactAttachmentWidth(width, 80.dp, hasTools = true))
        assertEquals(100.dp, width - 48.dp * 3 - inline)
    }

    @Test fun shortWindowsReserveTheButtonsAndAtLeastOneTouchTargetForInput() {
        for (width in 240..740) {
            for (hasTools in listOf(false, true)) {
                val chips = requireNotNull(compactAttachmentWidth(width.dp, 72.dp, hasTools))
                val input = width.dp - (if (hasTools) 144.dp else 96.dp) - chips
                assertTrue(chips in 48.dp..132.dp)
                assertTrue(input >= 48.dp)
                if (width >= 304) assertTrue(input >= 112.dp)
            }
        }
    }

    @Test fun landscapeKeepsChipsInTheComposerAndUsesSpaceFreedByAbsentTools() {
        assertEquals(132.dp, compactAttachmentWidth(640.dp, 144.dp, hasTools = true))
        assertEquals(104.dp, compactAttachmentWidth(360.dp, 144.dp, hasTools = true))
        assertEquals(132.dp, compactAttachmentWidth(360.dp, 144.dp, hasTools = false))
    }

    @Test fun changingRequirementsKeepsInputAndStopReachableInShortWindows() {
        for (width in 240..740) for (hasTools in listOf(false, true)) {
            val direct = directCompactRequirementsAction(width.dp, hasTools)
            val hasMenu = hasTools || !direct
            val chips = requireNotNull(compactAttachmentWidth(width.dp, 72.dp, hasMenu, direct))
            val buttons = 2 + (if (hasMenu) 1 else 0) + (if (direct) 1 else 0)
            assertTrue(chips >= 48.dp)
            assertTrue(width.dp - (48 * buttons).dp - chips >= 48.dp)
        }
        assertFalse(directCompactRequirementsAction(287.dp, hasTools = true))
        assertTrue(directCompactRequirementsAction(288.dp, hasTools = true))
    }
}
