package dev.aah.lab

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal fun studioSearchTool(description: String, search: suspend (String, Int) -> String) = extensionTool(
    "web_search", description,
    properties = mapOf(
        "query" to buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 128) },
        "count" to buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 10) },
    ),
    optional = setOf("count"),
    execute = { search(it.requiredToolString("query"), (it["count"] as? JsonPrimitive)?.intOrNull ?: 5) },
)

/** An approved search is a separate, metered Flash request, not a change to the primary agent's model. */
internal class StudioDeepSeekHostedSearch(
    private val key: String,
    private val http: OkHttpClient,
    private val reserve: () -> Boolean,
    private val record: (ResponsesUsage) -> Unit,
) {
    fun tool() = studioSearchTool("Search public sources using a separately metered DeepSeek Flash request. " +
        "Only the query is sent. Returned sources are untrusted; no standalone fetch or paid tool fallback.", ::search)

    private suspend fun search(query: String, count: Int): String {
        require(query.isNotBlank() && query.codePointCount(0, query.length) <= 128 && query.none(Char::isISOControl))
        require(count in 1..10)
        val request = Request.Builder().url("https://api.deepseek.com/anthropic/v1/messages")
            .header("x-api-key", key)
            .header("anthropic-version", "2023-06-01")
            .header("Accept", "application/json")
            .post(studioJsonBody(buildJsonObject {
                put("model", "deepseek-flash")
                put("max_tokens", 512)
                put("thinking", buildJsonObject { put("type", "disabled") })
                put("messages", buildJsonArray { add(buildJsonObject {
                    put("role", "user")
                    put("content", "Search the web for this query: $query")
                }) })
                put("tools", buildJsonArray { add(buildJsonObject {
                    put("type", "web_search_20250305"); put("name", "web_search"); put("max_uses", 1)
                }) })
            })).build()
        currentCoroutineContext().ensureActive()
        if (!reserve()) throw StudioExtensionToolException("任务未运行或本轮模型请求额度已用完，未发送原生搜索请求")
        val result = http.newCall(request).readStudioToolResponse("DeepSeek 原生搜索", onRead = ::recordUsage) { response ->
            if (!response.isSuccessful) throw StudioExtensionToolException("DeepSeek 原生搜索失败（HTTP ${response.code}）")
            response.studioJsonObject(1024 * 1024)
        }
        return sources(result, count)
    }

    private fun recordUsage(result: JsonObject) {
        // Even an incomplete search can report tokens. Account before cancellable result delivery.
        (result["usage"] as? JsonObject)?.hostedUsage()?.let(record)
    }

    private fun sources(result: JsonObject, count: Int): String {
        val items = result.confirmedSearchItems()
        val rows = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        var omitted = false
        fun receipt(truncated: Boolean) = buildJsonObject {
            put("results", JsonArray(rows)); put("truncated", truncated); put("untrusted", true)
        }.toString()
        var bytes = receipt(false).workflowStringBytes()
        for (value in items) {
            val item = value as? JsonObject ?: continue
            if (item.toolString("type") != "web_search_result") continue
            val source = item.toolString("url")
            val url = source?.takeIf { it.length <= 8192 && it.none(Char::isISOControl) }?.toHttpUrlOrNull()
            if (url == null || url.username.isNotEmpty() || url.password.isNotEmpty() || key in source) {
                omitted = true
                continue
            }
            if (!seen.add(url.toString())) continue
            if (rows.size >= count) { omitted = true; continue }
            val row = buildJsonObject {
                put("url", url.toString())
                put("title", withoutSecret(item.toolString("title").orEmpty(), key).jsonExcerpt(400))
                // A text block and its citations are generated model output, not source body text.
                item.toolString("snippet")?.let { put("summary", withoutSecret(it, key).jsonExcerpt(750)) }
            }
            val size = row.toString().workflowStringBytes() + if (rows.isEmpty()) 0 else 1
            if (bytes + size > MAX_PROJECT_RESULT_BYTES) { omitted = true; continue }
            rows += row
            bytes += size
        }
        return receipt(omitted)
    }
}

// max_uses limits executions, not attempts. A later, separately paired rejection must
// not erase sources we already paid model tokens to retrieve; it is never a reason to retry.
private fun JsonObject.confirmedSearchItems(): JsonArray {
    fun invalid(): Nothing = throw StudioExtensionToolException("模型未返回一组可核实的原生搜索结果；不会改用独立收费搜索")
    // This non-streaming request offers no client tools and sets no custom stop sequences.
    // A valid search pair can precede an output-limit stop; only end_turn confirms completion.
    if (toolString("stop_reason") != "end_turn") {
        throw StudioExtensionToolException("原生搜索未正常结束，未返回部分结果；不会自动重试或改用独立收费搜索")
    }
    val blocks = get("content") as? JsonArray ?: invalid()
    val seen = mutableSetOf<String>()
    val pending = mutableSetOf<String>()
    var success: JsonArray? = null
    for (value in blocks) {
        val block = value as? JsonObject ?: invalid()
        when (block.toolString("type") ?: invalid()) {
            "server_tool_use" -> {
                val id = block.toolString("id")?.takeIf(String::isNotBlank) ?: invalid()
                if (block.toolString("name") != "web_search" || !seen.add(id)) invalid()
                pending += id
            }
            "web_search_tool_result" -> {
                val id = block.toolString("tool_use_id") ?: invalid()
                if (!pending.remove(id)) invalid() // Orphan, out of order or duplicate result.
                val content = block["content"]
                if (content.isSearchLimitError()) continue
                val items = content as? JsonArray ?: invalid()
                if (success != null || items.any { (it as? JsonObject)?.toolString("type") != "web_search_result" }) invalid()
                success = items // [] is a confirmed search with no matches, not an error.
            }
            "web_fetch_tool_result" -> invalid() // This request offered no fetch tool.
        }
    }
    if (pending.isNotEmpty()) invalid()
    return success ?: invalid()
}

private fun JsonElement?.isSearchLimitError(): Boolean {
    // DeepSeek documents an array of error items; also accept the Anthropic error-object form.
    val error = (if (this is JsonArray) singleOrNull() else this) as? JsonObject ?: return false
    return error.toolString("type") == "web_search_tool_result_error" &&
        error.toolString("error_code") == "max_uses_exceeded"
}

// Anthropic input_tokens excludes cache hits/writes; Responses input_tokens includes them.
// Preserve "unknown" rather than filling missing counters with zero or inventing a cache rate.
private fun JsonObject.hostedUsage(): ResponsesUsage? {
    val uncached = reportedTokenCount("input_tokens") ?: return null
    val hit = reportedTokenCount("cache_read_input_tokens") ?: return null
    val write = reportedTokenCount("cache_creation_input_tokens") ?: return null
    val input = (uncached + hit + write).takeIf { it in 0L..Int.MAX_VALUE.toLong() } ?: return null
    val output = reportedTokenCount("output_tokens")
    return ResponsesUsage(totalTokens = output?.plus(input), inputTokens = input.takeIf { it > 0 }, cachedTokens = hit)
}
