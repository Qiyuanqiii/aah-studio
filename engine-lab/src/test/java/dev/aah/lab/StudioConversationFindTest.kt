package dev.aah.lab

import kotlinx.coroutines.CancellationException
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

    private fun turnFile(id: String) = root.root.resolve("studio-conversation-display-v1")
        .walkTopDown().single { it.name == "${studioDigest(id)}.json" }

    private fun StudioTaskStore.matchingTurns(count: Int): List<StudioTaskRecord> = buildList {
        repeat(count) { n ->
            val turn = nextStudioTurn(scope, "turn $n", lastOrNull())
            add(save(turn.complete("hit $n hit", scope)))
        }
    }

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
        assertFalse(index.incomplete)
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

    @Test fun missingEarlierTurnKeepsTheLiveSnapshotAndMarksEvenEmptyResultsIncomplete() = runBlocking {
        val db = store()
        val first = db.save(StudioTaskRecord(scope, "hit").complete("older", scope))
        val current = db.start(first.forNext("hit question", scope, false))
        val request = current.request("live hit")
        db.save(current.complete("published later", scope))
        assertTrue(turnFile(first.changeId).delete())

        val index = db.findInConversation(scope, request, "hit")
        assertTrue(index.incomplete)
        assertEquals(listOf(StudioFindGroup(current.changeId, true, 1),
            StudioFindGroup(current.changeId, false, 1)), index.groups)
        assertEquals("live hit", db.readFindMessage(scope, request, index.position(1).first, "hit")?.text)
        val empty = db.findInConversation(scope, request, "published")
        assertTrue(empty.incomplete)
        assertEquals(0, empty.total)
    }

    @Test fun fallingBackToAnOlderHeadDoesNotHideTheMissingRequestedTurn() = runBlocking {
        val db = store()
        val turns = db.matchingTurns(2)
        val request = turns.last().request()
        assertTrue(turnFile(request.changeId).delete())
        val index = db.findInConversation(scope, request, "hit")
        assertTrue(index.incomplete)
        assertEquals(turns.first().changeId, index.groups.single().changeId)
    }

    @Test fun findingAndOpeningAnOlderHitLeavesTheNewestTurnReachableOnRetry() = runBlocking {
        val db = store()
        for (count in listOf(2, 8, 9, 17)) {
            val turns = db.matchingTurns(count)
            val latest = turns.last()
            val request = latest.request()
            val sessions = listOf(db.recent(scope).single { it.sessionId == latest.sessionId })
            val term = "hit ${count - 1} hit"
            val file = turnFile(latest.changeId)
            val head = file.resolveSibling("head.json")
            val savedHead = head.readBytes()
            val savedTurn = file.readBytes()
            assertTrue(file.delete())

            val missing = StudioConversationSearchResult(emptyList(), incomplete = true)
            assertEquals(missing, db.searchConversations(scope, sessions, term))
            val index = db.findInConversation(scope, request, "hit")
            assertTrue(index.incomplete)
            assertEquals(turns.dropLast(1).asReversed().map { it.changeId }, index.groups.map { it.changeId })
            assertEquals("hit 0 hit", db.readFindMessage(scope, request, index.groups.last(), "hit")?.text)
            val headAfterFind = head.readBytes()
            val stillMissing = db.searchConversations(scope, sessions, term)

            file.writeBytes(savedTurn)
            val reopened = store()
            val row = reopened.recent(scope).single { it.sessionId == latest.sessionId }
            assertEquals("$count turns: a restored reply must be reachable after reopening",
                StudioConversationSearchResult(listOf(row.copy(match = term))),
                reopened.searchConversations(scope, listOf(row), term))
            assertEquals(missing, stillMissing)
            assertArrayEquals("Finding an older hit must not move the head", savedHead, headAfterFind)
        }
    }

    @Test fun malformedTurnKeepsEveryNewerHitNavigableWithinAndAcrossPagesUntilRepaired() = runBlocking {
        val db = store()
        val turns = db.matchingTurns(12)
        val request = turns.last().request()
        val complete = db.findInConversation(scope, request, "hit")
        assertFalse(complete.incomplete)
        assertEquals(24, complete.total)
        // Eight turns per page. Break the third record on either the first or second page.
        for (readable in listOf(2, 10)) {
            val file = turnFile(turns[turns.lastIndex - readable].changeId)
            val original = file.readText()
            file.writeText("{")
            val index = db.findInConversation(scope, request, "hit")
            assertTrue(index.incomplete)
            assertEquals(readable * 2, index.total)
            turns.takeLast(readable).asReversed().forEachIndexed { i, turn ->
                val (group, ordinal) = index.position(i * 2 + 1)
                assertEquals(StudioFindGroup(turn.changeId, false, 2), group)
                val message = requireNotNull(db.readFindMessage(scope, request, group, "hit"))
                assertEquals(turn.reply(), message.text)
                assertEquals(message.text.lastIndexOf("hit"), message.offsets[ordinal])
            }
            file.writeText(original)
            assertEquals(complete, db.findInConversation(scope, request, "hit"))
        }
    }

    @Test fun cycleAcrossTwoFullPagesStopsWithoutDuplicatingHitsOrSwallowingCancellation() = runBlocking {
        val db = store()
        val turns = db.matchingTurns(16)
        val request = turns.last().request()
        val file = turnFile(turns.first().changeId)
        file.writeText(file.readText().replaceFirst("{", """{"previous":"${request.changeId}","""))
        val index = db.findInConversation(scope, request, "hit")
        assertTrue(index.incomplete)
        assertEquals(32, index.total)
        assertEquals(turns.asReversed().map { it.changeId }, index.groups.map { it.changeId })
        val search = launch {
            cancel()
            db.findInConversation(scope, request, "hit")
            fail("Cancelled search returned a partial index")
        }
        search.join()
        assertTrue(search.isCancelled)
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
        assertEquals(listOf(2, 7), offsets("𐐀𐐀𐐀b𐐨𐐨B", "𐐨𐐨B"))
    }

    private fun observeReads(text: String, onRead: (Int) -> Unit) = object : CharSequence by text {
        override fun get(index: Int): Char {
            onRead(index)
            return text[index]
        }
    }

    @Test fun firstMatchSkipsRepeatedPrefixesAndStopsBeforeTheNextHit() = runBlocking {
        val prefix = "🧪" + "a".repeat(8192)
        val hit = "A".repeat(256) + "B"
        val pattern = StudioFindPattern(hit.lowercase())
        var reads = 0
        var furthest = -1
        val text = observeReads(prefix + hit + hit) { index ->
            furthest = maxOf(furthest, index)
            reads++
        }
        assertEquals(prefix.length, pattern.firstIndexIn(text))
        assertEquals(prefix.length + hit.lastIndex, furthest)
        assertTrue("Repeated prefixes caused $reads character reads", reads <= 3 * text.length)
        assertEquals(-1, pattern.firstIndexIn(prefix))
        assertEquals(-1, StudioFindPattern("").firstIndexIn(prefix))
    }

    @Test fun cancellationInterruptsFirstMatchEvenWithoutHits() = runBlocking {
        // After the first character every code point starts at an odd UTF-16 offset.
        val body = "x" + "🧪".repeat(16_384)
        var lastRead = -1
        val search = launch {
            val text = observeReads(body) { index ->
                lastRead = index
                if (index == 1) cancel()
            }
            StudioFindPattern("🧪".repeat(128) + "b").firstIndexIn(text)
            fail("Search returned after cancellation")
        }
        search.join()
        assertTrue(search.isCancelled)
        assertTrue(lastRead in 1 until body.lastIndex)
    }

    @Test fun cancelledPrefixBuildReadsNoBodyAndCanBeRetried() = runBlocking {
        val term = "a".repeat(8192) + "B"
        val pattern = StudioFindPattern(term)
        var checks = 0
        val body = observeReads(term) { fail("Cancelled prefix build read body at $it") }
        assertEquals(0, pattern.scan("short", { checks++ }) { fail("Unexpected hit") })
        assertEquals(1, checks) // entry check only, no preprocessing
        checks = 0
        assertThrows(CancellationException::class.java) {
            pattern.scan(body, { if (++checks == 3) throw CancellationException() }) { fail("Unexpected hit") }
        }
        assertEquals(3, checks)
        assertEquals(0, pattern.firstIndexIn(term))
        assertEquals(-1, pattern.firstIndexIn("a".repeat(term.length)))
    }

    @Test fun cancellationOnTheFinalCharacterInterruptsOneLongFailureChain() = runBlocking {
        val prefix = "a".repeat(8192)
        val pattern = StudioFindPattern(prefix + "B")
        val text = prefix + "c"
        assertEquals(-1, pattern.firstIndexIn(text)) // build and cache the complete table
        var returned = false
        val search = launch {
            val observed = observeReads(text) { if (it == text.lastIndex) cancel() }
            pattern.firstIndexIn(observed)
            returned = true
        }
        search.join()
        assertTrue(search.isCancelled)
        assertFalse("No later input character can deliver the cancellation", returned)
    }

    @Test fun malformedSurrogateQueriesRetainKotlinStringWindowSemantics() = runBlocking {
        val text = "a𐐀a" + "\ud801\udc00/\ud801/\udc00/\ud801\udc28"
        assertEquals(2, StudioFindPattern("\udc00a").firstIndexIn("a𐐀a"))
        assertEquals(0, StudioFindPattern("a\ud801").firstIndexIn("a𐐀a"))
        // The platform String is the oracle, including a valid query on malformed text,
        // an initial valid hit before malformed text, and mixed surrogate boundaries.
        for (body in listOf(text, "\ud801\udc00\ud801\ud801\udc00",
            "𐐨a\ud801\udc00\ud801\ud801\udc00", "a𐐀a𐐀a")) {
            for (term in listOf("\ud801", "\udc00", "\udc28", "\udfff", "\udc00a", "a\ud801",
                "\ud801\ud801\udc00", "A\ud801/", "\udc00\ud801", "𐐨a")) {
                val expected = mutableListOf<Int>()
                var start = 0
                while (start <= body.length - term.length) {
                    val index = body.indexOf(term, start, ignoreCase = true)
                    if (index < 0) break
                    expected += index
                    start = index + term.length
                }
                val pattern = StudioFindPattern(term)
                val actual = mutableListOf<Int>()
                assertEquals(expected.size, pattern.scan(body) { actual.add(it) })
                assertEquals(expected, actual)
                assertEquals(expected.firstOrNull() ?: -1, pattern.firstIndexIn(body))
            }
        }
        val validHit = "a𐐀a"
        val observed = observeReads(validHit + "\ud801") { index ->
            assertTrue("A first hit must not pre-scan the malformed tail", index < validHit.length)
        }
        assertEquals(1, StudioFindPattern("𐐨").firstIndexIn(observed))
    }

    @Test fun cancellationStopsMalformedQueryBetweenWindowComparisons() = runBlocking {
        val term = "a".repeat(4096) + "\ud801"
        val pattern = StudioFindPattern(term)
        val body = "a".repeat(32_768)
        assertEquals(-1, pattern.firstIndexIn("a".repeat(term.length))) // cache malformed marker
        var furthest = -1
        var returned = false
        val search = launch {
            val observed = observeReads(body) { index ->
                furthest = maxOf(furthest, index)
                if (index == 1) cancel()
            }
            pattern.firstIndexIn(observed)
            returned = true
        }
        search.join()
        assertTrue(search.isCancelled)
        assertFalse(returned)
        assertTrue("No more than one window should be compared", furthest < term.length)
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
