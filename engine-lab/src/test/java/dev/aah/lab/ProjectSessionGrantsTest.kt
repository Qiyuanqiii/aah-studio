package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectSessionGrantsTest {
    private val parent = "content://test.documents/tree/workspace"
    private val independent = "content://test.documents/tree/independent"
    private val other = "content://test.documents/tree/other"

    @Test
    fun forgettingAChildProjectRetainsItsWorkspaceGrant() {
        val shared = ProjectGrants(project = parent, workspace = parent)
        assertTrue(shared.projectUsesWorkspace)
        assertTrue(shared.unusedAfter(shared.copy(project = null)).isEmpty())
    }

    @Test
    fun switchingWorkspacesRetainsTheOldGrantWhileTheProjectUsesIt() {
        val shared = ProjectGrants(project = parent, workspace = parent)
        val switched = shared.copy(workspace = other)
        assertTrue(shared.unusedAfter(switched).isEmpty())
        assertEquals(setOf(parent), switched.unusedAfter(switched.copy(project = null)))
    }

    @Test
    fun forgettingWorkspaceAndItsChildReleasesTheirSharedGrantOnce() {
        val shared = ProjectGrants(project = parent, workspace = parent)
        assertEquals(setOf(parent), shared.unusedAfter(ProjectGrants(null, null)))
    }

    @Test
    fun forgettingAWorkspaceKeepsTheIndependentProject() {
        val separate = ProjectGrants(project = independent, workspace = parent)
        assertFalse(separate.projectUsesWorkspace)
        assertEquals(setOf(parent), separate.unusedAfter(separate.copy(workspace = null)))
    }

    @Test
    fun activationReleasesAnIndependentPreviousProject() {
        val previous = ProjectGrants(project = independent, workspace = parent)
        assertEquals(setOf(independent), previous.unusedAfter(previous.copy(project = parent)))
    }
}
