package dev.aah.lab

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioCrossProjectRecordTest {
    @get:Rule val temp = TemporaryFolder()
    private fun root(index: Int) = StudioProjectRoot.newGrant(
        "fixture:$index", "同名工程", "content://com.android.externalstorage.documents/tree/primary%3Afixture-$index", 20L,
    )
    private fun store() = StudioTaskStore(temp.root.resolve("sessions.json"))
    private fun scope(root: StudioProjectRoot) =
        StudioTaskScope(TaskMode.PROJECT, root.uri, "https://example.test/responses", "test-model")
    private fun run() = StudioRun(RunKind.MODEL, "同名工程", ApprovalMode.REQUEST)

    @Test fun sameNameProjectsRemainDistinctInBothWorkStoresAfterRestart() {
        val a = root(1)
        val b = root(2)
        val task = StudioTaskRecord(scope(a), "Test both", run = run().copy(attempt = 1, phase = RunPhase.ACTIVE),
            projects = StudioTaskProjects(a, listOf(b)))
        val storage = store()
        val execution = StudioTaskExecution(storage, task).apply { start() }
        val timeline = StudioTaskTimeline { storage.recordDisplayWork(execution.record, 1, it) }
        for (root in listOf(a, b)) {
            val id = timeline.begin("运行工程 JUnit", StudioTimelineState.RUNNING, root.id)
            timeline.finish(id, StudioTimelineState.PASSED, "private output", StudioJUnitCounts(1, 0))
        }
        val expected = listOf(a, b).map { it.id.takeLast(8) }
        val preview = StudioPublicWorkAttempt.capture(1, timeline.state.value.rows)
        val json = listOf(preview).publicWorkJson()
        assertEquals(expected, json.readPublicWork().single().steps.map { it.projectCode })
        for (privateValue in listOf(a.id, b.id, a.uri, b.uri, a.name, a.grantGeneration, "private output"))
            assertFalse(privateValue in json.toString())
        val restored = store().publicWorkPage(task.scope, task.sessionId, task.changeId)
        assertEquals(expected, restored.attempts.single().steps.map { it.projectCode })
        assertTrue(restored.attempts.single().steps.all { it.junit == StudioJUnitCounts(1, 0) })
    }

    @Test fun workRowsNeverUseAnUnvalidatedLabelOrAPathAsTheProjectCode() {
        val timeline = StudioTaskTimeline()
        timeline.begin("工具审批", StudioTimelineState.WAITING, "content://fixture/1234abcd")
        assertNull(timeline.state.value.rows.single().projectCode)
        val bad = StudioTimelineEntry(1, "查看 Git", StudioTimelineState.PASSED, projectCode = "name/unsafe")
        assertNull(bad.publicWorkStep()?.projectCode)
        val former = StudioPublicWorkAttempt.capture(1, listOf(bad))
        assertNull(listOf(former).publicWorkJson().readPublicWork().single().steps.single().projectCode)
    }

    @Test fun aFrozenTurnRetainsFiveRootIdentifiersAndCannotBeRebound() {
        val roots = (0..4).map(::root)
        val primary = roots.first()
        val roster = StudioTaskProjects(primary, roots.drop(1))
        val execution = StudioTaskExecution(store(), StudioTaskRecord(scope(primary), "Edit both", run = run(), projects = roster))
        execution.start()
        roots.forEach { target -> execution.checkpoint { it.crossProjectStep(target.id, "Read", dispatched = true) } }
        val restored = requireNotNull(store().load())
        assertEquals(roster, restored.projects)
        assertEquals(roots.map { it.id }.toSet(), restored.run!!.touchedProjectIds)
        assertFalse(restored.canRestart(restored.scope))
        assertThrows(IllegalStateException::class.java) {
            store().save(restored.copy(projects = roster.copy(secondary = listOf(root(9)))))
        }
        assertEquals(roster, store().load()?.projects)
    }

    @Test fun aGradleReceiptBindsTheExactRootAndGeneration() {
        val a = root(1)
        val b = root(2)
        val task = StudioTaskRecord(scope(a), "Test chosen root", run = run(), projects = StudioTaskProjects(a, listOf(b)))
        val execution = StudioTaskExecution(store(), task).apply { start() }
        execution.recordGradleJob("b-original", b.uri, b)
        val ref = execution.record.gradleJobs.single()
        assertTrue(ref.belongsTo(b))
        assertFalse(ref.belongsTo(a))
        assertFalse(ref.belongsTo(root(2)))
        assertThrows(IllegalStateException::class.java) { execution.recordGradleJob("b-rebound", a.uri, b) }
        assertThrows(IllegalStateException::class.java) { execution.recordGradleJob("no-root", b.uri) }
        assertEquals(listOf(ref), store().load()?.gradleJobs)
        assertTrue(execution.record.crossProjectJobIsCurrent(b, ref.jobId))
        execution.checkpoint { it.withFacts(crossProjectFact(b.id, "lastJobBeforeEdit") to ref.jobId) }
        assertFalse(execution.record.crossProjectJobIsCurrent(b, ref.jobId))
    }

    @Test fun retryKeepsTheOriginalDuplicateBoundaryButNotPastTestOrApkSuccess() {
        val a = root(1)
        val b = root(2)
        val roster = StudioTaskProjects(a, listOf(b))
        val args = buildJsonObject { put("operation", "test") }
        val key = crossProjectOperationId(b, "gradle_start_job", args, "3")
        val former = run().copy(attempt = 1, executed = mapOf(key to "submitted"))
            .withFacts(crossProjectFact(b.id, "revision") to "3", crossProjectFact(b.id, "lastJobBeforeEdit") to "job-2",
                crossProjectFact(b.id, "tests") to "old tests", crossProjectFact(b.id, "apk") to "old version")
        val task = StudioTaskRecord(scope(a), "Check project", status = StudioTaskStatus.FAILED, run = former, projects = roster)
        val retry = task.retryRecord()
        val state = requireNotNull(retry.run)
        assertEquals(roster, retry.projects)
        assertEquals("job-2", state.fact(crossProjectFact(b.id, "lastJobBeforeEdit")))
        assertNull(state.fact(crossProjectFact(b.id, "tests")))
        assertNull(state.fact(crossProjectFact(b.id, "apk")))
        assertTrue(crossProjectOperationId(b, "gradle_start_job", args, state.fact(crossProjectFact(b.id, "revision"))) in state.executed)
        assertFalse(crossProjectOperationId(a, "gradle_start_job", args, "3") in state.executed)
    }

    @Test fun onlyTestsClearsPastRootReceiptsAndBlocksFurtherWritesAcrossAllRoots() {
        val a = root(1)
        val b = root(2)
        val active = StudioTaskRecord(scope(a), "Write and test", run = run(), projects = StudioTaskProjects(a, listOf(b)))
        val execution = StudioTaskExecution(store(), active).apply { start() }
        assertTrue(execution.claim())
        execution.checkpoint { it.withFacts(crossProjectFact(a.id, "tests") to "old test", crossProjectFact(a.id, "testAttempt") to "1",
            crossProjectFact(b.id, "checkedGradle") to "1:stale-job") }
        assertEquals(StudioTestScopeResult.APPLIED, execution.requestTestsOnly(active.changeId, 1))
        assertNull(execution.record.run!!.currentCrossProjectTests(a.id))
        assertNull(execution.record.run!!.fact(crossProjectFact(b.id, "checkedGradle")))
        assertThrows(StudioTaskScopeChanged::class.java) {
            execution.enforceLiveToolScope("write_file", buildJsonObject { put("project_id", b.id) })
        }
        execution.enforceLiveToolScope("test_project", buildJsonObject { put("project_id", b.id) })
    }

    @Test fun aGradleSubmissionOrSkippedTestCannotCompleteTestsOnly() {
        val counts = mapOf("tests" to 3L, "failures" to 0L, "errors" to 0L, "skipped" to 0L)
        assertNotNull(checkedCrossProjectGradleTests("test", "succeeded", counts::get))
        for (state in listOf("awaiting_approval", "running", "failed", "cancelled", "interrupted"))
            assertNull(checkedCrossProjectGradleTests("test", state, counts::get))
        assertNull(checkedCrossProjectGradleTests("list", "succeeded", counts::get))
        assertNull(checkedCrossProjectGradleTests("test", "succeeded", (counts + ("skipped" to 3L))::get))
        assertNull(checkedCrossProjectGradleTests("test", "succeeded", (counts - "errors")::get))
    }

    @Test fun persistedMainProjectCannotDisagreeWithTheFrozenGrant() {
        val a = root(1)
        val b = root(2)
        val record = StudioTaskRecord(scope(a), "Check chosen root", run = run(), projects = StudioTaskProjects(a, listOf(b)))
        store().start(record)
        val saved = temp.root.resolve("sessions.json")
        val text = saved.readText()
        fun field(root: StudioProjectRoot) = JsonPrimitive("target").toString() + ":" + JsonPrimitive(root.uri).toString()
        assertTrue(field(a) in text)
        saved.writeText(text.replaceFirst(field(a), field(b)))
        assertThrows(IllegalArgumentException::class.java) { store().load() }
    }
}
