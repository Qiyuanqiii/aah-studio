package dev.aah.lab

import kotlin.math.roundToInt
import kotlin.math.roundToLong
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// These are the official /models context_window values, not output or local request limits.
// https://api-docs.deepseek.com/zh-cn/api/list-models/ and /zh-cn/quick_start/pricing/ (Flash aliases).
internal val StudioTaskScope.contextWindowTokens: Long?
    get() {
        if (endpoint.toHttpUrlOrNull()?.isOfficialDeepSeek != true) return null
        return when (model) {
            "deepseek-flash", "deepseek-v4-pro", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp" -> 1_048_576L
            else -> null
        }
    }

private class ContextReading(val input: Long?, val window: Long?, private val unknown: String = "未知",
    private val exceeded: String = "超出标称窗口") {
    // Draw the unrounded fraction; don't turn missing telemetry or an anomaly into 0% or 100%.
    val fraction = if (window != null && input != null && input in 0L..window) input.toFloat() / window else null
    val occupancy = when {
        input == null || window == null -> null
        input > window -> exceeded
        else -> tokenPercent(input, window)
    }

    fun label(compact: Boolean): String {
        val capacity = when {
            window == null -> unknown
            compact && window == 1_048_576L -> "1M"
            else -> window.toString()
        }
        val size = "${input ?: "—"}/$capacity"
        return if (occupancy == null) size else "$occupancy ($size)"
    }
}

internal fun StudioTaskScope.contextWindowSummary(latestInput: Long?): String =
    "上下文 ${ContextReading(latestInput, contextWindowTokens).label(false)} · 最近主请求输入 / 模型容量（tokens）"

// Match dsh's compact rate: whole tokens at 10+ tok/s, otherwise one decimal at most.
internal fun Double?.tokensPerSecondLabel(): String {
    val rate = this?.takeIf { it.isFinite() && it > 0 } ?: return "— tok/s"
    val value = when {
        rate < 0.1 -> "<0.1"
        rate >= 10 -> rate.roundToLong().toString()
        else -> ((rate * 10).roundToInt() / 10.0).toString().removeSuffix(".0")
    }
    return "$value tok/s"
}

internal data class StudioUsageStatus(
    val speed: String, val cache: String, val context: String, val contextFraction: Float?, val description: String,
)

internal fun studioUsageStatus(record: StudioTaskRecord?, compact: Boolean, unknown: String = "未知",
    exceeded: String = "超出标称窗口"): StudioUsageStatus {
    val run = record?.run?.takeIf { it.kind == RunKind.MODEL }
    val speed = run?.latestMainTokensPerSecond.tokensPerSecondLabel()
    val hits = run?.inputCache
    val partial = if (hits != null && hits.reports < run.requests) " (${hits.reports}/${run.requests})" else ""
    val input = run?.latestMainInputTokens
    val window = if (run == null) null else record.scope.contextWindowTokens
    val reading = ContextReading(input, window, unknown, exceeded)
    val context = if (run == null) "—" else reading.label(compact)
    val description = if (run == null) "暂无模型用量" else listOf(
        "最近主请求输出速度 $speed",
        if (hits == null) "输入缓存命中率未知" else "输入缓存命中率 ${hits.hitPercent}，已统计 ${hits.reports} / ${run.requests} 次请求",
        "最近主请求输入 ${input ?: "未知"}，上下文容量 ${window ?: "未知"} tokens" +
            (reading.occupancy?.let { "，窗口占用 $it" } ?: ""),
    ).joinToString("。")
    return StudioUsageStatus(speed, (hits?.hitPercent ?: "—") + partial, context, reading.fraction, description)
}
