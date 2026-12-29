package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Keep an MCP result parseable when the workflow wraps its serialized JSON in another JSON string. */
internal fun mcpResultReceipt(
    structured: JsonObject?, hadStructured: Boolean, text: List<JsonPrimitive>,
    unsupported: Int, truncated: Boolean, workflow: Boolean,
): String {
    fun render(data: JsonObject?, items: List<JsonPrimitive>, cut: Boolean) = buildJsonObject {
        if (data != null) put("structured_content", data)
        if (workflow && hadStructured && data == null) put("structured_content_omitted", true)
        put("content", JsonArray(items))
        if (unsupported > 0) put("omitted_content_items", unsupported)
        if (cut) put("truncated", true)
        put("untrusted", true)
    }.toString()

    val full = render(structured, text, truncated)
    if (!workflow || full.workflowStringBytes() <= MAX_PROJECT_RESULT_BYTES) return full

    // Never return a partial structured object. Reserve all metadata and the empty array before filling it.
    var data = structured
    fun contentBudget() = MAX_PROJECT_RESULT_BYTES - render(data, emptyList(), true).workflowStringBytes()
    var budget = contentBudget()
    if (budget < 0) {
        data = null
        budget = contentBudget()
    }
    val kept = mutableListOf<JsonPrimitive>()
    for (item in text) {
        val comma = if (kept.isEmpty()) 0 else 1
        val cost = item.toString().workflowStringBytes() + comma
        if (cost <= budget) {
            kept += item
            budget -= cost
            continue
        }
        // Only one item needs searching. Count the quoted prefix again, including both levels of escaping.
        val value = item.content
        fun prefix(n: Int) = JsonPrimitive(value.take(n).trimEnd(Char::isHighSurrogate))
        var lo = 0
        var hi = value.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (prefix(mid).toString().workflowStringBytes() + comma <= budget) lo = mid else hi = mid - 1
        }
        prefix(lo).takeIf { it.content.isNotEmpty() }?.let(kept::add)
        break
    }
    return render(data, kept, true)
}
