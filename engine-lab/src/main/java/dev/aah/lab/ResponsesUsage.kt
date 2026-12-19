package dev.aah.lab

import kotlin.math.roundToInt
import kotlinx.serialization.json.*

internal data class ResponsesUsage(
    val totalTokens: Long?,
    val inputTokens: Long?,
    val cachedTokens: Long?,
    val tokensPerSecond: Double? = null,
    val completed: Boolean = true,
    val firstOutputMs: Long? = null,
)

internal data class InputCache(val input: Long, val cached: Long, val reports: Int) {
    val hitPercent get() = tokenPercent(cached, input)

    fun json() = buildJsonObject {
        put("input", input)
        put("cached", cached)
        put("reports", reports)
    }
}

internal fun tokenPercent(part: Long, total: Long): String {
    if (total <= 0L || part !in 0L..total) return "—"
    val tenths = (1000.0 * part / total).roundToInt()
    return when {
        part == 0L -> "0%"
        part == total -> "100%"
        tenths == 0 -> "<0.1%"
        tenths == 1000 -> ">99.9%"
        tenths % 10 == 0 -> "${tenths / 10}%"
        else -> "${tenths / 10}.${tenths % 10}%"
    }
}

private fun JsonObject.count(key: String) =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()

internal fun JsonObject.reportedTokenCount(key: String) = count(key)?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }

// DeepSeek and OpenAI Responses include hits in input_tokens. Do not mix in Chat
// Completions fields, cache writes, output tokens, or estimates based on text length.
internal fun JsonObject?.responsesUsage(decodeNanos: Long?): ResponsesUsage {
    val rawTotal = this?.get("total_tokens")
    val total = (rawTotal as? JsonPrimitive)?.content?.toLongOrNull()
    val positiveTotal = total?.takeIf { it > 0 }
    val rawInput = this?.get("input_tokens")
    val input = this?.reportedTokenCount("input_tokens")
    val output = this?.reportedTokenCount("output_tokens")
    // A contradictory breakdown cannot establish cache coverage, context size or speed.
    // Keep a positive reported total independently. Each component is bounded to Int.MAX_VALUE.
    if (rawTotal != null && rawTotal != JsonNull && (total == null || (input ?: 0L) + (output ?: 0L) > total)) {
        return ResponsesUsage(positiveTotal, null, null)
    }
    val details = this?.get("input_tokens_details") as? JsonObject
    val cached = details?.count("cached_tokens")?.takeIf { input != null && input > 0 && it in 0L..input }
    // Provider output already includes reasoning. Never add a breakdown or estimate from characters.
    val speed = if (decodeNanos != null && decodeNanos > 0 && output != null && output > 0 &&
        (rawInput == null || rawInput == JsonNull || input != null))
        output * 1_000_000_000.0 / decodeNanos else null
    return ResponsesUsage(positiveTotal, input, cached, speed)
}

internal fun JsonObject.readInputCache(): InputCache? {
    val value = this["inputCache"] as? JsonObject ?: return null
    val requests = count("requests") ?: return null
    val reports = value.count("reports")?.takeIf { it in 1L..requests } ?: return null
    // One bounded sample per reserved request keeps both Long sums in range.
    val input = value.count("input")?.takeIf { it in reports..reports * Int.MAX_VALUE } ?: return null
    val cached = value.count("cached")?.takeIf { it in 0L..input } ?: return null
    return InputCache(input, cached, reports.toInt())
}

internal fun InputCache?.record(report: ResponsesUsage, requests: Int): InputCache? {
    val nextInput = report.inputTokens ?: return this
    val nextCached = report.cachedTokens ?: return this
    val covered = this?.reports ?: 0
    if (covered >= requests) return this
    return InputCache((this?.input ?: 0L) + nextInput, (this?.cached ?: 0L) + nextCached, covered + 1)
}

// Clear the previous speed when a main request starts, even if that request never completes.
internal fun StudioRun.recordModelRequest(main: Boolean) = copy(
    requests = requests + 1,
    latestMainTokensPerSecond = if (main) null else latestMainTokensPerSecond,
)

// Share the existing synchronized checkpoint across all providers. Only these
// counters persist locally; the task log can become model input on resume.
internal fun StudioRun.withResponseUsage(report: ResponsesUsage, main: Boolean): StudioRun {
    val delta = report.totalTokens ?: 0L
    val total = if (tokens > Long.MAX_VALUE - delta) Long.MAX_VALUE else tokens + delta
    val input = report.inputTokens
    val cache = inputCache.record(report, requests)
    // Auxiliary providers (subtasks, summaries, image checks) must not replace this value.
    val completedMain = main && report.completed
    val latest = if (completedMain) input else latestMainInputTokens
    val speed = if (completedMain) report.tokensPerSecond else latestMainTokensPerSecond
    if (total == tokens && cache === inputCache && latest == latestMainInputTokens && speed == latestMainTokensPerSecond) return this
    return copy(tokens = total, inputCache = cache, latestMainInputTokens = latest, latestMainTokensPerSecond = speed)
}

internal fun StudioRun.inputCacheSummary(): String {
    val totals = inputCache ?: return if (requests > 0) "输入缓存命中 — · 已统计 0 / $requests 次请求" else "输入缓存命中 —"
    return "输入缓存命中 ${totals.cached} / ${totals.input} tokens（${totals.hitPercent}） · 已统计 ${totals.reports} / $requests 次请求"
}
