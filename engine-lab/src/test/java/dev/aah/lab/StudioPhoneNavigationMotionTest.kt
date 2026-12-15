package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StudioPhoneNavigationMotionTest {
    private val tabs = StudioPage.entries.indices
    private val recoil = 0.04f // Logical slot units.
    private val epsilon = 0.0001f

    private fun frames(source: StudioPhoneNavEdges, destination: Int) =
        (0..240).map { studioPhoneNavFrame(source, destination, it / 240f, recoil) }

    @Test fun everyPairStartsAndEndsExactlyAndMirrorsItsDirection() {
        val mirror = tabs.last
        for (from in tabs) for (to in tabs) {
            val start = StudioPhoneNavEdges.at(from)
            val end = StudioPhoneNavEdges.at(to)
            val motion = frames(start, to)
            val opposite = frames(StudioPhoneNavEdges.at(mirror - from), mirror - to)
            assertEquals(start, motion.first())
            assertEquals(end, motion.last())
            for ((normal, reverse) in motion.zip(opposite)) {
                assertEquals(mirror - normal.start, reverse.end, epsilon)
                assertEquals(mirror - normal.end, reverse.start, epsilon)
            }
        }
    }

    @Test fun aLongMoveStretchesWithinHalfASlotAndReboundsOnceAtTheDestination() {
        for ((from, to) in listOf(tabs.first to tabs.last, tabs.last to tabs.first)) {
            val reference = StudioPhoneNavEdges.at(to)
            val motion = frames(StudioPhoneNavEdges.at(from), to)
            val extension = motion.map { it.end - it.start }
            val peak = extension.max()
            assertTrue("A long move should visibly stretch, without spanning two slots: $peak", peak in 0.15f..0.5f)
            val squeezing = extension.indices.filter { extension[it] < -epsilon }
            assertTrue("There must be one visible inward recoil", squeezing.size > 2)
            assertEquals(squeezing, (squeezing.first()..squeezing.last()).toList())
            assertTrue("The recoil occurs after the stretch", squeezing.first() > extension.indexOf(peak))
            assertTrue("The rebound may not exceed the requested amount", extension.min() >= -recoil - epsilon)
            val head = if (to > from) motion.map { it.end } else motion.map { it.start }
            squeezing.forEach { assertEquals(reference.start, head[it], epsilon) }
        }
    }

    @Test fun aRapidRetargetStartsFromTheExactInFlightEdges() {
        val first = StudioPhoneNavEdges.at(tabs.first)
        val last = StudioPhoneNavEdges.at(tabs.last)
        for ((start, end) in listOf(first to last, last to first)) {
            for (t in listOf(.21f, .45f, .67f, .86f)) {
                val before = studioPhoneNavFrame(start, end.start.toInt(), t, recoil)
                for (newTarget in tabs) {
                    val atRetarget = studioPhoneNavFrame(before, newTarget, 0f, recoil)
                    val justAfter = studioPhoneNavFrame(before, newTarget, .001f, recoil)
                    assertEquals(before, atRetarget)
                    assertTrue(abs(before.start - justAfter.start) < .03f)
                    assertTrue(abs(before.end - justAfter.end) < .03f)
                    assertEquals(StudioPhoneNavEdges.at(newTarget), frames(before, newTarget).last())
                }
            }
        }
    }
}
