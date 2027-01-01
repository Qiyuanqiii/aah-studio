package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioDeskBuildTest {
    private fun project(index: Int) = StudioProjectRoot.newGrant(
        "fixture:$index", "同名工程", "content://com.android.externalstorage.documents/tree/primary%3Afixture-$index", 20L,
    )
    private val a = project(1)
    private val b = project(2)
    private val scope = StudioTaskScope(TaskMode.PROJECT, a.uri, "", "")
    private val model = StudioRun(RunKind.MODEL, a.name, ApprovalMode.REQUEST)

    private fun across(id: String, time: Long, vararg facts: Pair<String, String?>) =
        StudioTaskRecord(scope, id, StudioTaskStatus.COMPLETED, changeId = id, updatedAtMillis = time,
            run = model.withFacts(*facts), projects = StudioTaskProjects(a, listOf(b)))

    @Test fun sameNameProjectsOnlyShowTheirOwnArchivedApks() {
        val secondary = across("secondary", 2, crossProjectFact(b.id, "apk") to "B")
        val both = across("both", 1, crossProjectFact(a.id, "apk") to "A", crossProjectFact(b.id, "apk") to "B")
        val tests = across("tests", 3, crossProjectFact(b.id, "tests") to "passed")
        val global = across("global", 4, "apk" to "unrelated")
        val records = listOf(both, global, tests, secondary)

        assertEquals(listOf(both), recentDeskBuilds(records, a.uri))
        assertEquals(listOf(secondary, both), recentDeskBuilds(records, b.uri))
        assertTrue(recentDeskBuilds(records, project(3).uri).isEmpty())
        assertTrue(recentDeskBuilds(records, null).isEmpty())
    }

    @Test fun newestThreeKeepTheirTaskIdsAcrossBuildKindsAndNewProjectTargets() {
        val local = StudioTaskRecord(scope, "build", StudioTaskStatus.FAILED, changeId = "failed", updatedAtMillis = 2,
            run = model.copy(kind = RunKind.BUILD))
        val single = StudioTaskRecord(scope, "apk", StudioTaskStatus.COMPLETED, changeId = "single", updatedAtMillis = 3,
            run = model.withFacts("apk" to "A"))
        val created = StudioTaskRecord(scope.copy(mode = TaskMode.NEW_PROJECT, target = "content://workspace"), "create",
            StudioTaskStatus.COMPLETED, changeId = "child", updatedAtMillis = 4,
            run = model.copy(child = a.uri).withFacts("apk" to "A"))
        val cross = across("multi", 5, crossProjectFact(a.id, "apk") to "A")
        val other = across("other", 6, crossProjectFact(b.id, "apk") to "B")

        assertEquals(listOf(single, local), recentDeskBuilds(listOf(local, single), a.uri))
        val records = listOf(local, other, single, cross, created)
        assertEquals(listOf("multi", "child", "single"), recentDeskBuilds(records, a.uri).map { it.changeId })
        assertEquals(listOf(other), recentDeskBuilds(records, b.uri))
        assertTrue(recentDeskBuilds(records, created.scope.target).isEmpty())
    }
}
