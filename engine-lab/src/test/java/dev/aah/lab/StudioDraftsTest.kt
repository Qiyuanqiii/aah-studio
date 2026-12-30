package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioDraftsTest {
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test/v1", "demo")
    private val namespace = scope.draftNamespace()
    private val first = draftKey(namespace, "a")
    private val second = draftKey(namespace, "b")
    private val fresh = draftKey(namespace, null)
    private val saved = mutableMapOf<String, String>()
    private fun open() = StudioDrafts(saved::get, saved::containsKey) { key, value ->
        if (value == null) saved.remove(key) else saved[key] = value
    }

    @Test fun fragmentMetadataIsDraftLocalAndLegacyDraftsStillOpen() {
        val quote = StudioMessage("first second", false, sourceTurn = "turn-local").selectedQuote("second")
        val draft = StudioDraft("untouched", quote)
        assertEquals(draft, StudioDraft.decode(draft.encode()))
        assertEquals(StudioDraft("old", StudioMessage("body", true)),
            StudioDraft.decode("""{"text":"old","quote":"body","fromUser":true}"""))
        assertFalse("turn-local" in studioInstruction(draft.text, draft.quote))
        assertFalse("first" in studioInstruction(draft.text, draft.quote))
    }

    @Test fun isolatesConversationWorkspaceProviderAndAccount() {
        val otherScopes = listOf(scope.copy(mode = TaskMode.PROJECT, target = "a"),
            scope.copy(mode = TaskMode.PROJECT, target = "b"), scope.copy(mode = TaskMode.NEW_PROJECT, target = "b"),
            scope.copy(planProfile = "other"), scope.copy(endpoint = "different"), scope.copy(model = "other"), scope)
        assertEquals(otherScopes.size, otherScopes.map { draftKey(it.draftNamespace(), "a") }.distinct().size)
        assertEquals(first, draftKey(scope.copy().draftNamespace(), "a"))
        assertNotEquals(fresh, draftKey(namespace, "new"))
        assertFalse(first.contains(scope.endpoint))
    }

    @Test fun quickSwitchAndRestartPreserveLatestTextAndQuotation() {
        val drafts = open()
        val a = StudioDraft("  写一段\n  \"代码\" 🚀\n", StudioMessage("引用\n第二行", false))
        val b = StudioDraft(quote = StudioMessage("我的消息", true))
        drafts[first] = StudioDraft("旧输入")
        drafts[second] = b
        drafts[first] = a
        drafts[fresh] = StudioDraft("还没发送")
        assertTrue(saved.isEmpty())
        assertTrue(drafts.has(second))
        assertEquals(a, drafts[first])
        drafts.flush()
        val restored = open()
        assertEquals(a, restored[first])
        assertEquals(b, restored[second])
        assertEquals("还没发送", restored[fresh].text)
        assertTrue(restored.has(first))
    }

    @Test fun clearingOrSendingRemovesOnlyTargetAndCannotResurrectPendingEdit() {
        val drafts = open()
        drafts[first] = StudioDraft("发出前")
        drafts[second] = StudioDraft("保留")
        drafts.flush()
        drafts[first] = StudioDraft("最后一次修改")
        drafts[first] = StudioDraft()
        assertFalse(open().has(first))
        drafts.flush()
        assertEquals(StudioDraft(), open()[first])
        assertEquals("保留", open()[second].text)
    }

    @Test fun removingQuoteKeepsTextAndRemovingFinalCharacterDeletesEntry() {
        val drafts = open()
        drafts[first] = StudioDraft("问题", StudioMessage("引用", false))
        drafts[first] = drafts[first].copy(quote = null)
        drafts.flush()
        assertEquals(StudioDraft("问题"), open()[first])
        drafts[first] = drafts[first].copy(text = "")
        assertTrue(saved.isEmpty())
    }

    @Test fun brokenEntryDoesNotBlockOtherConversations() {
        saved[first] = "{"
        saved[second] = StudioDraft("完好").encode()
        assertEquals(StudioDraft(), open()[first])
        assertEquals("完好", open()[second].text)
    }

    private val sessions = listOf("a", "b").map {
        StudioTaskSummary(it, "对话 $it", StudioTaskStatus.COMPLETED, 1L)
    }

    @Test fun draftBoxIncludesPendingAndNewButOnlyForResumableSessionsInScope() {
        val drafts = open()
        drafts[first] = StudioDraft("旧内容")
        drafts[draftKey(namespace, "expired")] = StudioDraft("已过期")
        drafts[draftKey(scope.copy(model = "other").draftNamespace(), "b")] = StudioDraft("另一模型")
        drafts.flush()
        drafts[first] = StudioDraft("尚未落盘")
        drafts[fresh] = StudioDraft("新问题")
        val rows = drafts.entriesFor(namespace, sessions)
        assertEquals(listOf(null, "a"), rows.map { it.sessionId })
        assertEquals(listOf("新问题", "尚未落盘"), rows.map { it.text })
    }

    @Test fun draftBoxSearchesRenamedTitlesBodiesAndQuoteOnlyDrafts() {
        val drafts = open()
        drafts[first] = StudioDraft("修复 Gradle 报错")
        drafts[second] = StudioDraft(quote = StudioMessage("Build failed", false))
        drafts.flush()
        val rows = open().entriesFor(namespace, sessions)
        assertEquals(first, rows.single { it.matches("对话 A") }.key)
        assertEquals(first, rows.single { it.matches("gradle") }.key)
        assertEquals(second, rows.single { it.matches("FAILED") }.key)
        assertFalse(rows.any { it.matches("缺失") })
    }

    @Test fun draftBoxRedactsPreviewWithoutChangingOriginal() {
        val drafts = open()
        val raw = StudioDraft("Bearer bodyKey", StudioMessage("sk-quoteKey", true))
        drafts[first] = raw
        val row = drafts.entriesFor(namespace, sessions).single()
        assertFalse(row.matches("Key"))
        assertEquals(raw, drafts[first])
    }

    @Test fun draftUndoPersistsAndNeverReplacesNewerInput() {
        val drafts = open()
        val previous = StudioDraft("旧草稿", StudioMessage("引用", false))
        drafts[first] = previous
        drafts[first] = StudioDraft()
        assertTrue(drafts.entriesFor(namespace, sessions).isEmpty())
        assertTrue(drafts.restoreIfEmpty(first, previous))
        assertEquals(previous, open()[first])
        drafts[first] = StudioDraft("新输入")
        assertFalse(drafts.restoreIfEmpty(first, previous))
        assertEquals("新输入", drafts[first].text)
    }

    @Test fun longPreviewShowsMatchWithoutSplittingEmoji() {
        val source = "🚀".repeat(25) + " 找到这里 " + "🚀".repeat(60)
        val snippet = conversationSnippet(source, source.indexOf("找到"), 2)
        assertTrue(snippet.startsWith("…") && snippet.endsWith("…") && "找到" in snippet)
        assertEquals(snippet, snippet.encodeToByteArray(throwOnInvalidSequence = true).decodeToString())
    }
}
