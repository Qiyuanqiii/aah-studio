package dev.aah.lab

import java.security.MessageDigest
import kotlinx.serialization.json.*
import org.junit.Test

/** Optional host-only replay. Never opens a transport or dispatches a tool. */
class AahExcerptReplayProbe {
    private fun run(name: String, route: String, sizes: List<Int>, decision: Boolean = false) {
        val names = listOf("read_file", STUDIO_ASK_USER_QUESTION)
        val specs = names.map {
            buildJsonObject {
                put("name", it)
                put("description", "fixture")
                put("inputSchema", buildJsonObject { put("type", "object") })
            }
        }
        val model = when (route) {
            "plan" -> "fixture"
            "flash" -> "deepseek-flash"
            else -> "deepseek-v4-pro"
        }
        val turn = AgentTurn(model, TaskMode.CODE, "Answer the local fixture.", "synthetic user task",
            specs, emptyList(), null, accepts = { n, _ -> n in names },
            dispatch = { _, _ -> error("No dispatch or provider calls in this probe") })
        val history = AahResponses(turn)
        val digest = MessageDigest.getInstance("SHA-256")
        for (i in 0..sizes.size) {
            val measured = history.measuredRequest()
            val request = measured.body
            check(measured.wireBytes == request.wireBytes())
            val wire = (if (route == "plan") chatGptRequest(request, model, names.toSet()) else request.toString())
                .toByteArray(Charsets.UTF_8)
            check(wire.size <= MAX_MODEL_REQUEST_BYTES)
            val replay = request.getValue("input").jsonArray.map { it.jsonObject }
            fun ids(type: String) = replay.filter { it["type"] == JsonPrimitive(type) }.map { it.getValue("call_id") }
            val calls = ids("function_call")
            check(calls == ids("function_call_output"))
            if (decision && i > 0) check(JsonPrimitive("call0") in calls)
            if (i > 0) check(JsonPrimitive("call" + (i - 1)) in calls)
            val size = wire.size
            digest.update(byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(),
                (size ushr 8).toByte(), size.toByte()))
            digest.update(wire)
            if (i == sizes.size) break
            val function = buildJsonObject {
                put("type", "function_call")
                put("call_id", "call$i")
                put("name", if (i == 0 && decision) names[1] else names[0])
                put("arguments", "{}")
            }
            val accepted = history.accept(JsonArray(listOf(function))).calls.single()
            val data = if (name == "large-filtered") {
                "中\u0000🌏\\\"\u0085".repeat(sizes[i] / 8) + i
            } else ('A'.code + i % 26).toChar().toString().repeat(sizes[i])
            history.record(accepted, buildJsonObject {
                put("success", i % 4 != 3)
                put("contentItems", buildJsonArray { add(buildJsonObject { put("text", data) }) })
            })
        }
        println(listOf("AAH_REPLAY", name, route, sizes.size + 1,
            digest.digest().joinToString("") { "%02x".format(it) }).joinToString("\t"))
    }

    @Test fun replay() {
        for (route in listOf("flash", "pro", "plan")) {
            run("light", route, List(23) { 8192 })
            run("constant", route, List(23) { 40 * 1024 })
            run("variable", route, List(23) { listOf(12, 24, 40, 72, 17, 60)[it % 6] * 1024 })
            run("pinned", route, List(23) { if (it == 0) 3 * 1024 else 45 * 1024 }, true)
            run("large-filtered", route, List(7) { 800 * 1024 })
        }
    }
}
