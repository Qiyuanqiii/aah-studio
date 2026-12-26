package dev.aah.gradleworker

import org.junit.Assert.*
import org.junit.Test

class SelectedTestSuiteReportTest {
    @Test fun reportCandidatesUseTheApprovedPathsWithoutRenamingOrChangingExecution() {
        val paths = listOf(":core:integrationTest", ":core:assemble")
        val selection = GradleSelection(paths)
        assertEquals(paths, selection.reportCandidates(assembleApk = false))
        assertEquals(paths, selection.arguments())
        // Test-only/filter admission remains separate from read-only report observation.
        assertTrue(selection.testTasks.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { GradleSelection(paths, "sample.FlowTest") }
    }

    @Test fun listingStillHasNoCandidatesAndTheLegacyApkTargetIsIncludedOnce() {
        assertTrue(GradleSelection(emptyList(), listTasks = true).reportCandidates(false).isEmpty())
        val standard = ":app:testDebugUnitTest"
        assertEquals(listOf(":app:assembleDebug", standard),
            GradleSelection(listOf(":app:assembleDebug")).reportCandidates(true))
        assertEquals(listOf(standard), GradleSelection(listOf(standard)).reportCandidates(true))
    }
}
