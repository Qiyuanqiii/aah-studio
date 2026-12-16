package dev.aah.lab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioFirstRunUiTest {
    @Test fun incompleteOrFailedResultNeverBecomesInstallable() {
        assertFalse(FirstRunSampleResult().verifiedSample())
        assertFalse(FirstRunSampleResult(junit = "Tests run: 2, Failures: 0").verifiedSample())
        assertFalse(FirstRunSampleResult(error = "Cancelled").verifiedSample())
    }

    @Test fun activityInstancesShareOneBuildSlot() {
        assertTrue(StudioFirstRunBuildSlot.acquire())
        try {
            assertTrue(StudioFirstRunBuildSlot.occupied)
            assertFalse(StudioFirstRunBuildSlot.acquire())
        } finally {
            StudioFirstRunBuildSlot.release()
        }
        assertFalse(StudioFirstRunBuildSlot.occupied)
    }
}
