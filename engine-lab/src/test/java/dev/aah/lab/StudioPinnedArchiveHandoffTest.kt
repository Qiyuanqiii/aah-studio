package dev.aah.lab

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioPinnedArchiveHandoffTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "", "local")
    private val run = StudioRun(RunKind.MODEL, "local", ApprovalMode.REQUEST)
    private fun reply(store: StudioTaskStore, draft: StudioTaskRecord, reply: String) =
        StudioTaskExecution(store, store.start(draft.copy(run = run))).apply {
            assertTrue(claim())
            complete(reply, scope)
        }.record

    @Test fun unpinDefersArchiveUntilANewTurnAndColdResumeUsesLatestHead() {
        val file = File(tmp.newFolder(), "tasks.json")
        fun reopen() = StudioTaskStore(file)
        val original = reply(reopen(), StudioTaskRecord(scope, "first"), "first reply")
        val newer = reply(reopen(), nextStudioTurn(scope, "second", original), "second reply")
        val id = newer.sessionId
        reopen().updateConversation(scope, id, pinned = true, title = "置顶")
        repeat(26) { reply(reopen(), StudioTaskRecord(scope, "independent $it"), "ok") }
        assertEquals(25, reopen().recent(scope).size)
        assertTrue(reopen().recent(scope).any { it.sessionId == id && it.pinned && it.task == "置顶" })
        val head = File(file.parentFile, "task-history/heads/${studioDigest(id)}")
        assertFalse(head.exists())
        reopen().updateConversation(scope, id, pinned = false, title = "取消置顶")
        assertFalse(head.exists())
        val row = reopen().recent(scope).single { it.sessionId == id }
        assertFalse(row.pinned)
        assertEquals("取消置顶", row.task)
        assertEquals(newer, reopen().load(scope, id))
        reply(reopen(), StudioTaskRecord(scope, "next eviction trigger"), "ok")
        assertNull(reopen().load(scope, id))
        assertTrue(head.isFile)
        assertEquals(newer, reopen().conversationFromTask(scope, id))
        assertNull(reopen().conversationFromTask(scope.copy(model = "other"), id))
        val stale = nextStudioTurn(scope, "from stale inspector", original).copy(run = run)
        assertThrows(IllegalStateException::class.java) { reopen().start(stale) }
        val continued = reply(reopen(), nextStudioTurn(scope, "third", newer), "third reply")
        assertEquals(continued, reopen().load(scope, id))
        val restored = reopen().recent(scope).single { it.sessionId == id }
        assertEquals("取消置顶", restored.task)
        assertEquals("first", restored.originalTitle)
        assertEquals(listOf(id), kotlinx.coroutines.runBlocking {
            reopen().searchConversations(scope, reopen().recent(scope), "取消置顶").rows
        }.map { it.sessionId })
        assertEquals(continued, reopen().conversationFromTask(scope, id))
        assertEquals(setOf(original.changeId, newer.changeId, continued.changeId),
            reopen().tasks().filter { it.sessionId == id }.map { it.changeId }.toSet())
        assertFalse(StudioQueueRestore(reopen().tasks()).pending.any { it.sessionId == id })
    }

    @Test fun metadataOnlySaveNeverRequiresAnArchiveHeadWriterForPinnedUpdates() {
        val file = File(tmp.newFolder(), "tasks.json")
        val store = StudioTaskStore(file)
        val root = reply(store, StudioTaskRecord(scope, "pin me"), "hello")
        val archive = File(file.parentFile, "task-history")
        assertTrue(archive.isDirectory || archive.mkdirs())
        val blocked = File(archive, "heads")
        blocked.writeText("simulate unavailable folder")
        store.updateConversation(scope, root.sessionId, true, "renamed")
        val reopened = StudioTaskStore(file)
        assertEquals(root, reopened.conversationFromTask(scope, root.sessionId))
        assertEquals("renamed", reopened.recent(scope).single().task)
        assertTrue(reopened.recent(scope).single().pinned)
        assertEquals("simulate unavailable folder", blocked.readText())
    }

    @Test fun clearingRestoredAliasReplacesOlderIndexedNameAndRespectsLegacyPlainHeads() {
        val file = File(tmp.newFolder(), "tasks.json")
        fun reopen() = StudioTaskStore(file)
        val record = reply(reopen(), StudioTaskRecord(scope, "original"), "answer1")
        val id = record.sessionId
        reopen().updateConversation(scope, id, title = "中文别名")
        fun evict() = repeat(25) { reply(reopen(), StudioTaskRecord(scope, "other $it"), "done") }
        evict()
        assertFalse(file.readText().contains("中文别名"))
        val restored = reply(reopen(), nextStudioTurn(scope, "continued", record), "answer2")
        assertEquals("中文别名", reopen().recent(scope).single { it.sessionId == id }.task)
        reopen().updateConversation(scope, id, title = "original")
        evict()
        val head = File(file.parentFile, "task-history/heads/${studioDigest(id)}")
        assertEquals(restored.changeId, head.readText()) // Previous versions' raw-ID head.
        val owner = requireNotNull(reopen().conversationFromTask(scope, id))
        val next = reply(reopen(), nextStudioTurn(scope, "continue original", owner), "answer3")
        val row = reopen().recent(scope).single { it.sessionId == id }
        assertEquals("original", row.task)
        assertEquals("original", row.originalTitle)
        assertEquals(next, reopen().load(scope, id))
        assertTrue(kotlinx.coroutines.runBlocking {
            reopen().searchConversations(scope, reopen().recent(scope), "中文别名").rows
        }.isEmpty())
    }
}
