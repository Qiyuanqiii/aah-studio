package dev.aah

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class EngineRequestSamplesTest {
    private fun timed(stream: String, chunk: Long = 8192, completed: Boolean = true): Boolean {
        val samples = EngineRequestSamples()
        val client = OkHttpClient.Builder().addInterceptor(samples).addInterceptor { chain ->
            val source = object : ForwardingSource(Buffer().writeUtf8(stream)) {
                override fun read(sink: Buffer, byteCount: Long) = super.read(sink, minOf(chunk, byteCount))
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(source.buffer().asResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        client.newCall(Request.Builder().url("http://localhost/fixture").build()).execute().use {
            assertArrayEquals(stream.toByteArray(), it.body!!.bytes())
        }
        samples.usage(10, null, completed)
        return !samples.json().getJSONObject(0).isNull("firstOutputMs")
    }

    @Test fun semanticDeltaCanSpanSeveralDataLinesOrReads() {
        for (ending in listOf("\n", "\r", "\r\n")) for (chunk in listOf(1L, 8192L)) {
            for (type in listOf("output_text", "reasoning_text", "reasoning_summary_text", "function_call_arguments")) {
                val stream = listOf("\uFEFF: comment", "event: response.$type.delta",
                    "data: {\"type\":\"response.$type.delta\",", "data: \"delta\":\"首段\"}", "", "").joinToString(ending)
                assertTrue("$type $chunk", timed(stream, chunk))
            }
        }
    }

    @Test fun framingAndCompletionGateTheSample() {
        val delta = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"hello\"}\n"
        val end = "data: {\"type\":\"response.completed\"}\n\n"
        assertTrue(timed(delta + "\n"))
        assertFalse(timed(delta)) // Unfinished event.
        assertFalse(timed(end + delta + "\n")) // One read may include bytes after the terminal event.
        assertFalse(timed(delta + "\n", completed = false))
        val large = delta.replace("hello", "a".repeat(520 * 1024)) + "\n"
        assertFalse(timed(large + delta + "\n")) // Unknown first frame, not the later short delta.
        assertFalse(timed(delta.replace("hello", "") + "\n"))
        assertFalse(timed(delta.replace("output_text", "unrelated") + "\n"))
    }
}
