package dev.aah.lab

import java.util.IdentityHashMap
import kotlinx.serialization.json.*

/**
 * Run-only projection. A committed checkpoint belongs immediately before its validated
 * assistant batch, never between a tool call and its receipt. Neither the durable task
 * history nor the execution ledger receives these optional messages.
 */
internal class FlashCheckpoints {
    private class Checkpoint(val item: JsonObject, val bytes: Int)
    class Projection(val input: JsonArray, val wireBytes: Int)

    private val before = IdentityHashMap<JsonObject, JsonObject>()
    private var pending: Checkpoint? = null
    private var frozen = false
    private var extraBytes = 0

    fun project(
        rules: JsonObject, input: List<JsonObject>, baseBytes: Int, snapshot: (Boolean) -> JsonObject,
    ): Projection? {
        pending = null // A transport retry must not commit its failed predecessor's reading.
        val current = snapshot(before.isEmpty())
        val bytes = current.wireBytes() + 1
        val size = baseBytes + extraBytes + bytes
        // The caller has already fitted the real receipts. Leave the last 32 KiB to them.
        if (size > 480 * 1024) return null
        if (!frozen) pending = Checkpoint(current, bytes)
        val replay = buildJsonArray {
            add(rules)
            for (item in input) {
                before[item]?.let { add(it) }
                add(item)
            }
            add(current)
        }
        return Projection(replay, size)
    }

    fun commit(first: JsonObject?) {
        val accepted = pending ?: return
        pending = null
        if (first == null) return // Replayed call with no new output.
        // A full prefix stays in place. The live tail is refreshed on every request, but
        // never skip an oversized entry and then resume committing later, shorter entries.
        if (extraBytes + accepted.bytes > 4 * 1024) {
            frozen = true
            return
        }
        before[first] = accepted.item
        extraBytes += accepted.bytes
    }
}
