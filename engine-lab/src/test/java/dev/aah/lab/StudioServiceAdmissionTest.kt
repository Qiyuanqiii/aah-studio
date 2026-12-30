package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioServiceAdmissionTest {
    @Test fun lockedResumeKeepsAcceptedQueueUntilFocusReturns() {
        val startup = StudioQueueStartup()
        var visible = false
        var launches = 0
        var rejected = 0
        fun wake() = startup.startWithForeground(
            { true }, { visible }, { launches++ }, { rejected++ },
        )
        wake() // queued work during restore
        wake() // ON_RESUME while the keyguard still owns the screen
        assertEquals(0, launches)
        assertEquals("no service call was attempted; don't mark durable turns for review", 0, rejected)

        visible = true
        wake() // same resumed activity regains window focus
        wake() // also safe when both restored/resumed and focused callbacks arrive
        assertEquals(1, launches)
        assertEquals(0, rejected)
    }

    @Test fun actualLaunchDenialStillReportsAndReleasesTheRequest() {
        val startup = StudioQueueStartup()
        var attempts = 0
        var rejections = 0
        fun wake() = startup.startWithForeground({ true }, { true }, {
            attempts++
            if (attempts == 1) error("platform refused the foreground start")
        }, { rejections++ })
        wake()
        assertEquals(1, rejections)
        wake() // explicit user requeue after rejection
        wake()
        assertEquals(2, attempts)
        assertEquals(1, rejections)
    }

    @Test fun focusWithNoRunnableTaskNeverConsultsOrStartsTheForegroundService() {
        val startup = StudioQueueStartup()
        repeat(4) {
            startup.startWithForeground({ false }, { error("no keyguard lookup needed") },
                { fail("no service") }, { fail("no rejection") })
        }
    }
}
