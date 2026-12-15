package dev.aah.lab

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioPressAnimationTest {
    private val clock = BroadcastFrameClock()
    private val motion = object : MotionDurationScale { override var scaleFactor = 1f }
    private val interactions = MutableInteractionSource()
    private val scale = Animatable(1f)
    private var nanos = 0L

    private fun frames(count: Int) = List(count) {
        clock.sendFrame(nanos)
        nanos += 16_000_000L
        scale.value
    }

    private fun replay(block: suspend () -> Unit) = runBlocking(clock + motion) {
        // Deliver events synchronously and advance only the animation clock, never wall time.
        val job = launch(Dispatchers.Unconfined) { scale.trackStudioPress(interactions, .91f) }
        try { block() } finally { job.cancelAndJoin() }
    }

    @Test fun tapCompletedBeforeFirstFrameStillHasFeedback() = replay {
        val tap = PressInteraction.Press(Offset.Zero)
        interactions.emit(tap)
        interactions.emit(PressInteraction.Release(tap))
        val samples = frames(30)
        assertEquals(.91f, samples.min(), .001f)
        assertEquals(1f, samples.last(), 0f)
    }

    @Test fun nextPressInterruptsTheReleaseAndCancelReturnsToRest() = replay {
        val first = PressInteraction.Press(Offset.Zero)
        interactions.emit(first)
        assertEquals(.91f, frames(8).last(), .001f)
        interactions.emit(PressInteraction.Release(first))
        assertTrue(frames(5).last() > .91f)
        val second = PressInteraction.Press(Offset.Zero)
        interactions.emit(second)
        assertEquals(.91f, frames(12).last(), .001f)
        interactions.emit(PressInteraction.Cancel(second))
        assertEquals(1f, frames(8).last(), 0f)
    }

    @Test fun disabledSystemAnimationsNeverLeaveAnExtraPressFrame() = replay {
        motion.scaleFactor = 0f
        val tap = PressInteraction.Press(Offset.Zero)
        interactions.emit(tap)
        assertTrue(frames(5).all { it == 1f })
        interactions.emit(PressInteraction.Release(tap))
        assertTrue(frames(10).all { it == 1f })
    }
}
