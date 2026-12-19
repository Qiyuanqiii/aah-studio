package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioProjectAccessTest {
    private val workspace = "content://com.android.externalstorage.documents/tree/primary%3Ateam"
    private val a = root("a")
    private val b = root("b")
    private val c = root("c")
    private val bThroughWorkspace = "$workspace/document/primary%3Ateam%2Fb"
    private val roster = StudioTaskProjects(a, listOf(b))
    private val active = StudioTaskRecord(
        StudioTaskScope(TaskMode.PROJECT, a.uri, "", ""), "编辑同名工程",
        projects = roster, run = StudioRun(RunKind.MODEL, "同名工程", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE),
    )

    @Test
    fun activeTaskReservesTheEntireFrozenRosterWhenTheUserSwitchesProjects() {
        assertTrue(studioProjectReserved(a.uri, active, emptyList()))
        assertTrue(studioProjectReserved(b.uri, active, emptyList()))
        assertTrue(studioProjectReserved(bThroughWorkspace, active, emptyList()))
        assertFalse(studioProjectReserved(c.uri, active, emptyList()))
        assertFalse(studioProjectReserved(null, active, emptyList()))
    }

    @Test
    fun openEditorRechecksQueuedAndActiveRecordsUntilTheLastWriterFinishes() {
        val queued = active.copy(changeId = "next", run = active.run!!.copy(phase = RunPhase.QUEUED))
        val finished = active.copy(status = StudioTaskStatus.COMPLETED)
        assertFalse(studioProjectReserved(b.uri, null, emptyList()))
        assertTrue(studioProjectReserved(b.uri, null, listOf(queued)))
        assertTrue(studioProjectReserved(b.uri, active, listOf(queued)))
        assertTrue(studioProjectReserved(b.uri, null, listOf(finished, queued)))
        assertFalse(studioProjectReserved(b.uri, null, listOf(finished)))
        assertFalse(studioProjectReserved(b.uri, null, listOf(queued.copy(status = StudioTaskStatus.CANCELLED))))
        assertFalse(studioProjectReserved(c.uri, active, listOf(queued)))
    }

    @Test
    fun cancellationOrApprovalDoesNotUnlockAnExecutionStillHeldByTheService() {
        val cancelled = active.copy(status = StudioTaskStatus.CANCELLED)
        val awaitingApproval = active.copy(run = active.run!!.copy(phase = RunPhase.WAITING))
        for (owner in listOf(cancelled, awaitingApproval)) {
            assertTrue(studioProjectReserved(b.uri, owner, listOf(owner)))
            assertFalse(studioProjectReserved(b.uri, null, listOf(owner)))
        }
    }

    @Test
    fun primaryOnlyAndLegacyTargetsReserveJustTheActualDirectory() {
        val single = active.copy(projects = null)
        assertTrue(studioProjectReserved(a.uri, single, emptyList()))
        assertFalse(studioProjectReserved(b.uri, single, emptyList()))
        val workspaceChild = single.copy(scope = single.scope.copy(target = bThroughWorkspace))
        assertTrue(studioProjectReserved(b.uri, workspaceChild, emptyList()))
        assertFalse(studioProjectReserved(c.uri, workspaceChild, emptyList()))
    }

    @Test
    fun oneTurnChoiceIsBoundToTheSelectedPrimaryAndLeavesTheNextRosterIntact() {
        assertEquals(StudioTurnProjects.ASK_PRIMARY, studioTurnProjects(a.uri, null, true, true))
        assertEquals(StudioTurnProjects.PRIMARY_ONLY, studioTurnProjects(a.uri, a.uri, true, true))
        assertEquals(StudioTurnProjects.PRIMARY_ONLY, studioTurnProjects(a.uri, a.uri, true, false))
        assertEquals(StudioTurnProjects.ASK_PRIMARY, studioTurnProjects(c.uri, a.uri, true, true))
        assertEquals(StudioTurnProjects.CURRENT, studioTurnProjects(a.uri, null, true, false))
        assertEquals(StudioTurnProjects.CURRENT, studioTurnProjects(a.uri, null, false, true))
        assertEquals(StudioTurnProjects.CURRENT, studioTurnProjects(null, a.uri, true, true))
    }

    @Test
    fun summaryUsesSeparateCurrentReceiptsForSameNameRootsInFrozenOrder() {
        val passed = ProjectTestReceipt("passed", 4, 0)
        val failed = ProjectTestReceipt("failed", 7, 2)
        val run = active.run!!.copy(attempt = 2, touchedProjectIds = setOf(b.id, a.id)).withFacts(
            crossProjectFact(b.id, "tests") to failed.durableJson(), crossProjectFact(b.id, "testAttempt") to "2",
            crossProjectFact(a.id, "tests") to passed.durableJson(), crossProjectFact(a.id, "testAttempt") to "2",
        )
        val rows = active.copy(run = run, status = StudioTaskStatus.COMPLETED).projectSummaryRows()
        assertEquals(listOf(
            StudioProjectSummaryRow("主工程 · ${a.studioTaskLabel()}", passed.headline, false),
            StudioProjectSummaryRow("次工程 · ${b.studioTaskLabel()}", failed.headline, true),
        ), rows)
        assertTrue(active.copy(projects = null).projectSummaryRows().isEmpty())
    }

    @Test
    fun summaryHidesOldOrInvalidResultsAndDistinguishesAnUntouchedProject() {
        val prior = ProjectTestReceipt("passed", 8, 0)
        val run = active.run!!.copy(attempt = 3, touchedProjectIds = setOf(a.id, b.id)).withFacts(
            crossProjectFact(a.id, "tests") to prior.durableJson(), crossProjectFact(a.id, "testAttempt") to "2",
            crossProjectFact(b.id, "tests") to "broken", crossProjectFact(b.id, "testAttempt") to "3",
        )
        val task = active.copy(run = run, projects = StudioTaskProjects(a, listOf(b, c)))
        val missing = "已操作 · 测试结果未确认"
        assertEquals(listOf(missing, missing, "未参与"), task.projectSummaryRows().map { it.detail })
        val queued = run.copy(phase = RunPhase.QUEUED, attempt = 2)
        assertEquals(missing, task.copy(run = queued).projectSummaryRows().first().detail)
        val noTests = ProjectTestReceipt("no_tests", 0, 0)
        val updated = run.withFacts(crossProjectFact(b.id, "tests") to noTests.durableJson())
        assertEquals(noTests.headline, task.copy(run = updated).projectSummaryRows()[1].detail)
    }

    private fun root(name: String): StudioProjectRoot {
        val uri = "$workspace%2F$name"
        return StudioProjectRoot.newGrant(uri, "同名工程", uri, 1L)
    }
}
