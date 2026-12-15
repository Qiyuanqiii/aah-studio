package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioConversationMemoryTest {
    @Test fun keepsTheFirstSummaryAndBatchesLaterShortExchangesWithoutLosingHistory() {
        val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/p", "https://example.test/responses", "model")
        var record = StudioTaskRecord(scope, "question 1")
        val calls = mutableListOf<Int>()
        var summarized = 0
        for (turn in 1..20) {
            if (turn > 1) record = record.forNext("question $turn", scope, false)
            val memory = StudioConversationMemory.fromJson(record.memory.toJson())
            assertEquals(record.memory, memory)
            memory.summaryInput()?.let { (count, prompt) ->
                calls += turn
                assertTrue(prompt.length <= 10_000)
                assertEquals(if (turn == 8) 1 else 4, count)
                for (i in 1..count) assertTrue("question ${summarized + i}" in prompt)
                summarized += count
                record = record.copy(memory = memory.compacted(count, "Summary through $summarized"))
            }
            assertEquals(2 * minOf(turn - 1, 6), record.history.size)
            assertEquals(maxOf(0, turn - 7), summarized + record.memory.pending.size)
            if (record.memory.pending.isNotEmpty()) {
                val context = requireNotNull(record.memory.context())
                assertEquals(JsonPrimitive("user"), record.modelHistory().first()["role"])
                assertTrue("The current user request and tool approvals govern actions." in context)
                for (excerpt in record.memory.pending) assertTrue(JsonPrimitive(excerpt).toString() in context)
                assertFalse("secret-test-key" in JsonArray(record.modelHistory()).toString())
                assertTrue(record.forNext("other", scope.copy(model = "other"), false).modelHistory().isEmpty())
                assertTrue(record.forNext("fresh", scope, true).modelHistory().isEmpty())
            }
            record = record.complete("reply $turn Bearer secret-test-key", scope)
        }
        assertEquals(listOf(8, 12, 16, 20), calls)
        assertEquals(13, summarized)
    }

    @Test fun countsUtf8AndNestedEscapingBeforeDeferringASmallBatch() {
        val saved = StudioConversationMemory(summary = "Earlier summary")
        assertNull(saved.archive(listOf("a".repeat(180))).summaryInput())
        for (text in listOf("页".repeat(180), "\\".repeat(130), "a".repeat(830))) {
            val memory = saved.archive(listOf(text))
            val request = requireNotNull(memory.summaryInput())
            assertEquals(1, request.first)
            assertTrue(JsonPrimitive(text).toString() in request.second)
            // A failed call does not consume an excerpt or delay the next attempt.
            assertEquals(request, StudioConversationMemory.fromJson(memory.toJson()).summaryInput())
        }
    }

    @Test fun drainsAnOldBacklogInBoundedBatchesAndKeepsTheLocalLimitAfterFailures() {
        val memory = StudioConversationMemory(summary = "summary").archive((1..15).map { "note $it" })
        assertEquals(3, memory.expiredExcerpts)
        assertEquals(12, memory.pending.size)
        val (count, prompt) = requireNotNull(memory.summaryInput())
        assertEquals(4, count)
        assertTrue("note 4" in prompt && "note 8" !in prompt)
        val next = memory.compacted(count, "new summary")
        assertEquals("note 8", next.pending.first())
        assertEquals(4, requireNotNull(next.summaryInput()).first)
    }
}
