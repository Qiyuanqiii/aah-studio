package dev.aah.lab

import android.content.res.Resources
import androidx.annotation.StringRes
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

// Only presentation resolves Android strings. All request counters, model identifiers and persisted
// observations stay locale-independent.
internal enum class StudioUsageKey(@StringRes val resource: Int) {
    OVER(R.string.studio_home_usage_over),
    UNKNOWN(R.string.studio_home_usage_unknown),
    WINDOW_SUMMARY(R.string.studio_home_usage_window_summary),
    NONE(R.string.studio_home_usage_none),
    SPEED_SUMMARY(R.string.studio_home_usage_speed_summary),
    CACHE_NONE(R.string.studio_home_usage_cache_none),
    CACHE_SUMMARY(R.string.studio_home_usage_cache_summary),
    INPUT_SUMMARY(R.string.studio_home_usage_input_summary),
    FILL_SUMMARY(R.string.studio_home_usage_fill_summary),
    JOIN(R.string.studio_home_usage_join),
}

internal fun interface StudioUsageText {
    fun get(key: StudioUsageKey, vararg values: Any): String
}

internal fun Resources.usageText() = StudioUsageText { key, values -> getString(key.resource, *values) }

private class ContextReading(val input: Long?, val window: Long?, val copy: StudioUsageText) {
    // Draw the unrounded fraction; don't turn missing telemetry or an anomaly into 0% or 100%.
    val fraction = if (window != null && input != null && input in 0L..window) input.toFloat() / window else null
    val occupancy = when {
        input == null || window == null -> null
        input > window -> copy.get(StudioUsageKey.OVER)
        else -> tokenPercent(input, window)
    }

    fun label(compact: Boolean): String {
        val capacity = when {
            window == null -> copy.get(StudioUsageKey.UNKNOWN)
            compact && window == 1_048_576L -> "1M"
            else -> window.toString()
        }
        val size = "${input ?: "—"}/$capacity"
        return if (occupancy == null) size else "$occupancy ($size)"
    }
}

internal fun StudioTaskScope.contextWindowSummary(latestInput: Long?, copy: StudioUsageText): String =
    copy.get(StudioUsageKey.WINDOW_SUMMARY, ContextReading(latestInput, contextWindowTokens, copy).label(false))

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

internal fun studioUsageStatus(record: StudioTaskRecord?, compact: Boolean, copy: StudioUsageText): StudioUsageStatus {
    val run = record?.run?.takeIf { it.kind == RunKind.MODEL }
    val speed = run?.latestMainTokensPerSecond.tokensPerSecondLabel()
    val hits = run?.inputCache
    val partial = if (hits != null && hits.reports < run.requests) " (${hits.reports}/${run.requests})" else ""
    val input = run?.latestMainInputTokens
    val window = if (run == null) null else record.scope.contextWindowTokens
    val reading = ContextReading(input, window, copy)
    val context = if (run == null) "—" else reading.label(compact)
    val description = if (run == null) copy.get(StudioUsageKey.NONE) else {
        val unknown = copy.get(StudioUsageKey.UNKNOWN)
        listOfNotNull(
            copy.get(StudioUsageKey.SPEED_SUMMARY, speed),
            if (hits == null) copy.get(StudioUsageKey.CACHE_NONE)
            else copy.get(StudioUsageKey.CACHE_SUMMARY, hits.hitPercent, hits.reports, run.requests),
            copy.get(StudioUsageKey.INPUT_SUMMARY, input?.toString() ?: unknown, window?.toString() ?: unknown),
            reading.occupancy?.let { copy.get(StudioUsageKey.FILL_SUMMARY, it) },
        ).reduce { a, b -> copy.get(StudioUsageKey.JOIN, a, b) }
    }
    return StudioUsageStatus(speed, (hits?.hitPercent ?: "—") + partial, context, reading.fraction, description)
}
