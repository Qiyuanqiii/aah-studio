package dev.aah

import android.os.SystemClock
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import okio.ForwardingSource
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject

/** One serial provider per measured turn. Use exactly the same clock on both APK versions. */
internal class EngineRequestSamples : Interceptor {
    private class Sample {
        var input: Long? = null
        var cached: Long? = null
        var firstMs: Long? = null
        var completed = false
    }

    private val calls = mutableListOf<Sample>()

    // Called by the production usage parser, so malformed reports are excluded by the same rules as the UI.
    @Synchronized fun usage(input: Long?, cached: Long?, completed: Boolean) {
        val row = calls.lastOrNull() ?: return
        row.input = input
        row.cached = cached
        row.completed = completed
    }

    @Synchronized fun json() = JSONArray().apply {
        for (row in calls) put(JSONObject()
            .put("inputTokens", row.input ?: JSONObject.NULL)
            .put("cachedTokens", row.cached ?: JSONObject.NULL)
            .put("firstOutputMs", row.firstMs?.takeIf { row.completed } ?: JSONObject.NULL)
            .put("completed", row.completed))
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val call = Sample()
        synchronized(this) { calls.add(call) }
        val start = SystemClock.elapsedRealtimeNanos()
        val response = chain.proceed(chain.request())
        val body = response.body ?: return response
        if (!response.isSuccessful) return response
        // Observe consumed bytes only. Never delay the first token by pre-reading or logging the stream.
        val timed = object : ForwardingSource(body.source()) {
            private val observer = FirstDeltaObserver { received ->
                call.firstMs = (received - start) / 1_000_000L
            }
            override fun read(sink: Buffer, byteCount: Long): Long {
                val offset = sink.size
                val count = super.read(sink, byteCount)
                if (count > 0 && !observer.done) observer.accept(sink, offset, count, SystemClock.elapsedRealtimeNanos())
                return count
            }
        }.buffer()
        return response.newBuilder().body(object : ResponseBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun source() = timed
        }).build()
    }

    // The response body may split a UTF-8 character, a data line or an event across reads,
    // or deliver several complete events at once. Never consume bytes from the caller's sink.
    private class FirstDeltaObserver(private val sample: (Long) -> Unit) {
        private val line = Buffer()
        private val data = StringBuilder()
        private var frameBytes = 0L
        private var afterCR = false
        private var firstLine = true
        var done = false
            private set

        fun accept(bytes: Buffer, offset: Long, count: Long, received: Long) {
            var pos = offset
            val limit = pos + count
            while (pos < limit && !done) {
                if (afterCR) {
                    afterCR = false
                    if (bytes[pos] == 10.toByte()) { pos++; continue }
                }
                val end = bytes.indexOfElement(lineEnds, pos).let { if (it < 0) limit else it }
                val size = end - pos
                frameBytes += size
                if (frameBytes > sampleLimit) {
                    // The uninspected event might itself be the first delta: never time a later one.
                    done = true
                    line.clear()
                    data.setLength(0)
                    return
                }
                bytes.copyTo(line, pos, size)
                if (end == limit) break
                afterCR = bytes[end] == 13.toByte()
                pos = end + 1
                if (line.size == 0L) {
                    finishFrame(received)
                    data.setLength(0)
                    frameBytes = 0
                } else {
                    val text = line.readUtf8().let { if (firstLine) it.removePrefix("\uFEFF") else it }
                    if (text.startsWith("data:")) data.append(text.substring(5).removePrefix(" ")).append('\n')
                    frameBytes++
                }
                firstLine = false
            }
        }

        private fun finishFrame(received: Long) {
            if (data.isEmpty()) return
            val event = try { JSONObject(data.toString()) } catch (_: org.json.JSONException) { return }
            when (event.optString("type")) {
                in deltaTypes -> if ((event.opt("delta") as? String)?.isNotEmpty() == true) {
                    done = true
                    sample(received)
                }
                "response.completed", "response.incomplete", "response.failed", "error" -> done = true
            }
        }
    }

    private companion object {
        val lineEnds = "\r\n".encodeUtf8()
        const val sampleLimit = 512 * 1024L
        val deltaTypes = setOf("response.output_text.delta", "response.reasoning_text.delta",
            "response.reasoning_summary_text.delta", "response.function_call_arguments.delta")
    }
}
