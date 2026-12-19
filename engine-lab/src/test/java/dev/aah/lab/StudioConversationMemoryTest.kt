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

    @Test fun twentyChineseExchangesKeepSixRecentTurnsAndBatchOlderOnesAfterRestart() {
        val scope = StudioTaskScope(TaskMode.PROJECT, "fixture", "fixture", "fixture")
        // Distinct 100-character questions and 100-character replies, with no ASCII padding.
        val markers = "甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未申酉"
        fun question(index: Int) = ("问" + markers[index - 1]).repeat(50)
        fun reply(index: Int) = ("答" + markers[index - 1]).repeat(50)
        val oldCalls = mutableListOf<Int>()
        val calls = mutableListOf<Int>()
        var record = StudioTaskRecord(scope, question(1))
        var consumed = 0
        for (turn in 1..20) {
            if (turn > 1) record = record.forNext(question(turn), scope, false)
            val memory = StudioConversationMemory.fromJson(record.memory.toJson())
            assertEquals((consumed + 1..turn - 7).map { "user: " + question(it) + "\nassistant: " + reply(it) },
                memory.pending)
            // At 512 bytes even the sole newly archived exchange triggered a request, so
            // after each successful summary the old scheduler always had an empty backlog.
            memory.pending.lastOrNull()?.let { excerpt ->
                val pending = "Older exchanges awaiting summarization: " + JsonArray(listOf(JsonPrimitive(excerpt))) + "\n"
                if (JsonPrimitive(pending).toString().toByteArray().size >= 512) oldCalls += turn
            }
            memory.summaryInput()?.let { (count, prompt) ->
                calls += turn
                assertEquals(memory.pending.size, count)
                if (consumed > 0) assertTrue("摘要至$consumed" in prompt)
                memory.pending.forEach { assertTrue(JsonPrimitive(it).toString() in prompt) }
                consumed += count
                record = record.copy(memory = memory.compacted(count, "摘要至$consumed"))
            }
            val history = JsonArray(record.modelHistory()).toString()
            if (consumed > 0) assertTrue("摘要至$consumed" in history)
            for (index in consumed + 1 until turn) {
                assertTrue(question(index) in history && reply(index) in history)
            }
            assertEquals(2 * minOf(turn - 1, 6), record.history.size)
            assertEquals(maxOf(0, turn - 7), consumed + record.memory.pending.size)
            record = record.complete(reply(turn), scope)
        }
        assertEquals((8..20).toList(), oldCalls)
        assertEquals(listOf(8, 12, 16, 20), calls)
        assertEquals(13, consumed)
    }

    @Test fun countsUtf8AndNestedEscapingBeforeDeferringASmallBatch() {
        val saved = StudioConversationMemory(summary = "Earlier summary")
        val overhead = JsonPrimitive("Older exchanges awaiting summarization: [\"\"]\n").toString().toByteArray().size
        val exact = "a".repeat(2 * 1024 - overhead)
        for (text in listOf("页".repeat(200), "\\".repeat(130), "a".repeat(830), exact.dropLast(1))) {
            assertNull(saved.archive(listOf(text)).summaryInput())
        }
        for (text in listOf("页".repeat(700), "\\".repeat(510), exact)) {
            val memory = saved.archive(listOf(text))
            val request = requireNotNull(memory.summaryInput())
            assertEquals(1, request.first)
            assertTrue(JsonPrimitive(text).toString() in request.second)
            // A failed call does not consume an excerpt or delay the next attempt.
            assertEquals(request, StudioConversationMemory.fromJson(memory.toJson()).summaryInput())
            assertTrue(JsonPrimitive(text).toString() in requireNotNull(memory.context()))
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
