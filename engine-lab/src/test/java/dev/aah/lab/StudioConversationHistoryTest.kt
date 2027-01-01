package dev.aah.lab

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioConversationHistoryTest {
    @get:Rule val root = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test/responses", "model")
    private fun store() = StudioTaskStore(root.root.resolve("studio-task.json"))

    private fun add(title: String, reply: String = "ok") =
        store().save(StudioTaskRecord(scope, title).complete(reply, scope))

    private fun displayTurn(changeId: String) = root.root.resolve("studio-conversation-display-v1")
        .walkTopDown().single { it.name == "${studioDigest(changeId)}.json" }

    @Test fun preferencesSurviveReopenAndLaterTurnsWithoutEditingMessagesOrChangingSelection() {
        val original = add("first request")
        val current = add("second request")
        val id = original.sessionId
        store().updateConversation(scope, id, pinned = true, title = "  新标题  ")
        assertEquals(current, store().load())
        assertEquals(original, store().load(scope, id))
        assertEquals(original.updatedAtMillis, store().recent(scope).first().updatedAtMillis)
        store().save(original.forNext("another request", scope, false).complete("reply", scope))
        val row = store().recent(scope).first()
        assertEquals("新标题", row.task)
        assertEquals("first request", row.originalTitle)
        assertTrue(row.pinned)
        store().updateConversation(scope, id, pinned = false, title = row.originalTitle)
        assertFalse(store().recent(scope).first().pinned)
        assertEquals("first request", store().recent(scope).first().task)
    }

    @Test fun tabbedQuestionCanRestoreItsOriginalTitleWithoutChangingTheText() {
        val question = "\n  Gradle\tbuild  \nkeep\tthis line"
        val id = add(question).sessionId
        val renamed = store().updateConversation(scope, id, title = "新标题").single()
        assertEquals("新标题", renamed.task)
        store().updateConversation(scope, id, title = renamed.originalTitle)
        assertEquals("Gradle build", store().recent(scope).single().task)
        assertEquals(question, store().load(scope, id)?.task)
    }

    @Test fun controlOnlyOriginalTitleIsNeutralAndRestorableAfterReopening() {
        assertEquals("…", StudioTaskRecord(scope, " \n\t ").sessionTitle)
        val question = "\u0001\t\n \u007f"
        val id = add(question).sessionId
        val renamed = store().updateConversation(scope, id, title = "新对话").single()
        assertEquals("新对话", renamed.task)
        assertEquals("…", renamed.originalTitle)
        store().updateConversation(scope, id, title = renamed.originalTitle)
        val reopened = store().recent(scope).single()
        assertEquals("…", reopened.task)
        assertEquals("…", reopened.originalTitle)
        assertEquals(question, store().load(scope, id)?.task)
    }

    @Test fun literalTitlesAreNotTreatedAsPlaceholders() {
        val id = add("新对话").sessionId
        val renamed = store().updateConversation(scope, id, title = "…").single()
        assertEquals("…", renamed.task)
        assertEquals("新对话", renamed.originalTitle)
        store().updateConversation(scope, id, title = renamed.originalTitle)
        assertEquals("新对话", store().recent(scope).single().task)
    }

    @Test fun originalTitleCountsCodePointsAndTrimsWhitespaceAtTheLimit() {
        val prefix = "a".repeat(119)
        assertEquals(prefix + "🧪", StudioTaskRecord(scope, prefix + "🧪b").sessionTitle)
        assertEquals(prefix, StudioTaskRecord(scope, prefix + " b").sessionTitle)
    }

    @Test fun legacyTitleIsRestoredFromTheFirstTurnAfterReopening() {
        val oldTitle = "first\tquestion"
        val first = add(oldTitle, "answer")
        val next = first.forNext("follow-up", scope, false).copy(sessionTitle = oldTitle)
        store().save(next.complete("reply", scope))
        store().updateConversation(scope, first.sessionId, title = "renamed")
        val row = store().recent(scope).single()
        assertEquals("first question", row.originalTitle)
        store().updateConversation(scope, row.sessionId, title = row.originalTitle)
        assertEquals("first question", store().recent(scope).single().task)
        val turns = store().conversationPage(scope, row.sessionId).turns
        assertEquals(listOf(oldTitle to "answer", "follow-up" to "reply"), turns.map { it.task to it.reply })
    }

    @Test fun refusesWrongScopeAndInvalidNames() {
        val id = add("private").sessionId
        for (other in listOf(scope.copy(model = "other"), scope.copy(target = "other"), scope.copy(planProfile = "other"))) {
            assertThrows(IllegalStateException::class.java) { store().updateConversation(other, id, true) }
            assertTrue(store().recent(other).isEmpty())
        }
        for (invalid in listOf(" ", "a\nb", "a\tb", "😄".repeat(121))) {
            assertThrows(IllegalArgumentException::class.java) { store().updateConversation(scope, id, title = invalid) }
        }
        store().updateConversation(scope, id, title = "😄".repeat(120))
        assertEquals("😄".repeat(120), store().recent(scope).single().task)
        store().updateConversation(scope, id, title = "标题 sk-example123")
        assertFalse(store().recent(scope).single().task.contains("sk-example123"))
    }

    @Test fun pinnedConversationStaysAccessibleOutsideRecentWindow() {
        val original = add("keep")
        store().updateConversation(scope, original.sessionId, true)
        repeat(26) { add("task $it") }
        val rows = store().recent(scope)
        assertEquals(25, rows.size)
        assertEquals(original.sessionId, rows.first().sessionId)
        assertEquals(original, store().select(scope, original.sessionId))
        store().updateConversation(scope, original.sessionId, false)
        add("next")
        assertEquals(24, store().recent(scope).size)
        assertNotNull(store().load(scope, original.sessionId))
        assertEquals(28, store().tasks().size)
    }

    @Test fun searchesDisplayHistoryAcrossPagesAndRetainsOriginalTitle() = runBlocking {
        val db = store()
        var first = add("first title", "the oldest Gradle reply")
        repeat(10) { i ->
            first = db.save(first.forNext("turn $i", scope, false).complete("response $i", scope))
        }
        add("other")
        val rows = db.updateConversation(scope, first.sessionId, title = "新名称")
        assertEquals(rows, db.searchConversations(scope, rows, "   ").rows)
        assertEquals("新名称", db.searchConversations(scope, rows, " FIRST ").rows.single().task)
        assertEquals("新名称", db.searchConversations(scope, rows, "名称").rows.single().task)
        assertEquals("the oldest Gradle reply", db.searchConversations(scope, rows, "gradle").rows.single().match)
        assertEquals("turn 7", db.searchConversations(scope, rows, "turn 7").rows.single().match)
        assertTrue(db.searchConversations(scope, rows, "missing").rows.isEmpty())
    }

    @Test fun unreadableOlderTurnKeepsOtherMatchesInOrderAndRetryReadsTheRepairedPage() = runBlocking {
        val db = store()
        val first = add("long conversation", "needle hidden")
        var latest = first
        repeat(17) { i ->
            latest = db.save(latest.forNext("turn $i", scope, false).complete("reply $i", scope))
        }
        repeat(3) { add("other $it", "needle") }
        val sessions = db.recent(scope)
        assertEquals(4, sessions.size)
        val affected = sessions.single { it.sessionId == first.sessionId }
        val file = displayTurn(first.changeId)
        val original = file.readBytes()
        file.writeText("{")
        // The second turn is still readable on the same page as the damaged first turn.
        val visible = StudioConversationSearchResult(listOf(affected.copy(match = "reply 0")), incomplete = false)
        assertEquals(visible, db.searchConversations(scope, sessions, "reply 0"))
        for (offset in sessions.indices) {
            val order = sessions.drop(offset) + sessions.take(offset)
            val result = db.searchConversations(scope, order, "needle")
            assertTrue(result.incomplete)
            assertEquals(order.filterNot { it == affected }.map { it.copy(match = "needle") }, result.rows)
        }

        assertTrue(file.delete())
        val missing = db.searchConversations(scope, sessions, "needle hidden")
        assertTrue(missing.incomplete)
        assertTrue(missing.rows.isEmpty())
        assertEquals(visible, db.searchConversations(scope, sessions, "reply 0"))

        file.writeBytes(original)
        val retry = db.searchConversations(scope, sessions, "needle hidden")
        assertFalse(retry.incomplete)
        assertEquals(listOf(affected.copy(match = "needle hidden")), retry.rows)
    }

    @Test fun missingIndexedNewestTurnStaysPartialUntilItCanBeReadAgain() = runBlocking {
        val db = store()
        val first = add("topic", "ordinary first reply")
        val latest = db.save(first.forNext("second turn", scope, false).complete("violet comet", scope))
        val other = add("another topic", "violet violet")
        val file = displayTurn(latest.changeId)
        val headFile = file.parentFile!!.resolve("head.json")
        val savedHead = headFile.readBytes()
        val savedTurn = file.readBytes()
        assertTrue(file.delete())

        repeat(2) {
            val sessions = db.recent(scope)
            val result = db.searchConversations(scope, sessions, "violet")
            assertTrue("Missing newest turn must not yield complete search results", result.incomplete)
            assertEquals(listOf(other.sessionId), result.rows.map { it.sessionId })
            assertArrayEquals("Searching must not move the head to an older turn", savedHead, headFile.readBytes())
        }
        file.writeBytes(savedTurn)
        val reopened = store()
        val sessions = reopened.recent(scope)
        val retry = reopened.searchConversations(scope, sessions, "violet")
        assertFalse(retry.incomplete)
        assertEquals(sessions.map { it.sessionId }, retry.rows.map { it.sessionId })
        assertEquals("violet comet", retry.rows.single { it.sessionId == latest.sessionId }.match)
    }

    @Test fun partialWarningSurvivesAnEarlierActionErrorAndClearsOnSuccessfulRetry() {
        val complete = StudioConversationSearchResult(emptyList())
        val partial = complete.copy(incomplete = true)
        assertEquals("Partial\nAction failed", conversationHistoryNotice("Action failed", partial, "Partial"))
        assertEquals("Partial", conversationHistoryNotice("", partial, "Partial"))
        assertEquals("Action failed", conversationHistoryNotice("Action failed", complete, "Partial"))
        assertEquals("Action failed", conversationHistoryNotice("Action failed", null, "Partial"))
        assertNull(conversationHistoryNotice("", complete, "Partial"))
    }

    @Test fun brokenFirstPageKeepsNewerMatchesButDoesNotSearchPastTheGap() = runBlocking {
        val db = store()
        val first = add("session", "before the gap")
        val middle = db.save(first.forNext("middle", scope, false).complete("reply", scope))
        db.save(middle.forNext("latest", scope, false).complete("after the gap", scope))
        val sessions = db.recent(scope)
        displayTurn(middle.changeId).writeText("{")
        assertEquals(StudioConversationSearchResult(listOf(sessions.single().copy(match = "after the gap"))),
            db.searchConversations(scope, sessions, "after the gap"))
        assertEquals(StudioConversationSearchResult(emptyList(), incomplete = true),
            db.searchConversations(scope, sessions, "before the gap"))
    }

    @Test fun longQueryPreservesEarlyReturnsTitleOrderAndShortBodyMisses() = runBlocking {
        val db = store()
        add("short", "body")
        val row = db.recent(scope).single()
        val term = "a".repeat(16_384) + "Z"
        val displayHit = row.copy(task = term)
        val originalHit = row.copy(originalTitle = term.lowercase())
        assertTrue(db.searchConversations(scope, emptyList(), term).rows.isEmpty())
        assertEquals(listOf(displayHit, originalHit.copy(match = originalHit.originalTitle)),
            db.searchConversations(scope, listOf(displayHit, originalHit, row), term).rows)
        var returned = false
        launch {
            cancel()
            db.searchConversations(scope, emptyList(), term)
            returned = true
        }.join()
        assertFalse("Pre-cancelled search returned normally", returned)
    }

    @Test fun reopenedSearchKeepsPrivateContextAndOtherProjectsOutOfResults() = runBlocking {
        val a = scope.copy(mode = TaskMode.PROJECT, target = "content://test/tree/first")
        val b = a.copy(target = "content://test/tree/second")
        val first = StudioTaskRecord(a, "shared title", memory = StudioConversationMemory(
            summary = "internal-only", pending = listOf("model-only")
        )).complete("first-visible", a)
        store().save(first)
        store().updateConversation(a, first.sessionId, pinned = true, title = "pinned-A")
        val second = store().save(StudioTaskRecord(b, "shared title").complete("second-visible", b))

        val reopened = store()
        val rows = reopened.recent(a)
        assertEquals(first.sessionId, rows.single().sessionId)
        assertEquals("first-visible", reopened.searchConversations(a, rows, "visible").rows.single().match)
        for (hidden in listOf("internal-only", "model-only", "second-visible")) {
            assertTrue(hidden, reopened.searchConversations(a, rows, hidden).rows.isEmpty())
        }
        assertTrue(reopened.searchConversations(b, reopened.recent(b), "pinned-A").rows.isEmpty())
        assertEquals(second, reopened.load())
    }

    @Test fun searchSnippetUsesFirstLiteralMatchAndUtf16OffsetsAcrossCasePairs() = runBlocking {
        // Deseret capital and small long I differ in the second UTF-16 code unit.
        val reply = "𐐀xB" + "🧪".repeat(10) + "𐐀.B" + "z".repeat(60) + "𐐨.b"
        add("search", reply)
        val db = store()
        val match = db.searchConversations(scope, db.recent(scope), "𐐨.b").rows.single().match
        assertEquals("…" + "🧪".repeat(9) + "𐐀.B" + "z".repeat(54) + "…", match)
    }

    @Test fun searchSnippetDoesNotSplitEmojiAtEitherWindowEdge() = runBlocking {
        val reply = "😄" + "a".repeat(17) + "needle" + "b".repeat(53) + "😄"
        add("search", reply)
        val db = store()
        val match = db.searchConversations(scope, db.recent(scope), "needle").rows.single().match
        assertEquals("…" + "a".repeat(17) + "needle" + "b".repeat(53) + "…", match)
    }

    @Test fun groupsRespectLocalMidnightAndDaylightSaving() {
        val zone = ZoneId.of("America/New_York")
        val today = LocalDate.of(2026, 3, 9)
        fun row(age: Long, pinned: Boolean = false) = StudioTaskSummary("id-$age", "text", StudioTaskStatus.COMPLETED,
            today.minusDays(age).atTime(23, 59).atZone(zone).toInstant().toEpochMilli(), pinned)
        val groups = conversationGroups(listOf(row(7), row(6), row(1), row(0), row(2), row(9, true)), today, zone)
        assertEquals(listOf(ConversationPeriod.PINNED, ConversationPeriod.TODAY, ConversationPeriod.YESTERDAY, ConversationPeriod.WEEK, ConversationPeriod.OLDER), groups.keys.toList())
        assertEquals(listOf(row(2), row(6)), groups[ConversationPeriod.WEEK])
        assertEquals(listOf(row(7)), groups[ConversationPeriod.OLDER])
    }
}
