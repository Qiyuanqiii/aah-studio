package dev.aah.lab

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StudioSelectionMotionTest {
    private val left = Rect(28f, 12f, 123f, 60f)
    private val right = Rect(218f, 12f, 361f, 60f)
    private val recoil = 4f

    private fun frames(from: Rect, to: Rect) =
        (0..240).map { studioSelectionMotionFrame(from, to, it / 240f, recoil) }

    @Test fun asymmetricSlotsSettleExactlyInBothDirections() {
        fun mirror(rect: Rect) = Rect(500f - rect.right, rect.top, 500f - rect.left, rect.bottom)
        for ((from, to) in listOf(left to right, right to left)) {
            val motion = frames(from, to)
            assertEquals(from, motion.first())
            assertEquals(to, motion.last())
            val opposite = frames(mirror(from), mirror(to))
            for ((normal, reflected) in motion.zip(opposite)) {
                val mirrored = mirror(normal)
                assertEquals(mirrored.left, reflected.left, 0.001f)
                assertEquals(mirrored.right, reflected.right, 0.001f)
                assertTrue(normal.width > 0f)
                assertTrue(normal.width <= 1.33f * maxOf(from.width, to.width))
            }
            assertTrue("The longer slot alone must not explain the stretch", motion.maxOf { it.width } > maxOf(from.width, to.width) + 10f)
        }
    }

    @Test fun aTighterPhysicalWidthCapDoesNotCompoundAfterRetargeting() {
        val cap = right.width + 12f
        val outbound = (0..240).map { studioSelectionMotionFrame(left, right, it / 240f, recoil, cap) }
        val stretched = outbound.maxBy { it.width }
        assertTrue("The physical cap applies without removing the stretch", stretched.width in (cap - 1f)..(cap + .01f))
        val reversed = (0..240).map { studioSelectionMotionFrame(stretched, left, it / 240f, recoil, cap) }
        assertEquals(stretched, reversed.first())
        assertEquals(left, reversed.last())
        assertTrue(reversed.maxOf { it.width } <= cap + .01f)
    }

    @Test fun theTrailingEdgeReboundsOnceInsideEitherDestination() {
        for ((from, to) in listOf(left to right, right to left)) {
            val forward = from.center.x < to.center.x
            val motion = frames(from, to)
            val squeezed = motion.indices.filter { i ->
                val r = motion[i]
                if (forward) r.left > to.left + .01f else r.right < to.right - .01f
            }
            assertTrue("The tail enters its own resting slot before release", squeezed.size > 2)
            assertEquals(squeezed, (squeezed.first()..squeezed.last()).toList())
            for (i in squeezed) {
                val r = motion[i]
                assertTrue(r.left >= to.left && r.right <= to.right)
                assertTrue(to.width - r.width in .01f..(recoil + .01f))
                assertEquals(if (forward) to.right else to.left, if (forward) r.right else r.left, .001f)
            }
        }
    }

    @Test fun retargetPreservesBothInFlightEdgesBeforeMovingAgain() {
        val middle = Rect(131f, 12f, 213f, 60f)
        for ((source, target) in listOf(left to right, right to left)) {
            for (progress in listOf(.2f, .4f, .6f, .88f)) {
                val interrupted = studioSelectionMotionFrame(source, target, progress, recoil)
                for (next in listOf(left, middle, right)) {
                    assertEquals(interrupted, studioSelectionMotionFrame(interrupted, next, 0f, recoil))
                    val oneTick = studioSelectionMotionFrame(interrupted, next, .001f, recoil)
                    assertTrue(abs(oneTick.left - interrupted.left) < 4f)
                    assertTrue(abs(oneTick.right - interrupted.right) < 4f)
                    assertEquals(next, studioSelectionMotionFrame(interrupted, next, 1f, recoil))
                }
            }
        }
    }
}
