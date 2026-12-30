package dev.aah.lab

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A bounded replay window, separate from the execution ledger and durable conversation. */
internal class AahRequestHistory(restored: List<JsonObject>) {
    private class Block(val required: Boolean = false, val decisions: Set<String> = emptySet()) {
        val items = mutableListOf<JsonObject>()
        var bytes = 0
            private set

        fun add(item: JsonObject) {
            items += item
            // Count immutable items once, including their separator. The envelope accounts
            // for the missing first comma when there is no developer prefix.
            bytes += item.wireBytes() + 1
        }

        fun excerptOutputs() = Block(required, decisions).also { block ->
            for (item in items) {
                val id = (item["call_id"] as? JsonPrimitive)?.content
                val text = (item["output"] as? JsonPrimitive)?.content
                if (id !in decisions && item["type"] == JsonPrimitive("function_call_output") &&
                    text != null && text.length > 1024) {
                    block.add(JsonObject(item + ("output" to JsonPrimitive(memoryExcerpt(text, 1024)))))
                } else block.add(item)
            }
        }
    }

    private val blocks = mutableListOf<Block>()
    private val receipts = mutableListOf<String>()
    private var shortened = false

    init {
        // Studio restores complete exchanges, then (on restart) the original user task and
        // checkpoint pairs. The continuation prompt alone does not contain that original task.
        val lastUser = restored.indexOfLast { it["role"] == JsonPrimitive("user") }
        val lastAssistant = restored.indexOfLast { it["role"] == JsonPrimitive("assistant") }
        for ((index, item) in restored.withIndex()) {
            if (index == lastUser && lastUser > lastAssistant) {
                user(item)
            } else {
                if (blocks.lastOrNull()?.required != false || item["role"] == JsonPrimitive("user")) blocks += Block()
                blocks.last().add(item)
            }
        }
    }

    fun user(item: JsonObject) {
        blocks += Block(required = true).apply { add(item) }
    }

    fun batch(items: List<JsonObject>, calls: Collection<AahCall>) {
        if (items.isEmpty()) return
        val decisions = calls.filter { it.name == STUDIO_ASK_USER_QUESTION || it.name == STUDIO_REQUEST_PLAN_REVIEW }
            .map { it.id }.toSet()
        blocks += Block(required = decisions.isNotEmpty(), decisions).apply { items.forEach(::add) }
    }

    fun record(name: String, success: Boolean, output: JsonObject) {
        blocks.last().add(output)
        // Only registered names and observed status, never arguments, model text or tool data.
        receipts += name + if (success) ":returned" else ":failed"
    }

    private fun notice() = buildString {
        append(" Some history was shortened to fit the request. Check current state for missing details. ")
        append("Do not repeat completed actions. ")
        if (receipts.isNotEmpty()) {
            append("Tool receipts are not task or test verification. ")
            append("Tool return statuses this turn, in order: ${receipts.joinToString()}.")
        }
    }

    data class Window(val items: List<JsonObject>, val notice: String, val itemBytes: Int)

    // Measuring the mandatory envelope may take several passes. Only the final
    // window may be projected or acquire a pending developer checkpoint.
    fun fit(
        limit: Int, log: (String) -> Unit, projected: ProjectedInputBudget? = null,
        envelopeBytes: (String) -> Int,
    ): Window {
        val deltas = HashMap<Block, Int>()
        fun delta(block: Block): Int = if (projected == null) 0 else deltas.getOrPut(block) {
            block.items.sumOf(projected.itemDelta)
        }
        var extra = 0L
        var extraDelta = 0L
        var required = 0L
        var requiredDelta = 0L
        for (block in blocks) {
            if (block.required) {
                required += block.bytes
                requiredDelta += delta(block)
            } else {
                extra += block.bytes
                extraDelta += delta(block)
            }
        }
        var hint = if (shortened) notice() else ""
        var fixed = envelopeBytes(hint)
        fun fits(optional: Long, optionalDelta: Long): Boolean {
            val flat = fixed + required + optional
            return flat <= limit && (projected == null || flat + requiredDelta + optionalDelta <= projected.limit)
        }
        if (!fits(extra, extraDelta)) {
            if (!shortened) {
                hint = notice()
                fixed = envelopeBytes(hint)
            }
            // A single user decision can arrive alongside many large reads. Pin the actual
            // decision and all call arguments, not the full text of every unrelated result.
            if (!fits(0, 0) && blocks.any { it.decisions.isNotEmpty() }) {
                blocks.replaceAll { block ->
                    if (block.decisions.isEmpty()) block else block.excerptOutputs().also { excerpt ->
                        required += excerpt.bytes - block.bytes
                        requiredDelta += delta(excerpt) - delta(block)
                    }
                }
            }
            if (!fits(0, 0)) throw AahRequestFailure(413,
                "本地模型请求保留必要输入后仍超过 512 KiB，未发送。请缩短任务或减小附件。",
                localInputTooLarge = true)

            // Compact in a single forward pass. Once a block leaves, neither its bytes nor
            // its provider namespace counts. Keep newer complete exchanges in order.
            val keep = ArrayList<Block>(blocks.size)
            for (block in blocks) {
                if (block.required || fits(extra, extraDelta)) {
                    keep += block
                } else {
                    extra -= block.bytes
                    extraDelta -= delta(block)
                    if (extra == 0L) {
                        val excerpt = block.excerptOutputs()
                        if (fits(excerpt.bytes.toLong(), delta(excerpt).toLong())) keep += excerpt
                    }
                }
            }
            blocks.clear()
            blocks.addAll(keep)
            if (!shortened) log("已在本地精简模型上下文，保留任务和工具执行记录")
            shortened = true
        }
        return Window(blocks.flatMap { it.items }, hint, blocks.sumOf { it.bytes })
    }
}
