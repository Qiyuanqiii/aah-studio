package dev.aah.lab

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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

    @Test fun repeatedTextResolvesByTurnAndRoleWithOneCursorPathPerPage() = runBlocking {
        val first = store.save(StudioTaskRecord(scope, "相同的问题").complete("相同的回答", scope))
        var last = first
        repeat(18) {
            last = store.save(last.forNext("相同的问题", scope, false).complete("相同的回答", scope))
        }
        val question = StudioBookmark(first.changeId, true)
        val answer = StudioBookmark(first.changeId, false)
        val latest = StudioBookmark(last.changeId, false)
        fun page(before: String? = null) = store.conversationPage(scope, last.sessionId, last.changeId, before)
        val history = page()
        val middle = page(requireNotNull(history.before))
        val recent = StudioBookmark(history.turns.last().changeId, true)
        val newer = StudioBookmark(middle.turns.last().changeId, true)
        val older = StudioBookmark(middle.turns.first().changeId, false)
        val gone = StudioBookmark("gone", true)
        val rows = store.bookmarkRows(scope, last.sessionId, last.changeId,
            setOf(gone, answer, older, question, latest, recent, newer))
        assertEquals(listOf(latest, recent, newer, older, question, answer, gone), rows.map { it.mark })
        fun row(mark: StudioBookmark) = rows.single { it.mark == mark }
        assertTrue(row(latest).cursors.isEmpty())
        assertTrue(row(recent).cursors.isEmpty())
        assertEquals(listOf(history.before), row(newer).cursors)
        assertSame(row(newer).cursors, row(older).cursors)
        val path = row(question).cursors
        assertEquals(listOf(history.before, middle.before), path)
        assertSame(path, row(answer).cursors)
        assertTrue(page(path.last()).turns.any { it.changeId == first.changeId })
        assertEquals("相同的问题", row(question).excerpt)
        assertEquals("相同的回答", row(answer).excerpt)
        assertNull(row(gone).excerpt)
        assertTrue(row(gone).cursors.isEmpty())
    }

    @Test fun cancelledBookmarkScanDoesNotReturnMissingRows() = runBlocking {
        val last = store.save(StudioTaskRecord(scope, "latest").complete("reply", scope))
        launch {
            cancel()
            store.bookmarkRows(scope, last.sessionId, last.changeId, setOf(StudioBookmark("gone", true)))
            fail("Cancelled bookmark scan returned normally")
        }.join()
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
