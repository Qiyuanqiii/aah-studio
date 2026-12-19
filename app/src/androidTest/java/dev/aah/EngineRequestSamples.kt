package dev.aah

import android.os.SystemClock
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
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
            private val line = Buffer()
            private var observing = true
            override fun read(sink: Buffer, byteCount: Long): Long {
                val offset = sink.size
                val count = super.read(sink, byteCount)
                if (!observing || count <= 0) return count
                val received = SystemClock.elapsedRealtimeNanos()
                if (line.size + count > 512 * 1024) {
                    observing = false
                    line.clear()
                    return count
                }
                sink.copyTo(line, offset, count)
                while (line.indexOf(10.toByte()) >= 0) {
                    val data = line.readUtf8LineStrict()
                    if (!data.startsWith("data:") || !data.contains(".delta")) continue
                    val event = runCatching { JSONObject(data.substring(5)) }.getOrNull() ?: continue
                    if (event.optString("type") in deltaTypes && (event.opt("delta") as? String)?.isNotEmpty() == true) {
                        call.firstMs = (received - start) / 1_000_000L
                        observing = false
                        line.clear()
                        break
                    }
                }
                return count
            }
        }.buffer()
        return response.newBuilder().body(object : ResponseBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun source() = timed
        }).build()
    }

    private companion object {
        val deltaTypes = setOf("response.output_text.delta", "response.reasoning_text.delta",
            "response.reasoning_summary_text.delta", "response.function_call_arguments.delta")
    }
}
