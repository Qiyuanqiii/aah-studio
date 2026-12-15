package dev.aah.lab

import java.util.IdentityHashMap
import kotlinx.serialization.json.*

/**
 * Run-only projection. A committed checkpoint belongs immediately before its validated
 * assistant batch, never between a tool call and its receipt. Neither the durable task
 * history nor the execution ledger receives these optional messages.
 */
internal class FlashCheckpoints {
    private val before = IdentityHashMap<JsonObject, JsonObject>()
    private var pending: JsonObject? = null
    private var enabled = true
    private var extraBytes = 0
    private var fixedBytes: Int? = null
    private val sizes = IdentityHashMap<JsonObject, Int>()

    fun project(tools: JsonArray, rules: JsonObject, input: List<JsonObject>, snapshot: (Boolean) -> JsonObject): JsonArray? {
        pending = null // A transport retry must not commit its failed predecessor's reading.
        if (!enabled) return null
        // Keep optional checkpoints out of the last 32 KiB. Never evict a real item for them.
        val fixed = fixedBytes ?: (tools.bytes() + rules.bytes()).also { fixedBytes = it }
        val size = fixed + extraBytes + input.sumOf { sizes.getOrPut(it) { it.bytes() } }
        val current = snapshot(before.isEmpty())
        if (size + current.bytes() > 480 * 1024 || extraBytes > 4 * 1024) {
            enabled = false
            before.clear()
            sizes.clear()
            return null
        }
        pending = current
        return buildJsonArray {
            add(rules)
            for (item in input) {
                before[item]?.let { add(it) }
                add(item)
            }
            add(current)
        }
    }

    fun commit(first: JsonObject?) {
        val accepted = pending ?: return
        pending = null
        if (first == null) return // Replayed call with no new output.
        before[first] = accepted
        extraBytes += accepted.bytes()
    }

    private fun JsonElement.bytes() = toString().toByteArray(Charsets.UTF_8).size + 1
}
