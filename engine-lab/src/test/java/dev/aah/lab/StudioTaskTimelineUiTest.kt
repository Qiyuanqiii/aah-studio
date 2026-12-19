package dev.aah.lab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioTaskTimelineUiTest {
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
