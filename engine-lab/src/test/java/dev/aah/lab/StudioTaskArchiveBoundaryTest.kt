package dev.aah.lab

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioTaskArchiveBoundaryTest {
    @get:Rule val files = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "", "local")
    private val run = StudioRun(RunKind.MODEL, "local", ApprovalMode.REQUEST)

    private fun start(store: StudioTaskStore, title: String, origin: StudioTaskScope = scope): StudioTaskExecution =
        StudioTaskExecution(store, store.start(StudioTaskRecord(origin, title, run = run)))

    @Test fun coldTaskCenterKeepsExactlyOneTerminalTurnAcrossTheRecentWindowBoundary() {
        for (later in 23..25) {
            val file = File(files.newFolder("sessions-$later"), "tasks.json")
            val store = StudioTaskStore(file)
            val task = start(store, "old active task")
            assertTrue(task.claim())
            val newer = MutableList(later - 1) { start(store, "queued $it").record }
            task.complete("saved reply", scope)
            // The current store evicts on admission, never on the terminal checkpoint.
            newer += start(store, "newest").record
            val reopened = StudioTaskStore(file)
            assertEquals("saved reply", reopened.conversationReply(scope, task.record.sessionId, task.record.changeId))
            val cold = StudioQueueRestore(reopened.tasks())
            assertEquals(newer.map { it.changeId }.toSet(), cold.pending.map { it.changeId }.toSet())
            assertEquals("newer sessions: $later", listOf(task.record),
                cold.merge(cold.pending).filter { it.changeId == task.record.changeId })
            assertEquals(newer.last().sessionId, reopened.load()?.sessionId)
            assertEquals(maxOf(24, later), reopened.recent(scope).size)
            assertEquals(later < 24, reopened.load(scope, task.record.sessionId) != null)
            assertEquals(task.record, reopened.conversationFromTask(scope, task.record.sessionId))
        }
    }

    @Test fun evictedTerminalTurnsKeepTheirFinalStateWithoutReplayingOrLeakingTheMovedScope() {
        val file = File(files.root, "tasks.json")
        val store = StudioTaskStore(file)
        val workspace = scope.copy(mode = TaskMode.NEW_PROJECT, target = "content://work")
        val project = scope.copy(mode = TaskMode.PROJECT, target = "content://work/new")
        val creation = start(store, "new counter", workspace)
        val stopped = listOf(StudioTaskStatus.FAILED, StudioTaskStatus.INTERRUPTED, StudioTaskStatus.CANCELLED)
            .map { it to start(store, "check $it") }
        (listOf(creation) + stopped.map { it.second }).forEach { assertTrue(it.claim()) }
        repeat(24) { start(store, "queued $it") }
        creation.complete("new project ready", project)
        stopped.forEach { (status, owner) -> owner.finish(status, "reason for $status") }
        start(store, "eviction trigger")

        val reopened = StudioTaskStore(file)
        val snapshot = StudioQueueRestore(reopened.tasks())
        val ended = listOf(creation.record) + stopped.map { it.second.record }
        assertEquals(ended.toSet(), snapshot.merge(emptyList()).toSet())
        assertTrue(snapshot.pending.none { pending -> ended.any { it.changeId == pending.changeId } })
        for (record in ended) {
            assertNull(reopened.load(record.scope, record.sessionId))
            assertEquals(record, reopened.conversationFromTask(record.scope, record.sessionId))
        }
        assertNull(reopened.conversationFromTask(workspace, creation.record.sessionId))
        assertNull(reopened.conversationReply(workspace, creation.record.sessionId, creation.record.changeId))
        assertEquals("new project ready", reopened.conversationReply(project, creation.record.sessionId, creation.record.changeId))
    }

    @Test fun failedEvictionKeepsTheCompletedOwnerAndDoesNotAdmitTheNextTask() {
        val file = File(files.root, "tasks.json")
        val store = StudioTaskStore(file)
        val old = start(store, "benchmark")
        assertTrue(old.claim())
        repeat(24) { start(store, "new $it") }
        old.complete("done", scope)
        val next = StudioTaskRecord(scope, "next", run = run)
        val obstacle = File(files.root, "task-history")
        assertTrue(obstacle.createNewFile())
        assertThrows(IllegalStateException::class.java) { store.start(next) }
        assertEquals(old.record, StudioTaskStore(file).load(scope, old.record.sessionId))
        assertNull(store.load(scope, next.sessionId))
        assertEquals("done", store.conversationReply(scope, old.record.sessionId, old.record.changeId))
        assertTrue(obstacle.delete())
        store.start(next)
        assertNull(store.load(scope, old.record.sessionId))
        assertEquals(old.record, StudioTaskStore(file).tasks().single { it.changeId == old.record.changeId })
    }
}
