package dev.aah.lab

import kotlinx.serialization.json.*

/** Compiled once. Loaded with each revision's production classes, never a real transport. */
object AahExcerptAssemblyEntry {
    private val names = setOf("read_file")
    private val turn = AgentTurn(
        "fixture", TaskMode.CODE, "rules", "synthetic task",
        listOf(buildJsonObject {
            put("name", "read_file")
            put("description", "fixture")
            put("inputSchema", buildJsonObject { put("type", "object") })
        }),
        emptyList(), null, accepts = { _, _ -> true }, dispatch = { _, _ -> error("offline probe") },
    )
    private val output = JsonArray(listOf(buildJsonObject {
        put("type", "function_call")
        put("call_id", "one")
        put("name", "read_file")
        put("arguments", "{}")
    }))

    @JvmStatic fun actual(text: String): String {
        val session = AahResponses(turn)
        val accepted = session.accept(output).calls.single()
        session.record(accepted, buildJsonObject {
            put("success", true)
            put("contentItems", buildJsonArray { add(buildJsonObject { put("text", text) }) })
        })
        return chatGptRequest(session.measuredRequest().body, "fixture", names)
    }
}
