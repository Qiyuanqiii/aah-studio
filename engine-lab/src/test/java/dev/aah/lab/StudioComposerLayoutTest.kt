package dev.aah.lab

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioComposerLayoutTest {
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
}
