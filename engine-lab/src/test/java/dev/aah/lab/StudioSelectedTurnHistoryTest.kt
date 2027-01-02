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
}
