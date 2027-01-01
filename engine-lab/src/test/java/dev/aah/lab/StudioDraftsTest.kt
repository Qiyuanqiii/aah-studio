package dev.aah.lab

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioDraftsTest {
    @get:Rule val temp = TemporaryFolder()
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

    @Test fun textAndQuoteOnlyDraftsStillOpenBeyondTheRecentSessionLimit() = runBlocking {
        val file = temp.root.resolve("tasks.json")
        val store = StudioTaskStore(file)
        fun save(title: String) = store.save(StudioTaskRecord(scope, title).complete("reply", scope))
        val pinned = save("Pinned")
        store.updateConversation(scope, pinned.sessionId, pinned = true)
        val old = save("First turn")
        val latest = store.save(old.forNext("Correction", scope, false).complete("corrected", scope))
        store.updateConversation(scope, latest.sessionId, title = "Renamed")
        val quoted = save("Quoted")
        val quote = StudioMessage("reply", false, sourceTurn = quoted.changeId)
        open().apply {
            this[draftKey(namespace, pinned.sessionId)] = StudioDraft("pinned draft")
            this[draftKey(namespace, latest.sessionId)] = StudioDraft("unsent")
            this[draftKey(namespace, quoted.sessionId)] = StudioDraft(quote = quote)
            flush()
        }

        repeat(22) { save("Other $it") }
        for (newer in 23..25) { // The quoted session is the first one newer than the text draft.
            if (newer > 23) save("Another $newer")
            val reopened = StudioTaskStore(file)
            val recent = reopened.recent(scope)
            assertEquals(newer < 24, recent.any { it.sessionId == latest.sessionId })
            assertEquals(newer < 25, recent.any { it.sessionId == quoted.sessionId })
            val drafts = open()
            val available = drafts.draftSessions(scope, recent, reopened.tasks()) { reopened.draftSummary(scope, it) }
            assertEquals(recent, available.take(recent.size))
            val rows = drafts.entriesFor(namespace, available)
            assertEquals(3, rows.size)
            assertEquals(pinned.sessionId, rows.first().sessionId)
            val text = rows.single { it.text == "unsent" }
            assertEquals("Renamed", text.title)
            assertEquals(latest, reopened.conversationFromTask(scope, requireNotNull(text.sessionId)))
            assertNull(reopened.draftSummary(scope.copy(model = "other"), latest.sessionId))
            val reply = rows.single { it.quote == quote }
            assertEquals("", reply.text)
            assertEquals(quoted, reopened.conversationFromTask(scope, requireNotNull(reply.sessionId)))
            assertEquals(recent, reopened.recent(scope))
        }
    }


    @Test fun unreadableArchiveMetadataOffersRetryButMissingOwnersAreNotErrors() = runBlocking {
        val store = StudioTaskStore(temp.root.resolve("tasks.json"))
        fun save(title: String) = store.save(StudioTaskRecord(scope, title).complete("reply", scope))
        val good = save("Readable")
        val earlier = save("Earlier turn")
        val bad = store.save(earlier.forNext("Temporarily unreadable", scope, false).complete("reply", scope))
        repeat(25) { save("Newer $it") }
        val noOwner = StudioTaskRecord(scope, "No owner", sessionId = "missing")
        val records = listOf(good, bad, noOwner)
        for (record in records) saved[draftKey(namespace, record.sessionId)] = StudioDraft("draft").encode()
        val recent = store.recent(scope)
        assertTrue(recent.none { it.sessionId in records.map { record -> record.sessionId } })
        val drafts = open()
        // The earlier archived turn keeps this session discoverable even if its indexed entry is damaged.
        suspend fun load() = drafts.loadDraftBox(scope, recent, store.tasks() + noOwner) { store.draftSummary(scope, it) }
        val healthy = setOf(good.sessionId, bad.sessionId)
        val storedDrafts = saved.toMap()
        suspend fun assertReadable() {
            val snapshot = load()
            assertEquals(healthy, snapshot.entries.map { it.sessionId }.toSet())
            assertNull(snapshot.readFailure)
        }
        suspend fun assertPartial() {
            assertNull(store.conversationFromTask(scope, bad.sessionId)) // Other history callers stay best effort.
            val snapshot = load()
            assertEquals(listOf(good.sessionId), snapshot.entries.map { it.sessionId })
            assertTrue(snapshot.readFailure is java.io.IOException)
            assertNull(snapshot.readFailure?.message)
            assertEquals(storedDrafts, saved)
        }
        assertReadable()

        val archive = temp.root.resolve("task-history")
        val head = archive.resolve("heads").resolve(studioDigest(bad.sessionId))
        val original = head.readBytes()
        head.writeText("{")
        assertPartial()
        assertEquals("{", head.readText())
        head.writeText("missing-synthetic-entry")
        val missing = load()
        assertEquals(listOf(good.sessionId), missing.entries.map { it.sessionId })
        assertNull(missing.readFailure)
        head.writeBytes(original)
        assertReadable()

        val entry = archive.resolve("${studioDigest(bad.changeId)}.json")
        for (file in listOf(head, entry)) {
            val bytes = file.readBytes()
            assertTrue(file.delete())
            assertTrue(file.mkdir())
            assertPartial()
            assertTrue(file.isDirectory) // Reading the inbox must not replace or remove it.
            assertTrue(file.delete())
            file.writeBytes(bytes)
            assertReadable()
        }
    }

    @Test fun draftCandidatesAreScopedDeduplicatedAndCheckedBeforeListing() = runBlocking {
        saved[draftKey(namespace, "broken")] = "{"
        saved[draftKey(namespace, "empty")] = StudioDraft().encode()
        val drafts = open()
        for (id in listOf("a", "b", "gone", "foreign")) drafts[draftKey(namespace, id)] = StudioDraft(id)
        val recent = listOf(sessions.first().copy(pinned = true))
        val ids = listOf("a", "b", "b", "gone", "absent", "broken", "empty")
        val records = ids.map { StudioTaskRecord(scope, it, sessionId = it) } +
            StudioTaskRecord(scope.copy(model = "other"), "Other model", sessionId = "foreign")
        val checked = mutableListOf<String>()
        val available = drafts.draftSessions(scope, recent, records) { id ->
            checked += id
            if (id == "gone") null else sessions.last().copy(sessionId = id)
        }
        assertEquals(listOf("b", "gone"), checked.sorted())
        assertEquals(recent + sessions.last(), available)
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
