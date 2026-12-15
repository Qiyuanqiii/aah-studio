package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioSelectionScrollTest {
    @Test fun firstMeasureDoesNotScrollToAnUnknownPosition() {
        assertEquals(35, studioSelectionScroll(35, 0, Int.MAX_VALUE, 0, 80, rtl = true))
        assertEquals(35, studioSelectionScroll(35, 160, Int.MAX_VALUE, 0, 80, rtl = true))
        assertEquals(0, studioSelectionScroll(35, 240, 0, 20, 100, rtl = false))
    }

    @Test fun revealOnlyTheClippedEdgeWhenSwitchingDirections() {
        val towardsEnd = studioSelectionScroll(0, 160, 240, 240, 345, rtl = false)
        assertEquals(185, towardsEnd)
        assertEquals(185, studioSelectionScroll(towardsEnd, 160, 240, 200, 300, rtl = false))
        assertEquals(20, studioSelectionScroll(towardsEnd, 160, 240, 20, 120, rtl = false))
    }

    @Test fun sameSelectionBecomesVisibleAgainAfterWindowOrFontChanges() {
        assertEquals(0, studioSelectionScroll(0, 320, 80, 180, 300, rtl = false))
        assertEquals(60, studioSelectionScroll(0, 240, 160, 180, 300, rtl = false))
        assertEquals(165, studioSelectionScroll(60, 240, 300, 240, 405, rtl = false))
    }

    @Test fun oversizedLabelShowsItsLogicalStartInEitherDirection() {
        assertEquals(40, studioSelectionScroll(180, 160, 240, 40, 300, rtl = false))
        assertEquals(100, studioSelectionScroll(180, 160, 240, 40, 300, rtl = true))
    }

    @Test fun mirroredLayoutsAlwaysExposeTheSameLogicalRange() {
        for (width in listOf(48, 71, 128)) {
            for (start in 0..(400 - width) step 7) {
                for (current in 0..240 step 13) {
                    val ltr = studioSelectionScroll(current, 160, 240, start, start + width, rtl = false)
                    val rtl = studioSelectionScroll(current, 160, 240, 400 - start - width, 400 - start, rtl = true)
                    assertEquals(ltr, rtl)
                    assertTrue(ltr in 0..240 && start >= ltr && start + width <= ltr + 160)
                    assertEquals(ltr, studioSelectionScroll(ltr, 160, 240, start, start + width, rtl = false))
                }
            }
        }
    }
}
