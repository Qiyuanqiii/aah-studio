package dev.aah.lab

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GradleHistoryRetentionTest {
    @get:Rule val temp = TemporaryFolder()
    private val a = StudioProjectRoot.newGrant("A", "同名工程", "content://fixture/a", 20L)
    private val b = StudioProjectRoot.newGrant("B", "同名工程", "content://fixture/b", 20L)
    private val scope = StudioTaskScope(TaskMode.PROJECT, a.uri, "", "")
    private val files get() = temp.root.resolve("sessions.json")
    private val listed = GradleOutcomeStatus("list", emptyList(), "", "succeeded", "成功", null, "")
    private fun test(id: String, failed: Boolean = false) = GradleOutcomeStatus(
        "test", listOf(":core:test"), id, if (failed) "failed" else "succeeded",
        if (failed) "失败" else "成功", if (failed) "1 项失败" else "1 项测试", "",
    )
    private fun start(file: File = files, cross: Boolean = true): StudioTaskExecution {
        val record = StudioTaskRecord(scope, "运行测试", run = StudioRun(RunKind.MODEL, a.name, ApprovalMode.REQUEST),
            projects = if (cross) StudioTaskProjects(a, listOf(b)) else null)
        return StudioTaskExecution(StudioTaskStore(file), record).apply { start() }
    }
    private fun reopen(execution: StudioTaskExecution, file: File = files): StudioTaskRecord =
        requireNotNull(StudioTaskStore(file).load(scope, execution.record.sessionId))

    @Test fun discoveriesInSameOrDifferentRootDoNotEvictFailedTestAfterReload() = runBlocking {
        for (root in listOf(a, b)) {
            val file = temp.root.resolve(root.id + ".json")
            val ex = start(file)
            ex.recordGradleJob("failed", b.uri, b, "test")
            repeat(12) { ex.recordGradleJob("list-$it", root.uri, root, "list") }
            val row = reopen(ex, file)
            assertEquals(8, row.gradleJobs.size)
            assertEquals("test", row.gradleJobs.first().operation)
            assertEquals("list-11", row.gradleJobs.last().jobId)
            assertFalse(row.hasGradleHistoryGap(b))
            val hold = runCatching { row.crossProjectGradleOutcome(b,
                { if (it == "failed") test(it, true) else listed }, { it }) { _, _ -> }
            }.exceptionOrNull()
            assertTrue(hold is TaskHold && hold.phase == RunPhase.REVIEW)
            assertTrue(hold?.message.orEmpty().contains("失败"))
        }
    }

    @Test fun overflowOfActualTestsKeepsASeparateRootGapAndNeverLosesLastDispatchedId() = runBlocking {
        val ex = start()
        ex.recordGradleJob("first-b", b.uri, b, "test")
        repeat(7) { ex.recordGradleJob("test-a-$it", a.uri, a, "test") }
        ex.recordGradleJob("list-a", a.uri, a, "list")
        val row = reopen(ex)
        assertEquals(8, row.gradleJobs.size)
        assertEquals("list-a", row.gradleJobs.last().jobId)
        assertFalse(row.hasGradleHistoryGap(a))
        assertTrue(row.hasGradleHistoryGap(b))
        assertFalse(row.hasGradleHistoryGap(b.copy(grantGeneration = "old")))
        assertNotNull(row.crossProjectGradleOutcome(a,
            { if (it == "list-a") listed else test(it) }, { it }) { _, _ -> fail() })
        val hold = runCatching { row.crossProjectGradleOutcome(b, { _: String -> null as GradleOutcomeStatus? },
            { it }) { _, _ -> fail() } }.exceptionOrNull()
        assertTrue(hold is TaskHold && hold.message.orEmpty().contains("较早 Gradle 作业未能核验"))
        assertFalse(row.forNext("重新核验", scope, false).hasGradleHistoryGap(null))
    }

    @Test fun prioritizationDoesNotDropEditFenceBeforePreEditVerification() = runBlocking {
        val ex = start()
        ex.recordGradleJob("old-test", b.uri, b, "test")
        ex.recordGradleJob("boundary", b.uri, b, "list")
        ex.checkpoint { it.withFacts(crossProjectFact(b.id, "lastJobBeforeEdit") to "boundary") }
        repeat(8) { ex.recordGradleJob("fresh-$it", b.uri, b, "list") }
        val row = reopen(ex)
        assertTrue(row.gradleJobs.any { it.jobId == "boundary" })
        assertFalse(row.crossProjectJobIsCurrent(b, "old-test"))
        val actual = row.crossProjectGradleOutcome(b, { id ->
            assertTrue(id.startsWith("fresh-")); listed
        }, { it }) { _, _ -> fail() }
        assertEquals("已列出 Gradle 任务", actual)
    }

    @Test fun singleProjectOnlyConfirmedEditClearsUnverifiedSnapshot() = runBlocking {
        val ex = start(cross = false)
        val target = requireNotNull(scope.target)
        repeat(9) { ex.recordGradleJob("test-$it", target, operation = "test") }
        assertTrue(reopen(ex).hasGradleHistoryGap(null))
        ex.invalidateSourceEvidence(confirmed = false)
        assertTrue(reopen(ex).hasGradleHistoryGap(null))
        ex.invalidateSourceEvidence(confirmed = true)
        ex.recordGradleJob("retest", target, operation = "test")
        val restored = reopen(ex)
        assertFalse(restored.hasGradleHistoryGap(null))
        assertNotNull(restored.selectGradleOutcome(target) {
            assertEquals("retest", it)
            test(it)
        })
    }

    @Test fun fullLegacySuffixIsUnknownAndShortLegacySuffixStillWorks() = runBlocking {
        for (oldCount in listOf(2, 8)) {
            val file = temp.root.resolve("legacy-$oldCount.json")
            val ex = start(file, cross = false)
            repeat(oldCount) { ex.recordGradleJob("old-$it", scope.target!!) }
            file.writeText(file.readText().replace("\"gradleRetention\":1,", ""))
            val row = reopen(ex, file)
            assertEquals(oldCount == 8, row.hasGradleHistoryGap(null))
            assertTrue(row.gradleJobs.all { it.operation == null })
            val actual = runCatching { row.selectGradleOutcome(scope.target!!) { listed } }
            if (oldCount == 8) assertTrue(actual.exceptionOrNull() is TaskHold)
            else assertEquals("已列出 Gradle 任务", actual.getOrNull())
        }
    }

    @Test fun lateFailureOfADifferentSelectionRemainsActionableAfterResume() = runBlocking {
        val ex = start()
        ex.recordGradleJob("failed", b.uri, b, "test")
        ex.recordGradleJob("passed", b.uri, b, "test")
        ex.recordGradleJob("list", b.uri, b, "list")
        val dev = StudioDevelopment(ex)
        dev.facts(crossProjectFact(b.id, "testJob") to "passed")
        val row = reopen(ex)
        val statuses = mapOf("list" to listed, "passed" to test("B"), "failed" to test("A", true))
        val hold = runCatching {
            row.crossProjectGradleOutcome(b, statuses::get, { it }) { id, _ ->
                assertEquals("failed", id)
                dev.crossProjectResult(b, "gradle_job_status", true,
                    """{"job_id":"failed","state":"failed","message":"broken A"}""", finalGradleFailure = true)
            }
        }.exceptionOrNull()
        assertTrue(hold is TaskHold && "--tests A" in hold.message.orEmpty())
        val restored = StudioTaskExecution(StudioTaskStore(files), reopen(ex))
        val resumed = StudioDevelopment(restored)
        resumed.crossProjectResult(b, "gradle_job_status", true,
            """{"job_id":"passed","state":"succeeded","tests":1,"failures":0,"errors":0,"skipped":0}""")
        assertTrue("broken A" in resumed.crossProjectProblems(listOf(b)).toString())
        assertTrue(resumed.crossProjectProblems(listOf(a)).isEmpty())
        assertEquals("failed", restored.record.run!!.fact(crossProjectFact(b.id, "failedJob")))
    }
}
