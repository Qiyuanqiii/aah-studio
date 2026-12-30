package dev.aah.lab

import kotlinx.serialization.json.*

internal typealias StudioHostedUsageRecorder = (ResponsesUsage) -> Unit

// Keep at most one aggregate per purpose. Never persist request bodies or per-call traces.
internal enum class ModelRequestKind(val title: String) {
    MAIN("主对话"), SUMMARY("摘要"), CHILD("子任务"), VISION("视觉"), WEB_SEARCH("原生搜索")
}

internal data class StudioRequestMetrics(
    val requests: Int = 0,
    val inputCache: InputCache? = null,
    val firstOutputCount: Int = 0,
    val firstOutputMs: Long = 0,
) {
    fun json() = buildJsonObject {
        put("requests", requests)
        inputCache?.let { put("inputCache", it.json()) }
        put("firstOutputCount", firstOutputCount)
        put("firstOutputMs", firstOutputMs)
    }

    fun record(report: ResponsesUsage): StudioRequestMetrics {
        val ms = report.firstOutputMs?.takeIf {
            report.completed && firstOutputCount < requests && it in 0L..Int.MAX_VALUE.toLong()
        }
        return copy(inputCache = inputCache.record(report, requests),
            firstOutputCount = firstOutputCount + if (ms != null) 1 else 0,
            firstOutputMs = firstOutputMs + (ms ?: 0))
    }
}

internal fun JsonObject.readRequestMetrics(): Map<ModelRequestKind, StudioRequestMetrics> {
    val metrics = this["requestMetrics"] as? JsonObject ?: return emptyMap()
    var remaining = reportedTokenCount("requests") ?: return emptyMap()
    return buildMap {
        for (kind in ModelRequestKind.entries) {
            val row = metrics[kind.name] as? JsonObject ?: continue
            val requests = row.reportedTokenCount("requests")?.takeIf { it in 1..remaining } ?: continue
            val count = row.reportedTokenCount("firstOutputCount")?.takeIf { it <= requests } ?: continue
            val ms = (row["firstOutputMs"] as? JsonPrimitive)?.takeUnless { it.isString }
                ?.longOrNull?.takeIf { it in 0L..count * Int.MAX_VALUE } ?: continue
            put(kind, StudioRequestMetrics(requests.toInt(), row.readInputCache(), count.toInt(), ms))
            remaining -= requests
        }
    }
}

// Both updates run inside the existing budget / usage checkpoint, including failed calls.
internal fun StudioRun.recordModelRequest(kind: ModelRequestKind): StudioRun {
    val old = requestMetrics[kind] ?: StudioRequestMetrics()
    return recordModelRequest(main = kind == ModelRequestKind.MAIN).copy(
        requestMetrics = requestMetrics + (kind to old.copy(requests = old.requests + 1)))
}

internal fun StudioRun.withResponseUsage(report: ResponsesUsage, kind: ModelRequestKind): StudioRun {
    val updated = withResponseUsage(report, main = kind == ModelRequestKind.MAIN)
    val old = requestMetrics[kind] ?: return updated
    val new = old.record(report)
    return if (new == old) updated else updated.copy(requestMetrics = requestMetrics + (kind to new))
}

internal fun StudioRun.requestMetricLines(): List<String> = ModelRequestKind.entries.mapNotNull { kind ->
    val row = requestMetrics[kind] ?: return@mapNotNull null
    val showBreakdown = requestMetrics.size > 1 || row.requests != requests || kind != ModelRequestKind.MAIN
    if (!showBreakdown && row.firstOutputCount == 0) return@mapNotNull null
    buildString {
        append(kind.title)
        if (showBreakdown) {
            append(" · 命中 ").append(row.inputCache?.hitPercent ?: "—")
            append("（").append(row.inputCache?.reports ?: 0).append("/").append(row.requests).append(" 次有统计）")
        }
        if (row.firstOutputCount > 0) {
            append(" · 平均首段 ").append(row.firstOutputMs / row.firstOutputCount).append(" ms")
            if (row.firstOutputCount < row.requests) append("（").append(row.firstOutputCount).append(" 次）")
        }
    }
}
