package dev.aah.lab

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioConversationLedgerTest {
    @get:Rule val folders = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://fixture.invalid/responses", "fixture")
    private val active = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 1)

    @Test fun authenticTurnsAndLongWorkArePagedAfterColdOpenWithoutExpandingModelContext() {
        val file = File(folders.newFolder(), "studio-task.json")
        val store = StudioTaskStore(file)
        val giantReply = "a".repeat(220_000) + "end-of-exact-answer"
        fun reply(index: Int) = if (index == 1) giantReply else "assistant $index"
        var prior: StudioTaskRecord? = null
        val all = (1..4).map { index ->
            val next = nextStudioTurn(scope, "user $index", prior).copy(run = active)
            val execution = StudioTaskExecution(store, next)
            execution.start()
            val timeline = StudioTaskTimeline { row -> store.recordDisplayWork(execution.record, 1, row) }
            if (index == 3) {
                // Even a still-in-flight row may rotate out of the live preview.
                val earliest = timeline.begin("运行工程 JUnit", StudioTimelineState.RUNNING)
                for (step in 2..31) {
                    val id = timeline.begin("调用工具", StudioTimelineState.RUNNING)
                    assertTrue(timeline.finish(id, StudioTimelineState.PASSED, "private-raw-$step"))
                }
                assertTrue(timeline.state.value.rows.size <= 24)
                assertTrue(timeline.finish(earliest, StudioTimelineState.FAILED, "private-compiler-output", StudioJUnitCounts(5, 2)))
                timeline.begin("核验工程界面", StudioTimelineState.RUNNING)
            }
            val work = StudioPublicWorkAttempt.capture(1, timeline.state.value.rows, StudioPublicWorkState.PASSED)
            execution.complete(reply(index), scope, work = work)
            execution.record.also { prior = it }
        }
        val other = StudioTaskExecution(store, StudioTaskRecord(scope, "another session", run = active))
        other.start()
        other.complete("other answer", scope)

        val cold = StudioTaskStore(file)
        val session = all.first().sessionId
        assertEquals(listOf("user 3", "user 4"), cold.conversationPage(scope, session, limit = 2).turns.map { it.task })
        val first = cold.conversationPage(scope, session, excludeChangeId = all.last().changeId, limit = 2)
        assertEquals(listOf("user 2", "user 3"), first.turns.map { it.task })
        val next = cold.conversationPage(scope, session, excludeChangeId = all.last().changeId,
            before = requireNotNull(first.before), limit = 2)
        assertEquals(listOf("user 1"), next.turns.map { it.task })
        assertEquals(giantReply, next.turns.single().reply)
        assertNull(next.before)
        val fromSecond = cold.conversationPage(scope, session, excludeChangeId = all[1].changeId)
        assertEquals(listOf("user 1"), fromSecond.turns.map { it.task })
        assertNull(fromSecond.before)
        val fromFirst = cold.conversationPage(scope, session, excludeChangeId = all[0].changeId)
        assertTrue(fromFirst.turns.isEmpty())
        assertNull(fromFirst.before)
        assertEquals(listOf("user 3", "user 4"),
            cold.conversationPage(scope, session, excludeChangeId = "not yet saved", limit = 2).turns.map { it.task })

        // Compare with the unmodified model-context transformation, independent of display writes.
        // Existing compaction intentionally keeps a short tail; the full visible reply stays local.
        val originalModelContext = (1..4).fold(null as StudioTaskRecord?) { record, index ->
            nextStudioTurn(scope, "user $index", record).copy(run = active).complete(reply(index), scope)
        }!!.modelHistory()
        val modelContext = requireNotNull(cold.load(scope, session)).modelHistory()
        assertEquals(originalModelContext, modelContext)
        val modelText = modelContext.toString()
        assertTrue(modelText.contains("end-of-exact-answer"))
        assertFalse(modelText.contains(giantReply))
        assertFalse(modelText.contains("GENERIC_TOOL") || modelText.contains("publicWork") || modelText.contains("private-"))
        assertEquals(listOf("another session"),
            cold.conversationPage(scope, other.record.sessionId).turns.map { it.task })
        assertTrue(cold.conversationPage(scope.copy(model = "different"), session).turns.isEmpty())

        val change = all[2].changeId
        assertTrue(first.turns.last().hasWork)
        val newest = cold.publicWorkPage(scope, session, change, limit = 12)
        val middle = cold.publicWorkPage(scope, session, change, requireNotNull(newest.before), limit = 12)
        val oldest = cold.publicWorkPage(scope, session, change, requireNotNull(middle.before), limit = 12)
        assertNull(oldest.before)
        val steps = listOf(oldest, middle, newest).flatMap { it.attempts.single().steps }
        assertEquals((1L..32L).toList(), steps.map { it.id })
        assertEquals(StudioJUnitCounts(5, 2), steps.first().junit)
        assertEquals(StudioPublicWorkState.FAILED, steps.first().state)
        assertEquals(StudioPublicWorkState.UNCONFIRMED, steps.last().state)
        assertEquals(StudioPublicWorkKind.GENERIC_TOOL, steps[1].kind)
        assertTrue(cold.publicWorkPage(scope, other.record.sessionId, change).attempts.isEmpty())
        assertTrue(cold.publicWorkPage(scope.copy(model = "different"), session, change).attempts.isEmpty())
        assertFalse(File(file.parentFile, "studio-conversation-display-v1").walkTopDown().filter { it.isFile }
            .any { it.readText().contains("private-") })
    }

    @Test fun paginatesTrulySeparateAttemptsWithoutLeakingSameNumberRowIds() {
        val store = StudioTaskStore(File(folders.newFolder(), "studio-task.json"))
        val queued = active.copy(phase = RunPhase.QUEUED, attempt = 0)
        val run = StudioTaskExecution(store, StudioTaskRecord(scope, "retry fixture", run = queued))
        run.start()
        assertTrue(run.claim())
        val first = StudioTimelineEntry(1, "构建 APK", StudioTimelineState.RUNNING)
        store.recordDisplayWork(run.record, 1, first)
        run.checkpointWithPublicWork(StudioPublicWorkAttempt.capture(1, listOf(first), StudioPublicWorkState.BLOCKED)) {
            it.copy(phase = RunPhase.PAUSED)
        }
        run.checkpoint { it.copy(phase = RunPhase.QUEUED) }
        assertTrue(run.claim())
        val second = StudioTimelineEntry(1, "读取工程文件", StudioTimelineState.PASSED)
        store.recordDisplayWork(run.record, 2, second)
        run.complete("done", scope, work = StudioPublicWorkAttempt.capture(2, listOf(second), StudioPublicWorkState.PASSED))
        val record = run.record
        val newer = store.publicWorkPage(scope, record.sessionId, record.changeId, limit = 1)
        val older = store.publicWorkPage(scope, record.sessionId, record.changeId, requireNotNull(newer.before), limit = 1)
        assertEquals(2, newer.attempts.single().number)
        assertEquals(StudioPublicWorkKind.READ_FILE, newer.attempts.single().steps.single().kind)
        assertEquals(1, older.attempts.single().number)
        assertEquals(StudioPublicWorkKind.BUILD, older.attempts.single().steps.single().kind)
        assertNull(older.before)
    }

    @Test fun migratesArchivedAuthenticRepliesAndSafeRowsWithoutCopyingLogsOrInheritedReply() {
        val oldFile = File(folders.newFolder(), "studio-task.json")
        val old = StudioTaskStore(oldFile)
        val first = StudioTaskExecution(old, StudioTaskRecord(scope, "same question", run = active))
        first.start()
        val test = StudioTimelineEntry(1, "运行工程 JUnit", StudioTimelineState.PASSED,
            "raw legacy detail", StudioJUnitCounts(3, 0))
        first.checkpoint { it.note("private legacy log") }
        first.complete("first final", scope,
            work = StudioPublicWorkAttempt.capture(1, listOf(test), StudioPublicWorkState.PASSED))
        val next = StudioTaskExecution(old, first.record.forNext("same question", scope, false).copy(run = active))
        next.start()
        next.finish(StudioTaskStatus.CANCELLED, "private old reason")

        // Emulate upgrade: copy only old production task JSON and its archive, not the new side files.
        val coldDir = folders.newFolder()
        val coldFile = oldFile.copyTo(File(coldDir, oldFile.name))
        File(oldFile.parentFile, "task-history").copyRecursively(File(coldDir, "task-history"))
        val migrated = StudioTaskStore(coldFile)
        val session = first.record.sessionId
        val turns = migrated.conversationPage(scope, session).turns
        assertEquals(listOf(first.record.changeId, next.record.changeId), turns.map { it.changeId })
        assertEquals(listOf("first final", null), turns.map { it.reply })
        assertEquals(StudioJUnitCounts(3, 0),
            migrated.publicWorkPage(scope, session, first.record.changeId).attempts.single().steps.single().junit)
        assertFalse(File(coldDir, "studio-conversation-display-v1").walkTopDown().filter { it.isFile }
            .any { it.readText().contains("private") || it.readText().contains("raw legacy") })
        assertNotNull(StudioTaskStore(coldFile).conversationPage(scope, session).turns.first().reply)
    }

    @Test fun displayDirectoryFailureDoesNotChangeTheAuthoritativeTaskOrReplayTheModel() {
        val parent = folders.newFolder()
        val file = File(parent, "studio-task.json")
        File(parent, "studio-conversation-display-v1").writeText("not a directory")
        var signaled = 0
        val store = StudioTaskStore(file) { signaled++ }
        val task = StudioTaskExecution(store, StudioTaskRecord(scope, "complete anyway", run = active))
        task.start()
        task.complete("the real answer", scope)
        assertTrue(signaled > 0)
        val restored = requireNotNull(StudioTaskStore(file).load(scope, task.record.sessionId))
        assertEquals(StudioTaskStatus.COMPLETED, restored.status)
        assertEquals("the real answer", restored.reply())
    }

    @Test fun projectCreationMovesOnlyTheAuthorizedConversationPartition() {
        val store = StudioTaskStore(File(folders.newFolder(), "studio-task.json"))
        val oldScope = scope.copy(mode = TaskMode.NEW_PROJECT, target = "content://fixture/workspace")
        val newScope = scope.copy(mode = TaskMode.PROJECT, target = "content://fixture/project")
        val run = StudioTaskExecution(store, StudioTaskRecord(oldScope, "create fixture", run = active))
        run.start()
        store.recordDisplayWork(run.record, 1, StudioTimelineEntry(1, "准备工程目录", StudioTimelineState.PASSED))
        run.complete("created", newScope)
        val final = run.record
        assertTrue(store.conversationPage(oldScope, final.sessionId).turns.isEmpty())
        assertEquals("created", store.conversationPage(newScope, final.sessionId).turns.single().reply)
        assertEquals(StudioPublicWorkKind.PREPARE_PROJECT,
            store.publicWorkPage(newScope, final.sessionId, final.changeId).attempts.single().steps.single().kind)
    }
}
