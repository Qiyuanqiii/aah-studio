package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StudioActionHapticsTest {
    private var pulses = 0
    private val touch = StudioActionHaptics { pulses++ }

    @Test fun keyboardSemanticsAndUnclaimedReleasesCannotAuthorizeLaterClicks() {
        assertNull(touch.claim())
        touch.duringRelease { /* rejected, redirected to settings, or cancelled by a parent */ }
        assertNull(touch.claim())
        assertEquals(0, pulses)
    }

    @Test fun evenAnInterruptedDispatchClearsTheRelease() {
        try {
            touch.duringRelease { throw InterruptedException() }
        } catch (_: InterruptedException) {}
        assertNull(touch.claim())
    }

    @Test fun acceptedTapConfirmsOnceAndDoesNotLeakBetweenControls() {
        val other = StudioActionHaptics { pulses++ }
        repeat(2) {
            touch.duringRelease {
                assertNull(other.claim())
                val confirm = checkNotNull(touch.claim())
                confirm()
                confirm()
                assertNull(touch.claim())
            }
            assertNull(touch.claim())
        }
        assertEquals(2, pulses)
    }

    @Test fun onlySuccessfulDeletionUsesItsOwnReceiptAfterTheDialogCloses() {
        touch.duringRelease { checkNotNull(touch.claim()) } // delete failed; no confirmation
        lateinit var deleted: () -> Unit
        touch.duringRelease { deleted = checkNotNull(touch.claim()) }
        assertEquals(0, pulses)
        assertNull(touch.claim())
        deleted()
        deleted()
        assertEquals(1, pulses)
    }
}
