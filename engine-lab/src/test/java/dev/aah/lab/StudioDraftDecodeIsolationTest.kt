package dev.aah.lab

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StudioDraftDecodeIsolationTest {
    @Test fun invalidQuoteAuthorDoesNotHideOtherColdDraftsOrRewriteTheInvalidRecord() = runBlocking {
        val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test/v1", "demo")
        val namespace = scope.draftNamespace()
        fun summary(id: String, at: Long) = StudioTaskSummary(id, id, StudioTaskStatus.COMPLETED, at)
        val recent = listOf(summary("recent", 40), summary("recent-bad", 30))
        val olderText = summary("older-text", 10)
        val olderQuote = summary("older-quote", 20)
        val malformed = """{"text":"","quote":"invalid author","fromUser":0}"""
        val saved = mapOf(
            draftKey(namespace, "recent") to """{"text":"recent text"}""",
            draftKey(namespace, "recent-bad") to malformed,
            draftKey(namespace, "older-text") to """{"text":"older text"}""",
            draftKey(namespace, "older-bad") to malformed,
            draftKey(namespace, "older-quote") to """{"text":"","quote":"older quote","fromUser":false}""",
        )
        val drafts = StudioDrafts(saved::get, saved::containsKey) { _, _ -> error("Lookup must not write") }
        val checked = mutableListOf<String>()
        val records = listOf("older-text", "older-bad", "older-quote").map { StudioTaskRecord(scope, it, sessionId = it) }
        val owners = listOf(olderText, olderQuote).associateBy { it.sessionId }

        val available = drafts.draftSessions(scope, recent, records) { id -> checked += id; owners[id] }
        assertEquals(listOf("older-text", "older-quote"), checked)
        assertEquals(recent + listOf(olderQuote, olderText), available)
        val rows = drafts.entriesFor(namespace, available)
        assertEquals(listOf("recent", "older-quote", "older-text"), rows.map { it.sessionId })
        assertEquals(listOf("recent text", "", "older text"), rows.map { it.text })
        assertEquals(StudioMessage("older quote", false), rows[1].quote)
    }

    @Test fun malformedQuoteFlagsAreNotSilentlyTreatedAsAssistantQuotes() {
        for (flag in listOf("0", "\"unknown\"", "null", "{}", "[]")) {
            assertNull(flag, StudioDraft.decode("""{"text":"draft","quote":"body","fromUser":$flag}"""))
        }
        assertNull(StudioDraft.decode("""{"text":"draft","quote":"body"}"""))
        assertEquals(StudioDraft("plain"), StudioDraft.decode("""{"text":"plain"}"""))
        assertEquals(StudioDraft("", StudioMessage("body", true)),
            StudioDraft.decode("""{"text":"","quote":"body","fromUser":true}"""))
    }

    @Test(expected = IOException::class) fun storageReadFailuresAreNotSwallowedAsMalformedRecords() {
        val drafts = StudioDrafts({ throw IOException("fixture read failed") }, { true }) { _, _ -> }
        drafts["unavailable"]
    }

    @Test fun draftAndQuoteBodiesMustBeJsonStringsButQuotedLiteralsRemainText() {
        for (value in listOf("null", "42", "false", "{}", "[]")) {
            assertNull("text=$value", StudioDraft.decode("""{"text":$value}"""))
            assertNull("quote=$value", StudioDraft.decode("""{"text":"valid","quote":$value,"fromUser":false}"""))
        }
        for (literal in listOf("null", "42")) {
            val raw = """{"text":"$literal","quote":"$literal","fromUser":"true"}"""
            assertEquals(StudioDraft(literal, StudioMessage(literal, true)), StudioDraft.decode(raw))
        }
        assertEquals(StudioDraft("", StudioMessage("quote", false)),
            StudioDraft.decode("""{"text":"","quote":"quote","fromUser":false,"quoteTurn":null}"""))
        assertNull(StudioDraft.decode("""{"text":"","quote":"quote","fromUser":false,"quoteTurn":42}"""))
    }
}
