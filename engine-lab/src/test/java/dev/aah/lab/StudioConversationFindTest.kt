package dev.aah.lab

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioConversationFindTest {
    @get:Rule val root = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test/responses", "model")
    private fun store() = StudioTaskStore(root.root.resolve("tasks.json"))
    private fun StudioTaskRecord.request(live: String? = null) =
        StudioFindRequest(sessionId, "", changeId, task, live)

    @Test fun countsEachOccurrenceAndLoadsEarlierTurnsWithoutSelectingThem() = runBlocking {
        val db = store()
        val first = db.save(StudioTaskRecord(scope, "Gradle build").complete("gradle 1, GRADLE 2", scope))
        var latest = first
        repeat(10) { i ->
            latest = db.save(latest.forNext("turn $i", scope, false).complete("ok $i", scope))
        }
        latest = db.save(latest.forNext("check", scope, false).complete("Gradle latest", scope))
        val other = db.save(StudioTaskRecord(scope, "Gradle elsewhere").complete("Gradle", scope))
        val request = latest.request()
        val index = db.findInConversation(scope, request, "gradle")
        assertEquals(4, index.total)
        assertEquals(latest.changeId, index.position(0).first.changeId)
        assertTrue(index.position(1).first.fromUser)
        val (group, ordinal) = index.position(3)
        assertEquals(1, ordinal)
        assertEquals(first.changeId, group.changeId)
        assertEquals("gradle 1, GRADLE 2", db.readFindTurn(scope, request, group)?.reply)
        assertEquals(other, db.load())
        assertEquals(0, db.findInConversation(scope.copy(model = "elsewhere"), request, "gradle").total)
        assertNull(db.readFindTurn(scope, other.request(), group))
    }

    @Test fun onlyCurrentPublicDraftIsIncludedAndSecretsAreHidden() = runBlocking {
        val db = store()
        val first = db.save(StudioTaskRecord(scope, "first").complete("ok", scope))
        val current = db.start(first.forNext("next", scope, false))
        val request = current.request("stream signal sk-example123")
        assertEquals(0, db.findInConversation(scope, request, "sk-example123").total)
        assertEquals(0, db.findInConversation(scope, request, "  ").total)
        val index = db.findInConversation(scope, request, "signal")
        assertEquals(1, index.total)
        assertEquals(current.changeId, index.groups.single().changeId)
        val beforeFirstToken = current.request("")
        db.save(current.complete("later answer", scope))
        assertEquals(0, db.findInConversation(scope, beforeFirstToken, "later answer").total)
        assertEquals(1, db.findInConversation(scope, current.request(), "later answer").total)
    }

    @Test fun matchingIsLiteralAndDoesNotOverlap() = runBlocking {
        suspend fun offsets(text: String, term: String) = buildList {
            StudioFindPattern(term).scan(text) { add(it) }
        }
        assertEquals(listOf(0, 3), offsets("a.bA.B", "a.b"))
        assertEquals(listOf(0, 2), offsets("aaaaa", "aa"))
        assertEquals(emptyList<Int>(), offsets("abc", ""))
        assertEquals(listOf(2, 6), offsets("🧪测试🧪测试", "测试"))
        assertEquals(listOf(2), offsets("AAaaAb", "aaab"))
    }

    @Test fun denseArchiveSupportsFirstAndRepeatedLateJumpsWithBoundedHighlights() = runBlocking {
        val db = store()
        val body = "a".repeat(220_000)
        val record = db.saveDisplayedCompletion(StudioTaskRecord(scope, "query").complete(body, scope), body)
        assertNull(record.reply())
        val request = record.request()
        val index = db.findInConversation(scope, request, "A")
        assertEquals(body.length, index.total)
        val group = index.groups.single()
        val message = checkNotNull(db.readFindMessage(scope, request, group, "A"))
        for (i in listOf(0, 1, 219_999, 219_998, 219_997, 110_000, 0)) {
            val (current, occurrence) = index.position(i)
            assertEquals(group, current)
            assertEquals(i, message.offsets[occurrence])
            val window = message.window(occurrence, 1)
            var spans = 0
            var covered = 0
            var selected = 0
            window.forEachHighlight(message.offsets, 1) { from, end, active ->
                assertEquals(covered, from)
                covered = end
                spans++
                if (active) {
                    assertEquals(i, from + window.start)
                    assertEquals(1, end - from)
                    selected++
                }
            }
            assertEquals(window.text.length, covered)
            assertEquals(1, selected)
            assertTrue(spans <= 3)
        }
        assertNull(db.readFindMessage(scope, request, group.copy(count = group.count - 1), "A"))
        assertNull(db.readFindMessage(scope, request.copy(session = "other"), group, "A"))
        assertTrue(request.matches(record))
        assertFalse(request.matches(record.copy(sessionId = "other")))
        assertFalse(request.matches(record.forNext("next", scope, false)))
        assertFalse(request.matches(null))
    }

    @Test fun alternatingMatchesBoundTheNumberOfSeparateLayoutSpans() {
        val message = StudioFindMessage("", "a ".repeat(110_000), IntArray(110_000) { it * 2 })
        val window = message.window(100_000, 1)
        var spans = 0
        window.forEachHighlight(message.offsets, 1) { from, end, selected ->
            assertEquals(1, end - from)
            assertEquals(window.start + from == 200_000, selected)
            spans++
        }
        assertEquals(193, spans)
    }

    @Test fun cancellationStopsWithinASingleDenseMessage() = runBlocking {
        var matches = 0
        val search = launch {
            StudioFindPattern("a").scan("a".repeat(220_000)) {
                if (++matches == 1) cancel()
            }
        }
        search.join()
        assertTrue(search.isCancelled)
        assertTrue(matches in 1..1024)
    }

    @Test fun highlightsSkipPartialMatchesAtWindowEdgesAndKeepGaps() {
        val window = StudioFindWindow("0123456789", start = 1, selected = 6)
        val spans = mutableListOf<Triple<Int, Int, Boolean>>()
        window.forEachHighlight(intArrayOf(0, 3, 7, 10), 2) { start, end, active ->
            spans += Triple(start, end, active)
        }
        assertEquals(listOf(Triple(2, 4, false), Triple(6, 8, true)), spans)
    }

    @Test fun windowsKeepTheWholeMatchAndDoNotCutEmoji() {
        val before = "a".repeat(6141) + "🧪" + "b".repeat(2047)
        val text = before + "Gradle" + "z".repeat(4095) + "🧪" + "x".repeat(100)
        val window = studioFindWindow(text, before.length, 6)
        assertEquals("Gradle", window.text.substring(window.selected, window.selected + 6))
        assertTrue(window.text.startsWith("🧪"))
        assertTrue(window.text.endsWith("🧪"))
    }
}
