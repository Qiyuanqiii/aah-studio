package dev.aah

import dev.aah.DualEngineDeviceTest.Companion.KOTLIN_SOURCE
import dev.aah.DualEngineDeviceTest.Companion.MAIN
import dev.aah.DualEngineDeviceTest.Companion.TEST
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

/** Protocol control only. No responses from this interceptor are counted as live model results. */
internal class EngineReplay(scenario: String, private val marker: String, private val enabled: Set<String>) : Interceptor {
    private var round = 0
    private val calls = when (scenario) {
        "read" -> listOf("read_file" to JSONObject().put("path", MAIN))
        "rebuild" -> listOf("test_project" to JSONObject(), "build_apk" to JSONObject())
        "apk" -> listOf(
            "read_file" to JSONObject().put("path", RECOVERY_COUNTER_PATH),
            "read_file" to JSONObject().put("path", RECOVERY_TEST_PATH),
            "replace_in_file" to JSONObject().put("path", RECOVERY_COUNTER_PATH)
                .put("old_text", RECOVERY_BEFORE).put("new_text", RECOVERY_AFTER),
            "build_apk" to JSONObject(),
        )
        "java" -> listOf(
            "read_source" to JSONObject(),
            "patch_source" to JSONObject().put("old_text", "subtotal + discount").put("new_text", "subtotal - discount"),
            "compile_test" to JSONObject(),
        )
        else -> listOf(
            "read_file" to JSONObject().put("path", MAIN),
            "read_file" to JSONObject().put("path", TEST),
            "write_file" to JSONObject().put("path", MAIN)
                .put("content", KOTLIN_SOURCE.replace("points + penalty", "(points - penalty).coerceAtLeast(0)")),
            "compile_test" to JSONObject(),
        )
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val payload = JSONObject(Buffer().apply { requireNotNull(request.body).writeTo(this) }.readUtf8())
        val tools = payload.getJSONArray("tools")
        val input = payload.getJSONArray("input")
        if (request.url.host != "fixture.invalid" || !payload.getBoolean("stream") || payload.getBoolean("store") ||
            (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet() != enabled ||
            round > calls.size || (round > 0 && (0 until input.length()).none {
                input.getJSONObject(it).let { item ->
                    item.optString("type") == "function_call_output" && item.optString("call_id") == "call_$round"
                }
            })) throw IOException("Unexpected replay request")
        val call = calls.getOrNull(round++)
        val item = if (call != null) JSONObject().put("type", "function_call").put("id", "fc_$round")
            .put("call_id", "call_$round").put("name", call.first).put("arguments", call.second.toString())
        else JSONObject().put("type", "message").put("id", "msg_$round").put("role", "assistant")
            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", marker)
                .put("annotations", JSONArray())))
        return eventStream(request, item, round)
    }
}

internal fun eventStream(request: okhttp3.Request, item: JSONObject, round: Int, incomplete: Boolean = false): Response {
    fun event(type: String, data: JSONObject) = "event: $type\ndata: " + data.put("type", type) + "\n\n"
    fun response(status: String, output: JSONArray) = JSONObject().put("object", "response").put("id", "resp_$round")
        .put("model", "replay").put("status", status).put("output", output).put("created_at", 1)
    val terminal = response(if (incomplete) "incomplete" else "completed", JSONArray().put(item))
    if (incomplete) terminal.put("incomplete_details", JSONObject().put("reason", "max_output_tokens"))
    val body = event("response.created", JSONObject().put("response", response("in_progress", JSONArray()))) +
        event("response.output_item.added", JSONObject().put("output_index", 0)
            .put("item", JSONObject(item.toString()).put("status", "in_progress"))) +
        event("response.output_item.done", JSONObject().put("output_index", 0).put("item", item)) +
        event(if (incomplete) "response.incomplete" else "response.completed", JSONObject().put("response", terminal))
    return Response.Builder().request(request).code(200).message("OK").protocol(Protocol.HTTP_1_1)
        .body(body.toResponseBody("text/event-stream".toMediaType())).build()
}
