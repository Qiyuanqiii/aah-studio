package dev.aah.lab

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioVisibleTextEventTest {
    @Test fun emitsOnlyAValidatedFinalAssistantPartWithoutDuplicatingOrReordering() {
        val capture = Fixture()
        val transcript = opened +
            frame(8, """ "type":"response.output_text.delta","item_id":"msg","output_index":1,"content_index":0,"delta":"第一步" """) +
            frame(9, """ "type":"response.reasoning_text.delta","delta":"reasoning-only" """) +
            frame(10, """ "type":"response.function_call_arguments.delta","delta":"tool-data" """) +
            frame(11, """ "type":"response.output_text.delta","item_id":"old","output_index":1,"content_index":0,"delta":"wrong item" """) +
            frame(12, """ "type":"response.output_text.delta","item_id":"msg","output_index":1,"content_index":0,"response_id":"other","delta":"wrong response" """) +
            frame(8, """ "type":"response.output_text.delta","item_id":"msg","output_index":1,"content_index":0,"delta":"duplicate" """) +
            "event: response.reasoning_text.delta\n" + frame(13,
                """ "type":"response.output_text.delta","item_id":"msg","output_index":1,"content_index":0,"delta":"wrong event label" """) +
            frame(14, """ "type":"response.output_text.delta","item_id":"msg","output_index":1,"content_index":0,"delta":"完成" """) +
            frame(15, """ "type":"response.output_text.done","item_id":"msg","output_index":1,"content_index":0,"text":"do not replay full text" """) +
            frame(16, """ "type":"response.output_text.delta","item_id":"msg","output_index":1,"content_index":0,"delta":"late" """) +
            completed
        val lines = mutableListOf<String>()
        val output = capture.read(transcript, writeLine = lines::add)
        assertEquals("[{\"type\":\"message\",\"role\":\"assistant\"}]", output)
        assertEquals(transcript, lines.joinToString("\n", postfix = "\n"))
        assertEquals(listOf(
            StudioVisibleTextEvent.Started(41),
            StudioVisibleTextEvent.Text(41, "第一步"),
            StudioVisibleTextEvent.Text(41, "第一步完成"),
            StudioVisibleTextEvent.Finished(41, true),
        ), capture.events)
    }

    @Test fun nextFinalMessageExtendsTheExistingDraft() {
        val capture = Fixture()
        capture.read(opened + delta(8, "构建成功。") +
            frame(9, """ "type":"response.output_item.done","output_index":1,"item":{"id":"msg","type":"message"} """) +
            frame(10, """ "type":"response.output_item.added","output_index":2,"item":{"type":"message","role":"assistant","id":"m2","phase":"final_answer"} """) +
            frame(11, """ "type":"response.content_part.added","output_index":2,"content_index":0,"item_id":"m2","part":{"type":"output_text"} """) +
            frame(12, """ "type":"response.output_text.delta","output_index":2,"content_index":0,"item_id":"m2","delta":"测试通过。" """) +
            completed)
        assertEquals(listOf("构建成功。", "构建成功。测试通过。"),
            capture.events.filterIsInstance<StudioVisibleTextEvent.Text>().map { it.text })
    }

    @Test fun neverShowsCredentialPrefixesAcrossOutputFrames() {
        val capture = Fixture(secrets = listOf("sk-fixture!whole", "overlapAB", "ABmore"))
        capture.read(opened +
            delta(8, "Begin sk-fixture!") +
            delta(9, "whole / Bear") +
            delta(10, "er credential-word / s") +
            delta(11, "k-example / overlapA") +
            delta(12, "Bm") +
            delta(13, "ore end") + completed)
        val snapshots = capture.events.filterIsInstance<StudioVisibleTextEvent.Text>().map { it.text }
        assertTrue(snapshots.isNotEmpty())
        assertTrue(snapshots.all { text ->
            listOf("sk-fixture", "!whole", "!h", "Bearer", "credential-word", "sk-example", "overlapA", "ABm")
                .none(text::contains)
        })
        assertTrue(snapshots.last().endsWith("end"))
        assertTrue(snapshots.last().contains("[credential]"))
    }

    @Test fun anEarlyEndAndUnapprovedToolStillFailTheNormalStream() {
        for ((finish, issue) in listOf(
            "" to ResponsesStreamIssue.ENDED_EARLY,
            frame(11, """ "type":"response.output_item.added","output_index":2,"item":{"type":"function_call","name":"unoffered"} """)
                to ResponsesStreamIssue.UNAUTHORIZED_TOOL,
        )) {
            val capture = Fixture()
            val failure = assertThrows(ResponsesStreamException::class.java) {
                capture.read(opened + delta(8, "Temporary answer") + finish)
            }
            assertEquals(issue, failure.issue)
            assertEquals(StudioVisibleTextEvent.Finished(41, false), capture.events.last())
        }
    }

    @Test fun untypedOldServersKeepTheAuthoritativeResponseAndMakeNoPreview() {
        val capture = Fixture()
        assertEquals("[{\"type\":\"message\",\"role\":\"assistant\"}]",
            capture.read(delta(1, "unbound output") + completed))
        assertEquals(listOf(StudioVisibleTextEvent.Started(41), StudioVisibleTextEvent.Finished(41, true)), capture.events)
    }

    @Test fun protectsBoundsBatchesChangesAndDoesNotFailWhenPresentationThrows() {
        val immediate = Fixture(clockNanos = { 0 })
        immediate.read(opened + delta(8, "Start ") + delta(9, "x".repeat(MAX_VISIBLE_TEXT_CHARS)) + completed)
        val snapshots = immediate.events.filterIsInstance<StudioVisibleTextEvent.Text>()
        assertEquals(2, snapshots.size)
        assertEquals("Start ", snapshots.first().text)
        assertEquals(MAX_VISIBLE_TEXT_CHARS, snapshots.last().text.length)

        val broken = Fixture(emitError = true)
        assertEquals("[{\"type\":\"message\",\"role\":\"assistant\"}]",
            broken.read(opened + delta(8, "Visible") + completed))
        assertFalse(broken.events.isEmpty())
    }

    private class Fixture(
        secrets: List<String> = emptyList(),
        clockNanos: () -> Long = steppingClock(),
        emitError: Boolean = false,
    ) {
        val events = mutableListOf<StudioVisibleTextEvent>()
        private val live = StudioVisibleTextPreview(41, secrets, {
            events += it
            if (emitError) error("fixture UI failure")
        }, clockNanos = clockNanos)

        fun read(events: String, writeLine: (String) -> Unit = {}): String {
            var accepted = false
            live.start()
            try {
                return readResponsesEvents(Buffer().writeUtf8(events), emptySet(), 64 * 1024L,
                    visibleText = live, writeLine = writeLine).toString().also { accepted = true }
            } finally {
                live.finish(accepted)
            }
        }
    }

    private companion object {
        fun frame(seq: Long, fields: String) = "data: {\"sequence_number\":$seq,$fields}\n\n"

        fun delta(seq: Long, text: String) = frame(seq,
            """ "type":"response.output_text.delta","output_index":1,"content_index":0,"item_id":"msg","delta":${kotlinx.serialization.json.JsonPrimitive(text)} """)

        val opened = frame(1, """ "type":"response.created","response":{"id":"resp"} """) +
            frame(2, """ "type":"response.output_item.added","output_index":0,"item":{"type":"reasoning","id":"reason"} """) +
            frame(3, """ "type":"response.output_text.delta","output_index":0,"content_index":0,"item_id":"reason","delta":"not assistant" """) +
            frame(4, """ "type":"response.output_item.added","output_index":1,"item":{"type":"message","role":"assistant","id":"msg"} """) +
            frame(5, """ "type":"response.content_part.added","output_index":1,"content_index":0,"item_id":"msg","part":{"type":"output_text"} """)

        val completed = frame(1_000,
            """ "type":"response.completed","response":{"id":"resp","output":[{"type":"message","role":"assistant"}]} """)

        fun steppingClock(): () -> Long {
            var tick = 0L
            return { tick += 40_000_000L; tick }
        }
    }
}
