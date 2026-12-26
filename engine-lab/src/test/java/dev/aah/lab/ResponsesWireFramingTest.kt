package dev.aah.lab

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okio.Buffer
import okio.ForwardingSource
import okio.Pipe
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ResponsesWireFramingTest {
    private val output = """[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"收到"}]}]"""
    private val data = """data: {"type":"response.completed","response":{"output":$output}}"""

    @Test fun receivesCrOnlyAndBomPrefixedResponsesOverHttp() {
        MockWebServer().use { server ->
            val client = OkHttpClient()
            for ((bom, eol) in listOf("" to "\r", "\uFEFF" to "\n", "\uFEFF" to "\r\n")) {
                val wire = bom + data + eol + eol
                server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setChunkedBody(wire, 1))
                client.newCall(Request.Builder().url(server.url("/responses")).build()).execute().use { http ->
                    val lines = mutableListOf<String>()
                    val items = readResponsesEvents(http.body!!.source(), emptySet(),
                        8_192) { lines += it }
                    assertEquals(output, items.toString())
                    // The pass-through relay must also give the downstream decoder clean LF-delimited fields.
                    assertEquals(listOf(data, ""), lines)
                }
            }
        }
    }

    @Test fun crTerminatedCompletionDoesNotWaitForTheServerToCloseOrSendAnotherByte() {
        val pipe = Pipe(8192)
        val worker = Executors.newSingleThreadExecutor()
        val wire = "$data\r\r"
        try {
            val result = worker.submit<String> {
                readResponsesEvents(pipe.source.buffer(), emptySet(), 8_192) {}.toString()
            }
            pipe.sink.write(Buffer().writeUtf8(wire), wire.toByteArray().size.toLong())
            assertEquals(output, result.get(3, TimeUnit.SECONDS))
        } finally {
            pipe.sink.close()
            worker.shutdownNow()
        }
    }

    @Test fun countsDelimiterAndBomBytesAndStripsTheBomOnlyAtStreamStart() {
        val wire = "\uFEFF:开头\r\n\uFEFFdata: not-a-field\r\n\r\n$data\r\r"
        val size = wire.toByteArray().size.toLong()
        assertEquals(output, readResponsesEvents(Buffer().writeUtf8(wire), emptySet(), size) {}.toString())
        val failure = assertThrows(ResponsesStreamException::class.java) {
            readResponsesEvents(Buffer().writeUtf8(wire), emptySet(), size - 1) {}
        }
        assertEquals(ResponsesStreamIssue.BYTE_LIMIT, failure.issue)
    }

    @Test fun splitCrLfAfterALongLineAndConsecutiveEmptyFramesPreserveFirstOutputTime() {
        val comment = ":" + "x".repeat(16_382)
        val delta = """data: {"type":"response.output_text.delta","delta":"好"}"""
        val wire = comment + "\r\n" + "\r".repeat(8192) + "$delta\r\r$data\r\r"
        val source = object : ForwardingSource(Buffer().writeUtf8(wire)) {
            override fun read(sink: Buffer, byteCount: Long) = super.read(sink, minOf(byteCount, 8192L))
        }.buffer()
        val times = listOf(30_000_000L, 100_000_000L).iterator()
        val reports = mutableListOf<ResponsesUsage>()
        var empty = 0
        val items = readResponsesEvents(source, emptySet(), wire.toByteArray().size.toLong(),
            usageDetails = reports::add, nanoTime = times::next, requestStartNanos = 10_000_000L) {
            if (it.isEmpty()) empty++
        }
        assertEquals(output, items.toString())
        assertEquals(8194, empty)
        assertEquals(20L, reports.single().firstOutputMs)
    }
}
