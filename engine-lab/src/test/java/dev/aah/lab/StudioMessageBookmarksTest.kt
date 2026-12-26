package dev.aah.lab

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioMessageBookmarksTest {
    @get:Rule val root = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test", "model")
    private val store by lazy { StudioTaskStore(root.root.resolve("task.json")) }

    @Test fun bookmarkReferencesSeparateAuthorsAndRejectMalformedEntries() {
        val question = StudioBookmark("turn:1", true)
        val reply = question.copy(fromUser = false)
        assertNotEquals(question.encode(), reply.encode())
        assertEquals(question, StudioBookmark.decode(question.encode()))
        assertEquals(reply, StudioBookmark.decode(reply.encode()))
        assertNull(StudioBookmark.decode("a:"))
        assertNull(StudioBookmark.decode("unknown:turn"))
    }

    @Test fun repeatedTextResolvesByTurnAndRoleAcrossPages() = runBlocking {
        val first = store.save(StudioTaskRecord(scope, "相同的问题").complete("相同的回答", scope))
        var last = first
        repeat(18) {
            last = store.save(last.forNext("相同的问题", scope, false).complete("相同的回答", scope))
        }
        val question = StudioBookmark(first.changeId, true)
        val answer = StudioBookmark(first.changeId, false)
        val latest = StudioBookmark(last.changeId, false)
        val rows = store.bookmarkRows(scope, last.sessionId, last.changeId, setOf(answer, question, latest))
        assertEquals(listOf(latest, question, answer), rows.map { it.mark })
        assertTrue(rows.first().cursors.isEmpty())
        val path = rows.last().cursors
        assertEquals(2, path.size)
        var cursor: String? = null
        for (next in path) {
            assertEquals(next, store.conversationPage(scope, last.sessionId, last.changeId, cursor).before)
            cursor = next
        }
        assertTrue(store.conversationPage(scope, last.sessionId, last.changeId, cursor).turns.any {
            it.changeId == first.changeId
        })
        assertEquals("相同的问题", rows[1].excerpt)
        assertEquals("相同的回答", rows[2].excerpt)
    }

    @Test fun wrongSessionAndModelCannotReadMessageOrChangeSelection() = runBlocking {
        val one = store.save(StudioTaskRecord(scope, "私有内容").complete("原文", scope))
        val two = store.save(StudioTaskRecord(scope, "另一个对话").complete("其他", scope))
        val marks = setOf(StudioBookmark(one.changeId, true))
        assertNull(store.bookmarkRows(scope, two.sessionId, two.changeId, marks).single().excerpt)
        assertNull(store.bookmarkRows(scope.copy(model = "other"), one.sessionId, one.changeId, marks).single().excerpt)
        assertEquals(two, store.load())
    }

    @Test fun previewIsRedactedBoundedAndSurvivesConversationRename() = runBlocking {
        val row = store.save(StudioTaskRecord(scope, "问题").complete("sk-private123 " + "🎨".repeat(220), scope))
        store.updateConversation(scope, row.sessionId, title = "新名字")
        val marks = setOf(StudioBookmark(row.changeId, false))
        val excerpt = store.bookmarkRows(scope, row.sessionId, row.changeId, marks).single().excerpt!!
        assertTrue(excerpt.startsWith("[credential]"))
        assertTrue(excerpt.length <= 200)
        assertFalse(excerpt.last().isHighSurrogate())
    }

    @Test fun missingReplyRemainsRemovableWithoutCopyingOtherMessages() = runBlocking {
        val row = store.save(StudioTaskRecord(scope, "正在进行"))
        val marks = setOf(StudioBookmark(row.changeId, false), StudioBookmark("gone", true))
        val rows = store.bookmarkRows(scope, row.sessionId, row.changeId, marks)
        assertEquals(marks, rows.map { it.mark }.toSet())
        assertTrue(rows.all { it.excerpt == null })
    }
}
