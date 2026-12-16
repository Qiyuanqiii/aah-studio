package dev.aah.lab

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.Pipe
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Ordinary Responses wire frames shared with the separate, offline Android-host fixture.
internal class LiveTestSse(private val responseId: String) {
    private var sequence = 0
    private val messageId = "msg_$responseId"

    fun opened(): String = event("response.created") {
        put("response", buildJsonObject { put("id", responseId); put("status", "in_progress") })
    }

    fun startText(): String = event("response.output_item.added") {
        put("output_index", 0)
        put("item", buildJsonObject {
            put("id", messageId); put("type", "message"); put("role", "assistant")
            put("status", "in_progress"); put("content", JsonArray(emptyList()))
        })
    } + event("response.content_part.added") {
        textAddress()
        put("part", buildJsonObject { put("type", "output_text"); put("text", "") })
    }

    fun text(delta: String): String = event("response.output_text.delta") {
        textAddress()
        put("delta", delta)
    }

    fun privateReasoning(delta: String): String = event("response.reasoning_text.delta") {
        put("item_id", "rs_$responseId"); put("output_index", 1); put("content_index", 0)
        put("delta", delta)
    }

    fun startTool(callId: String, argumentsFragment: String): String = event("response.output_item.added") {
        put("output_index", 1)
        put("item", buildJsonObject {
            put("id", "tool_$callId"); put("type", "function_call"); put("call_id", callId)
            put("name", "read_file"); put("status", "in_progress"); put("arguments", "")
        })
    } + event("response.function_call_arguments.delta") {
        put("item_id", "tool_$callId"); put("output_index", 1); put("delta", argumentsFragment)
    }

    fun finalText(text: String): String = event("response.output_text.done") {
        textAddress()
        put("text", text)
    } + event("response.content_part.done") {
        textAddress()
        put("part", buildJsonObject { put("type", "output_text"); put("text", text) })
    } + event("response.output_item.done") {
        put("output_index", 0); put("item", message(text))
    } + completed(message(text))

    fun finalTool(callId: String, path: String): String =
        completed(buildJsonObject {
            put("id", "tool_$callId"); put("type", "function_call"); put("call_id", callId)
            put("name", "read_file"); put("status", "completed")
            put("arguments", buildJsonObject { put("path", path) }.toString())
        })

    private fun message(text: String) = buildJsonObject {
        put("id", messageId); put("type", "message"); put("role", "assistant"); put("status", "completed")
        put("content", buildJsonArray {
            add(buildJsonObject { put("type", "output_text"); put("text", text) })
        })
    }

    private fun JsonObjectBuilder.textAddress() {
        put("item_id", messageId); put("output_index", 0); put("content_index", 0)
    }

    private fun completed(vararg items: JsonObject) = event("response.completed") {
        put("response", buildJsonObject {
            put("id", responseId); put("status", "completed"); put("output", JsonArray(items.toList()))
        })
    }

    private fun event(type: String, fields: JsonObjectBuilder.() -> Unit) =
        "event: $type\ndata: ${buildJsonObject {
            put("type", type); put("sequence_number", ++sequence); fields()
        }}\n\n"
}

private fun <T> LinkedBlockingQueue<T>.awaitItem(): T =
    checkNotNull(poll(5, TimeUnit.SECONDS)) { "No expected event from the offline stream" }

class StudioLiveStreamIntegrationTest {
    private val allowed = setOf("read_file")

    @Test fun publishesARealBodyFragmentWhileTheSseWriterStillWithholdsCompletion() = runBlocking {
        val pipe = Pipe(8192)
        val writer = pipe.sink.buffer()
        val update = LinkedBlockingQueue<StudioVisibleTextEvent>()
        val wire = LiveTestSse("before_completion")
        val answer = "首段已经到达，仍在生成。"
        val receiving = async(Dispatchers.IO) {
            receive(1L, pipe.source.buffer(), update::add)
        }
        try {
            assertEquals(StudioVisibleTextEvent.Started(1L), update.awaitItem())
            writer.writeUtf8(wire.opened() + wire.startText() +
                wire.privateReasoning("PRIVATE_REASONING_FIXTURE") + wire.text(answer)).flush()
            assertEquals(StudioVisibleTextEvent.Text(1L, answer), update.awaitItem())
            assertFalse("The writer has not supplied a terminal frame", receiving.isCompleted)
            writer.writeUtf8(wire.finalText(answer)).flush()
            val output = receiving.await().single().jsonObject
            assertEquals(answer, output.getValue("content").jsonArray.single().jsonObject
                .getValue("text").jsonPrimitive.content)
            assertEquals(StudioVisibleTextEvent.Finished(1L, true), update.awaitItem())
            assertNull(update.poll())
        } finally {
            writer.close()
            receiving.cancel()
        }
    }

    @Test fun retriesAProjectStreamWithoutReplayingPartialTextOrDispatchingHalfATool() = runBlocking {
        val events = mutableListOf<StudioVisibleTextEvent>()
        val requests = mutableListOf<JsonObject>()
        val dispatched = mutableListOf<Pair<String, JsonObject>>()
        val interrupted = LiveTestSse("discard")
        val tool = LiveTestSse("tool")
        val complete = LiveTestSse("reply")
        val path = "sample.txt"
        val answer = "新的、完整的最终正文。"
        val engine = AahEngine { payload ->
            requests.add(payload)
            val wire = when (requests.size) {
                1 -> interrupted.opened() + interrupted.startText() + interrupted.text("旧正文不可进入重试") +
                    interrupted.startTool("half", """{"path":"sam""")
                2 -> tool.opened() + tool.startTool("once", """{"path":"sample.txt"}""") +
                    tool.finalTool("once", path)
                3 -> complete.opened() + complete.startText() + complete.text(answer) +
                    complete.finalText(answer)
                else -> error("Unexpected request")
            }
            try {
                receive(requests.size.toLong(), okio.Buffer().writeUtf8(wire), events::add)
            } catch (failure: ResponsesStreamException) {
                throw AahRequestFailure(RelayFailure.stream(failure.issue).status)
            }
        }
        val outcome = engine.run(aahTestTurn(mode = TaskMode.PROJECT, toolNames = allowed) { name, args ->
            dispatched.add(name to args)
            buildJsonObject {
                put("success", true)
                put("contentItems", buildJsonArray {
                    add(buildJsonObject { put("type", "inputText"); put("text", "read-once-receipt") })
                })
            }
        })
        assertEquals(RunResult("completed", answer), outcome)
        assertEquals(3, requests.size)
        assertFalse(requests.drop(1).any { it.toString().contains("旧正文不可进入重试") || it.toString().contains("\"half\"") })
        assertTrue("read-once-receipt" in requests[2].toString())
        assertEquals(listOf("read_file" to buildJsonObject { put("path", path) }), dispatched)
        assertEquals(listOf(
            StudioVisibleTextEvent.Started(1L),
            StudioVisibleTextEvent.Text(1L, "旧正文不可进入重试"),
            StudioVisibleTextEvent.Finished(1L, false),
            StudioVisibleTextEvent.Started(2L),
            StudioVisibleTextEvent.Finished(2L, true),
            StudioVisibleTextEvent.Started(3L),
            StudioVisibleTextEvent.Text(3L, answer),
            StudioVisibleTextEvent.Finished(3L, true),
        ), events)
    }

    private fun receive(
        id: Long,
        source: okio.BufferedSource,
        onEvent: (StudioVisibleTextEvent) -> Unit,
    ): JsonArray {
        var accepted = false
        var now = 0L
        val projection = StudioVisibleTextPreview(id, emptyList(), onEvent) { now += 50_000_000L; now }
        projection.start()
        try {
            return readResponsesEvents(source, allowed, 128_000, visibleText = projection) {}.also {
                accepted = true
            }
        } finally {
            projection.finish(accepted)
        }
    }
}
