package dev.aah.lab

import android.os.Bundle
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class GradleJobRequest(val operation: String, val tasks: List<String>, val testFilter: String = "") {
    init {
        require(tasks.distinct().size == tasks.size && tasks.all(taskPath::matches)) {
            "使用以冒号开头的 Gradle 任务路径"
        }
        require(testFilter.isEmpty() || (testFilter.length <= 255 && testName.matches(testFilter))) { "测试类或方法筛选无效" }
        when (operation) {
            "list" -> require(tasks.isEmpty() && testFilter.isEmpty()) { "列出任务时无需传入任务或测试筛选" }
            "task" -> require(tasks.size in 1..8 && testFilter.isEmpty()) { "请选择 1 至 8 个 Gradle 任务" }
            "test" -> require(tasks.size == 1 && tasks.single().substringAfterLast(':').startsWith("test")) {
                "指定一个 Gradle 测试任务，例如 :core:test"
            }
            else -> throw IllegalArgumentException("Gradle 操作必须是 list、task 或 test")
        }
    }

    companion object {
        private val taskPath = Regex("(?::[A-Za-z][A-Za-z0-9_-]{0,63}){1,6}")
        private val testName = Regex("[\\p{L}\\p{Nl}\\p{Mn}\\p{Mc}\\p{Nd}_.\u0024*]+")
    }
}

internal class GradleJobStatus(private val result: Bundle) {
    val state: String = requireNotNull(result.getString("state"))
    val tasks: List<String> get() = result.getStringArrayList("tasks").orEmpty()
    val operation: String get() = result.getString("operation").orEmpty()
    val testFilter: String get() = result.getString("testFilter").orEmpty()
    val message: String get() = result.getString("message").orEmpty()
    val terminal: Boolean get() = state in terminalStates
    val counts: String? get() = if (result.containsKey("tests")) {
        val tests = result.getLong("tests")
        val failed = result.getLong("failures") + result.getLong("errors")
        val skipped = result.getLong("skipped")
        "$tests 项测试 · $failed 失败 · $skipped 跳过"
    } else null
    val logSize: Long get() = result.getLong("logSize")
    val title: String get() = if (operation == "list") "列出 Gradle 任务" else tasks.joinToString("、").ifBlank { "Gradle 作业" }
    val label: String get() = when (state) {
        "awaiting_approval" -> "等待确认"
        "running" -> "运行中"
        "succeeded" -> "成功"
        "failed" -> "失败"
        "cancelled" -> "已取消"
        "interrupted" -> "已中断"
        else -> "等待构建器"
    }

    fun asToolResult(id: String) = buildJsonObject {
        put("job_id", id)
        put("state", state)
        // Older or incomplete worker replies still carry their status; never invent a selection.
        val selected = result.getStringArrayList("tasks")
        if (selected != null && selected.size <= 8) {
            val request = try {
                GradleJobRequest(operation, selected, testFilter)
            } catch (_: IllegalArgumentException) { null }
            if (request != null) {
                put("operation", request.operation)
                put("tasks", JsonArray(request.tasks.map(::JsonPrimitive)))
                if (request.testFilter.isNotEmpty()) put("test_filter", request.testFilter)
            }
        }
        put("message", redactTaskText(message).take(1800))
        put("log_size", logSize)
        if (result.containsKey("exitCode")) put("exit_code", result.getInt("exitCode"))
        for (key in listOf("tests", "failures", "errors", "skipped")) {
            if (result.containsKey(key)) put(key, result.getLong(key))
        }
    }.toString()

    companion object {
        private val terminalStates = setOf("succeeded", "failed", "cancelled", "interrupted")
    }
}

internal data class GradleJobLog(val text: String, val nextOffset: Long, val logSize: Long)

/** Counts come from the worker's test reports, never from a line printed by the build. */
internal fun passedGradleTests(count: (String) -> Long?): String? {
    val tests = count("tests") ?: return null
    val skipped = count("skipped") ?: return null
    if (skipped < 0 || tests <= skipped || count("failures") != 0L || count("errors") != 0L) return null
    return "JUnit · $tests 项测试 · 0 失败 · 0 错误 · $skipped 跳过"
}

internal fun checkedGradleJobId(id: String): String {
    require(id.length == 36 && UUID.fromString(id).toString() == id) { "Gradle 作业 ID 无效" }
    return id
}
