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
    fun sharedAndIndependentlyAcquiredPermissionBitsSurviveAnUnlink() {
        val registry = StudioProjectRegistry(ownedPermissions = mapOf(parent to 3, independent to 2))
        // A direct picker had already acquired read access to 'independent'. Its bit is not ours to release.
        assertEquals(mapOf(independent to 2), registry.unusedPermissions(setOf(parent, other)))
        assertEquals(mapOf(parent to 3), registry.unusedPermissions(setOf(independent)))
        assertTrue(registry.unusedPermissions(setOf(parent, independent)).isEmpty())
        assertFalse(registry.unusedPermissions(emptySet()).containsKey(other))
    }

    @Test
    fun activationReleasesAnIndependentPreviousProject() {
        val previous = ProjectGrants(project = independent, workspace = parent)
        assertEquals(setOf(independent), previous.unusedAfter(previous.copy(project = parent)))
    }
}
