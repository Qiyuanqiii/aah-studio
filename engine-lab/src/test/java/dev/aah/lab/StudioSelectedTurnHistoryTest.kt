package dev.aah.lab

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioSelectedTurnHistoryTest {
    @get:Rule val root = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://fixture.invalid", "fixture")
    private val session = "fixture-session"

    private fun ledger() = StudioConversationLedger(root.root).apply {
        for (n in 1..5) {
            saveTurn(StudioTaskRecord(scope, "Q$n", status = StudioTaskStatus.COMPLETED,
                sessionId = session, changeId = n.toString()), "A$n")
        }
    }

    private fun selectedFile(): File = root.root.walkTopDown().single { it.name == "${studioDigest("5")}.json" }

    private fun malformed(value: JsonElement) =
        checkInvalidAnchor { row -> JsonObject(row + ("previous" to value)) }

    private fun checkInvalidAnchor(replace: (JsonObject) -> JsonObject) = runBlocking {
        val ledger = ledger()
        fun page(before: String?) = ledger.conversationPage(scope, session, "5", before, limit = 2)
        val selected = selectedFile()
        val original = selected.readText()
        selected.writeText(replace(Json.parseToJsonElement(original).jsonObject).toString())

        val history = StudioReadingPosition("2", 12, 38, 240, false, "4", false, listOf("2"), 2)
        val marks = listOf(history, history.copy(turn = "5"))
        // The old archive page still exists, but the front page cannot confirm a path to it.
        assertEquals(listOf("1", "2"), page("2").turns.map { it.changeId })
        assertEquals(StudioConversationPage(emptyList(), null, incomplete = true), page(null))
        for (mark in marks) {
            val reads = mutableListOf<String?>()
            val partial = loadStudioHistoryPage(null, mark, "5") { reads += it; page(it) }
            assertEquals(listOf<String?>(null), reads)
            assertFalse(partial.archiveLoad().ready)
            assertSame(mark, partial.restoredPosition(mark, "5"))
        }

        // Repair only the synthetic input, then retry with the original saved position.
        selected.writeText(original)
        for (mark in marks) {
            val restored = loadStudioHistoryPage(null, mark, "5", ::page)
            assertTrue(restored.archiveLoad().ready)
            assertEquals(listOf("1", "2"), restored.page.turns.map { it.changeId })
            assertEquals(mark, restored.restoredPosition(mark, "5"))
        }
    }

    @Test fun explicitNullIsNotTheFirstTurn() = malformed(JsonNull)
    @Test fun booleanIsNotTheFirstTurn() = malformed(JsonPrimitive(false))
    @Test fun numberIsNotTheFirstTurn() = malformed(JsonPrimitive(4))
    @Test fun objectIsNotTheFirstTurn() = malformed(JsonObject(emptyMap()))
    @Test fun arrayIsNotTheFirstTurn() = malformed(JsonArray(emptyList()))

    @Test fun missingSelectedIdentityCannotEstablishTheFirstTurn() = checkInvalidAnchor { JsonObject(emptyMap()) }

    @Test fun anotherValidFirstTurnCannotReplaceTheSelectedTurn() = checkInvalidAnchor {
        val first = root.root.walkTopDown().single { it.name == "${studioDigest("1")}.json" }
        Json.parseToJsonElement(first.readText()).jsonObject
    }

    @Test fun aMismatchedTurnWithAUsablePreviousLinkIsStillIncomplete() = checkInvalidAnchor { row ->
        JsonObject(row + ("changeId" to JsonPrimitive("4")))
    }

    @Test fun absentNormalAndDanglingLinksRemainDistinct() {
        val ledger = ledger()
        fun page(current: String) = ledger.conversationPage(scope, session, current, before = null, limit = 2)
        assertEquals(StudioConversationPage(emptyList(), null), page("1"))
        val normal = page("5")
        assertFalse(normal.incomplete)
        assertEquals("2", normal.before)
        assertEquals(listOf("3", "4"), normal.turns.map { it.changeId })
        val selected = selectedFile()
        val row = Json.parseToJsonElement(selected.readText()).jsonObject
        selected.writeText(JsonObject(row + ("previous" to JsonPrimitive("missing"))).toString())
        assertEquals(StudioConversationPage(emptyList(), null, incomplete = true), page("5"))
    }
    @Test fun aMatchingIdDoesNotMakeAnIndexIntoAFirstTurn() = checkInvalidAnchor {
        JsonObject(mapOf("changeId" to JsonPrimitive("5"), "links" to JsonPrimitive(1)))
    }

    @Test fun invalidDisplayFieldsCannotTurnASelectedRowIntoAHistoryRoot() {
        for (key in listOf("task", "status")) {
            checkInvalidAnchor { row -> JsonObject(row - "previous" - key) }
            checkInvalidAnchor { row -> JsonObject((row - "previous") + (key to JsonPrimitive(12))) }
        }
        checkInvalidAnchor { row -> JsonObject((row - "previous") + ("status" to JsonPrimitive("??"))) }
        checkInvalidAnchor { row -> JsonObject((row - "previous") + ("reply" to JsonNull)) }
        checkInvalidAnchor { row -> JsonObject((row - "previous") + ("reply" to JsonPrimitive(false))) }
    }

    @Test fun aGenuineFirstTurnDoesNotNeedAReplyOrNonemptyTask() {
        val ledger = ledger()
        val first = File(selectedFile().parentFile, "${studioDigest("1")}.json")
        val row = Json.parseToJsonElement(first.readText()).jsonObject
        first.writeText(JsonObject((row - "reply") + ("task" to JsonPrimitive(""))).toString())
        assertEquals(StudioConversationPage(emptyList(), null),
            ledger.conversationPage(scope, session, "1", before = null, limit = 2))
    }

    @Test fun aReadableOlderHeadCannotProveTheMissingSavedTurnWasDeleted() = runBlocking {
        val ledger = ledger()
        val latest = selectedFile()
        val dir = latest.parentFile
        val recent = File(dir, "${studioDigest("4")}.json")
        val originalLatest = latest.readBytes()
        val originalRecent = recent.readBytes()
        val index = File(dir, "head.json")
        val originalIndex = index.readBytes()
        val mark = StudioReadingPosition("4", 12, 38, 240, false, "3", false)
        val current = mark.copy(turn = "5", cursors = listOf("4"))
        fun page(before: String?) = ledger.conversationPage(scope, session, "5", before, limit = 2)
        assertTrue(latest.delete()) // Synthetic records only; the index still identifies 5.
        // With just the newest turn unavailable there is still positive evidence for turn 4.
        assertTrue(mark.restoreCursors("5", ::page).archiveLoad().ready)
        assertTrue(recent.delete())
        for (saved in listOf(mark, current)) {
            val reads = mutableListOf<String?>()
            val view = saved.restoreCursors("5") { reads += it; page(it) }
            assertEquals(listOf(null, "1"), reads)
            assertEquals(listOf("2", "3"), view.page.turns.map { it.changeId })
            assertTrue(view.needsRetry)
            assertSame(saved, view.restoredPosition(saved, "5"))
        }
        // An actual older hit remains locatable through the exact same provisional head.
        val found = mark.copy(turn = "1").restoreCursors("5", ::page)
        assertTrue(found.archiveLoad().ready)
        assertEquals(listOf("1"), found.cursors)
        assertArrayEquals(originalIndex, index.readBytes())

        latest.writeBytes(originalLatest)
        assertTrue(mark.restoreCursors("5", ::page).needsRetry) // Only the predecessor is missing.
        recent.writeBytes(originalRecent)
        for (saved in listOf(mark, current)) {
            val recovered = saved.restoreCursors("5", ::page)
            assertTrue(recovered.archiveLoad().ready)
            assertEquals(listOf("3", "4"), recovered.page.turns.map { it.changeId })
            assertEquals(saved.copy(cursors = emptyList()), recovered.restoredPosition(saved, "5"))
        }
        assertArrayEquals(originalIndex, index.readBytes())
    }

    @Test fun notYetRecordedActiveTurnDoesNotMakeAHealthyArchiveIncomplete() = runBlocking {
        val ledger = ledger()
        val mark = StudioReadingPosition("absent", 0, 38, 240, false, "5", false)
        val view = mark.restoreCursors("new") { before ->
            ledger.conversationPage(scope, session, "new", before, limit = 2)
        }
        assertTrue(view.archiveLoad().ready)
        assertEquals(listOf("4", "5"), view.page.turns.map { it.changeId })
        assertNull(view.restoredPosition(mark, "new"))
    }

    @Test fun aMissingIndexedHeadWithoutAReadableFallbackIsNotAnEmptyHistory() = runBlocking {
        val ledger = ledger()
        val dir = selectedFile().parentFile
        val index = File(dir, "head.json")
        val unchanged = index.readBytes()
        for (n in 1..5) assertTrue(File(dir, "${studioDigest(n.toString())}.json").delete())
        val saved = StudioReadingPosition("2", 12, 38, 240, false, "4", false, listOf("2"))
        val result = saved.restoreCursors("5") { before ->
            ledger.conversationPage(scope, session, "5", before, limit = 2)
        }
        assertTrue(result.page.turns.isEmpty())
        assertTrue(result.needsRetry)
        assertSame(saved, result.restoredPosition(saved, "5"))
        assertArrayEquals(unchanged, index.readBytes())
    }

    private fun checkMissingHome(requested: List<String>?, saved: StudioReadingPosition?) = runBlocking {
        val ledger = ledger()
        val dir = selectedFile().parentFile
        val index = File(dir, "head.json")
        val originalIndex = index.readBytes()
        val turns = (1..5).associate { n ->
            val file = File(dir, "${studioDigest(n.toString())}.json")
            file to file.readBytes()
        }
        val reads = mutableListOf<String?>()
        suspend fun load() = loadStudioHistoryPage(requested, saved, "5") { before ->
            reads += before
            ledger.conversationPage(scope, session, "5", before, limit = 2)
        }

        turns.keys.forEach { assertTrue(it.delete()) }
        val missing = load()
        assertEquals(listOf<String?>(null), reads)
        assertEquals(StudioConversationPage(emptyList(), null, incomplete = true, usedOlderHead = true), missing.page)
        assertFalse(missing.archiveLoad().ready)
        if (saved != null) assertSame(saved, missing.restoredPosition(saved, "5"))
        assertArrayEquals(originalIndex, index.readBytes())

        turns.forEach { (file, bytes) -> file.writeBytes(bytes) }
        reads.clear()
        val recovered = load()
        assertEquals(listOf<String?>(null), reads)
        assertTrue(recovered.archiveLoad().ready)
        assertEquals(listOf("3", "4"), recovered.page.turns.map { it.changeId })
        assertArrayEquals(originalIndex, index.readBytes())
    }

    @Test fun freshOpenRetriesAnIndexedHeadWithoutAnyReadableTurn() = checkMissingHome(null, null)

    @Test fun explicitHomeRetriesAnIndexedHeadWithoutAnyReadableTurn() = checkMissingHome(
        emptyList(), StudioReadingPosition("2", 12, 38, 240, false, "4", false, listOf("2")),
    )

    @Test fun currentMarkWithoutACursorRetriesAnIndexedHeadWithoutAnyReadableTurn() = checkMissingHome(
        null, StudioReadingPosition("5", 12, 38, 240, false, "5", false),
    )

    @Test fun unrecordedConversationWithoutAnIndexHasAReadyEmptyHome() = runBlocking {
        val ledger = StudioConversationLedger(root.root)
        val view = loadStudioHistoryPage(null, null, "new") { before ->
            ledger.conversationPage(scope, session, "new", before, limit = 2)
        }
        assertEquals(StudioConversationPage(emptyList(), null), view.page)
        assertTrue(view.archiveLoad().ready)
        assertFalse(root.root.walkTopDown().any { it.name == "head.json" })
    }

    @Test fun anExcludedDisplayFieldDoesNotHideAHealthyPredecessorChain() = runBlocking {
        val ledger = ledger()
        fun page(before: String?) = ledger.conversationPage(scope, session, "5", before, limit = 2)
        val selected = selectedFile()
        val row = Json.parseToJsonElement(selected.readText()).jsonObject
        val marks = StudioReadingPosition("2", 12, 38, 240, false, "4", false, listOf("2"), 2)
            .let { listOf(it, it.copy(turn = "5")) }
        val damaged = listOf(
            row - "task", row + ("task" to JsonNull), row - "status",
            row + ("status" to JsonPrimitive("unknown")), row + ("status" to JsonPrimitive(3)),
            row + ("reply" to JsonNull), row + ("reply" to JsonPrimitive(4)),
        )
        for (fields in damaged) {
            selected.writeText(JsonObject(fields).toString())
            val first = page(null)
            assertEquals(listOf("3", "4"), first.turns.map { it.changeId })
            assertEquals("2", first.before)
            assertFalse(first.incomplete)
            for (mark in marks) {
                val reads = mutableListOf<String?>()
                val view = loadStudioHistoryPage(null, mark, "5") { reads += it; page(it) }
                assertEquals(listOf(null, "2"), reads)
                assertEquals(listOf("1", "2"), view.page.turns.map { it.changeId })
                assertTrue(view.archiveLoad().ready)
                assertEquals(mark, view.restoredPosition(mark, "5"))
            }
        }
    }

    @Test fun aLinkedExcludedTurnStillRequiresAnIntactIdentityLinkAndDisplayedPredecessor() {
        val ledger = ledger()
        fun page() = ledger.conversationPage(scope, session, "5", before = null, limit = 2)
        val selected = selectedFile()
        val damaged = Json.parseToJsonElement(selected.readText()).jsonObject - "reply" - "task"
        val incomplete = StudioConversationPage(emptyList(), before = null, incomplete = true)
        for (fields in listOf(
            damaged + ("changeId" to JsonPrimitive("another")), damaged - "changeId",
            damaged + ("previous" to JsonNull), damaged + ("previous" to JsonPrimitive(4)),
            damaged + ("previous" to JsonPrimitive("missing")), damaged - "previous",
        )) {
            selected.writeText(JsonObject(fields).toString())
            assertEquals(incomplete, page())
        }
        selected.writeText(JsonObject(damaged).toString())
        val displayed = File(selected.parentFile, "${studioDigest("4")}.json")
        val healthy = displayed.readText()
        displayed.writeText(JsonObject(Json.parseToJsonElement(healthy).jsonObject - "task").toString())
        assertEquals(incomplete, page()) // Unlike the selected turn, row 4 must actually be rendered.
        displayed.writeText(healthy)
        assertEquals(listOf("3", "4"), page().turns.map { it.changeId })
    }
}
