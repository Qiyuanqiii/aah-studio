package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioTaskProjectsTest {
    @Test
    fun stableIdDoesNotDependOnNameButAReplacementGrantGetsANewEpoch() {
        val original = root("sample/docs", "同名工程", time = 100)
        val renewed = root("sample/docs", "目录重命名", time = 101)
        val sameName = root("other/docs", original.name, time = 100)
        assertEquals(original.id, renewed.id)
        assertNotEquals(original.id, sameName.id)
        assertNotEquals(original.grantGeneration, renewed.grantGeneration)
        assertTrue(original.matchesPersistedTime(100))
        assertFalse(original.matchesPersistedTime(101))
        assertFalse(original.sameGrant(renewed))
    }

    @Test
    fun frozenProjectRemainsBoundToOriginalGroupAndUnknownIdsDoNotFallback() {
        val a = root("team-a/app")
        val b = root("team-a/site")
        val c = root("team-c/app")
        val d = root("team-c/site")
        val first = StudioTaskProjects(a, listOf(b))
        val next = StudioTaskProjects(c, listOf(d))
        val registry = StudioProjectRegistry(listOf(next, first))
        assertSame(b, registry.expected(first, b.id))
        assertSame(a, registry.expected(first, a.id))
        assertThrows(ProjectAccessException::class.java) { registry.expected(first, d.id) }
        assertThrows(ProjectAccessException::class.java) { registry.expected(next, b.id) }
        assertNull(first.lookup(b.name))
    }

    @Test
    fun removingAndAddingSameDirectoryCannotResurrectAnOldTask() {
        val a = root("team-a/app")
        val b = root("team-a/site")
        val snapshot = StudioTaskProjects(a, listOf(b))
        val initial = StudioProjectRegistry(listOf(snapshot))
        val removed = initial.updated(snapshot.copy(secondary = emptyList()))
        assertThrows(ProjectAccessException::class.java) { removed.expected(snapshot, b.id) }
        assertSame(a, removed.expected(snapshot, a.id))
        val replacement = root("team-a/site")
        val current = StudioTaskProjects(a, listOf(replacement))
        val updated = removed.updated(current)
        assertEquals(b.id, replacement.id)
        assertThrows(ProjectAccessException::class.java) { updated.expected(snapshot, b.id) }
        assertSame(replacement, updated.expected(current, replacement.id))
    }

    @Test
    fun forgettingAProjectRevokesBothIncomingLinksAndItsOwnGroupButKeepsUnrelatedRoots() {
        val a = root("a/app")
        val b = root("b/app")
        val secondGrant = root("b/app")
        val c = root("c/app")
        val d = root("d/app")
        val ab = StudioTaskProjects(a, listOf(b, d))
        val cb = StudioTaskProjects(c, listOf(secondGrant))
        val bd = StudioTaskProjects(b, listOf(d))
        val change = StudioProjectRegistry(listOf(ab, cb, bd)).withoutProject(b.id)
        assertEquals(listOf(ab.copy(secondary = listOf(b)), cb, bd), change.affected)
        val retained = StudioProjectRegistry.fromJson(change.remaining.toJson())
        assertNull(retained.group(b.uri))
        assertEquals(listOf(d), retained.group(a.uri)!!.secondary)
        assertTrue(retained.group(c.uri)!!.secondary.isEmpty())
        assertEquals(d, retained.expected(ab, d.id))
        assertEquals(c, retained.expected(cb, c.id))
        assertThrows(ProjectAccessException::class.java) { retained.expected(ab, b.id) }
        assertThrows(ProjectAccessException::class.java) { retained.expected(cb, b.id) }
        assertThrows(ProjectAccessException::class.java) { retained.expected(bd, d.id) }

        // A new picker grant can have the same timestamp, but never the old registration epoch.
        val renewed = root("b/app")
        val fresh = ab.copy(secondary = listOf(renewed, d))
        val reauthorized = retained.updated(fresh)
        assertSame(renewed, reauthorized.expected(fresh, b.id))
        assertThrows(ProjectAccessException::class.java) { reauthorized.expected(ab, b.id) }
        assertThrows(ProjectAccessException::class.java) { reauthorized.expected(cb, b.id) }
    }

    @Test
    fun unlinkingOneSecondaryKeepsTheSameDirectoryUsableByAnotherGroupAndAsPrimary() {
        val b = root("b")
        val ab = StudioTaskProjects(root("a"), listOf(b))
        val cb = StudioTaskProjects(root("c"), listOf(root("b")))
        val bd = StudioTaskProjects(b, listOf(root("d")))
        val retained = StudioProjectRegistry(listOf(ab, cb, bd), mapOf(b.uri to 3))
            .withoutSecondary(ab.primary.uri, b.id)
        assertThrows(ProjectAccessException::class.java) { retained.expected(ab, b.id) }
        assertEquals(cb.secondary.single(), retained.expected(cb, b.id))
        assertSame(b, retained.expected(bd, b.id))
        assertSame(retained, retained.withoutSecondary(ab.primary.uri, b.id))
        assertTrue(retained.unusedPermissions(setOf(b.uri)).isEmpty())
    }

    @Test
    fun workspaceRevocationOnlyInvalidatesRegistrationsBoundToThatTree() {
        val workspace = root("work").uri
        val direct = root("work/b")
        val child = direct.copy(uri = "$workspace/document/primary%3Awork%2Fb")
        val sibling = root("work/s").copy(uri = "$workspace/document/primary%3Awork%2Fs")
        val linked = StudioTaskProjects(root("a"), listOf(direct))
        val throughParent = StudioTaskProjects(child, listOf(root("c")))
        val otherChild = StudioTaskProjects(sibling, listOf(root("d")))
        val original = StudioProjectRegistry(listOf(linked, throughParent, otherChild))
        val removal = original.withoutWorkspace(workspace) { it.substringBefore("/document/") }
        assertEquals(listOf(throughParent, otherChild), removal.affected)
        assertSame(direct, removal.remaining.expected(linked, direct.id))
        assertThrows(ProjectAccessException::class.java) { removal.remaining.expected(throughParent, child.id) }
        val onlyChild = original.withoutProject(child.id)
        assertEquals(listOf(linked, throughParent), onlyChild.affected)
        assertSame(sibling, onlyChild.remaining.expected(otherChild, sibling.id))
    }

    @Test
    fun replacingThePrimaryEpochInvalidatesEveryFrozenRouteEvenWithSameSecondary() {
        val a = root("team-a/app")
        val b = root("team-a/site")
        val snapshot = StudioTaskProjects(a, listOf(b))
        val current = StudioTaskProjects(root("team-a/app", time = 2), listOf(b))
        val changed = StudioProjectRegistry(listOf(current))
        assertThrows(ProjectAccessException::class.java) { changed.expected(snapshot, a.id) }
        assertThrows(ProjectAccessException::class.java) { changed.expected(snapshot, b.id) }
    }

    @Test
    fun immutableFrozenJsonRoundTripsStableIdentityAndRejectsIncompleteOrDuplicateRecords() {
        val a = root("apk")
        val b = root("site")
        val snapshot = StudioTaskProjects(a, listOf(b))
        val parsed = StudioTaskProjects.fromJson(snapshot.toJson())!!
        assertEquals(snapshot, parsed)
        assertThrows(UnsupportedOperationException::class.java) { (parsed.secondary as MutableList).clear() }
        assertNull(StudioTaskProjects.fromJson(JsonObject(emptyMap())))
        val duplicate = JsonObject(snapshot.toJson() + ("secondary" to JsonArray(listOf(a.toJson()))))
        assertNull(StudioTaskProjects.fromJson(duplicate))
        assertNull(StudioProjectRoot.fromJson(JsonObject(b.toJson() - "grantGeneration")))
    }

    @Test
    fun registryCannotLoseWhichPermissionBitsItOwnsInAProcessRestart() {
        val a = root("apk")
        val b = root("web")
        val group = StudioTaskProjects(a, listOf(b))
        val recorded = StudioProjectRegistry().updated(group, b.uri, 2).updated(group, b.uri, 1)
        assertEquals(3, recorded.ownedPermissions[b.uri])
        assertEquals(recorded, StudioProjectRegistry.fromJson(recorded.toJson()))
        assertNull(StudioProjectRegistry.fromJson("{").group(a.uri))
    }

    @Test
    fun canonicalProviderRelationRejectsSameParentAndChildButAllowsSiblingNames() {
        fun follows(parent: List<String>, child: List<String>) = child.take(parent.size) == parent
        assertTrue(studioProjectRootsOverlap(listOf("docs"), listOf("docs"), ::follows))
        assertTrue(studioProjectRootsOverlap(listOf("docs"), listOf("docs", "site"), ::follows))
        assertTrue(studioProjectRootsOverlap(listOf("docs", "site"), listOf("docs"), ::follows))
        assertFalse(studioProjectRootsOverlap(listOf("docs", "site"), listOf("docs", "site-copy"), ::follows))
        assertThrows(ProjectAccessException::class.java) {
            studioProjectRootsOverlap("apk", "site") { _, _ -> false }
        }
    }

    @Test
    fun aStoredAuthorizationOnlyLetsAStillActiveReadWriteGrantDispatch() {
        assertTrue(validStudioPersistedAccess(read = true, write = true, active = true, persistedTime = 1))
        assertFalse(validStudioPersistedAccess(read = true, write = false, active = true, persistedTime = 1))
        assertFalse(validStudioPersistedAccess(read = false, write = true, active = true, persistedTime = 1))
        assertFalse(validStudioPersistedAccess(read = true, write = true, active = false, persistedTime = 1))
        assertFalse(validStudioPersistedAccess(read = true, write = true, active = true, persistedTime = -1))
    }

    @Test
    fun anEmptyConfigurationGroupIsNotACrossProjectTask() {
        val group = StudioTaskProjects(root("workspace/a"), emptyList())
        assertNull(StudioTaskProjects.fromJson(group.toJson()))
        val registry = StudioProjectRegistry(listOf(group))
        assertEquals(registry, StudioProjectRegistry.fromJson(registry.toJson()))
    }

    private fun root(path: String, name: String = "工程", time: Long = 1): StudioProjectRoot {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3A" + path.replace("/", "%2F")
        return StudioProjectRoot.newGrant(uri, name, uri, time)
    }
}
