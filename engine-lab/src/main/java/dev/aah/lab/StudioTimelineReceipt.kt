package dev.aah.lab

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

internal const val PROJECT_SCRIPT_EXIT = "projectScriptExit"
internal const val PROJECT_UI_ASSERTION_FAILED = "projectUiAssertionFailed"

internal data class StudioTimelineOutcome(
    val state: StudioTimelineState,
    val detail: String? = null,
    val junit: StudioJUnitCounts? = null,
)

/** Presentation labels are fixed by the host; a provider's tool name is not a UI label. */
internal fun studioToolTimelineLabel(name: String): String = when (name) {
    "read_source", "read_file", "read_project_lines" -> "读取工程文件"
    "list_files", "list_project_files" -> "查看工程目录"
    "search_project" -> "搜索工程"
    "write_file", "replace_in_file", "patch_source" -> "修改工程文件"
    "apply_project_patch" -> "应用工程补丁"
    "create_directory", "create_project", "initialize_project" -> "准备工程目录"
    "git_status", "git_diff", "git_log" -> "查看 Git"
    "git_commit" -> "创建 Git 提交"
    "git_push" -> "推送 Git 提交"
    "compile_test" -> "编译并运行测试"
    "test_project" -> "运行工程 JUnit"
    "build_apk" -> "构建 APK"
    "gradle_start_job" -> "提交 Gradle 作业"
    "gradle_job_status", "gradle_list_jobs" -> "查询 Gradle 状态"
    "gradle_job_log" -> "读取 Gradle 日志"
    "gradle_cancel_job" -> "请求取消 Gradle 作业"
    "install_project_apk" -> "安装工程 APK"
    "verify_project_ui" -> "核验工程界面"
    "present" -> "记录交付物"
    "plan_development", "read_task_progress", "update_task_progress" -> "更新任务进度"
    "ask_user_question", "request_plan_review" -> "请求用户决定"
    "project_parallel_research", "project_workflow" -> "执行工程子任务"
    "run_script", "run_project_script" -> "执行工程脚本"
    "list_skills", "read_skill" -> "查看技能"
    "list_attachment_entries", "read_attachment_text", "read_document", "find_document_text" -> "读取选定附件"
    "list_database_tables", "read_database_rows", "count_database_rows" -> "读取选定数据库"
    "web_search", "web_fetch" -> "查询网页"
    "mcp_call_tool", "mcp_list_tools" -> "调用 MCP"
    else -> "调用工具"
}

/**
 * A receipt is interpreted only after the host dispatched its tool. The success envelope of a
 * query, a handoff, or a Gradle submission never establishes the outcome of the underlying work.
 */
internal fun studioToolTimelineOutcome(
    name: String,
    result: JsonObject?,
): StudioTimelineOutcome {
    if (result == null) return StudioTimelineOutcome(StudioTimelineState.UNCONFIRMED)
    if (result["scopeChanged"] == JsonPrimitive(true))
        return StudioTimelineOutcome(StudioTimelineState.CANCELLED, "任务要求已变更")
    val success = (result["success"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull
        ?: return StudioTimelineOutcome(StudioTimelineState.UNCONFIRMED)
    if (name == "test_project") return studioProjectTestTimelineOutcome(result.hostToolText(), success)
    if (name == "verify_project_ui") {
        val body = result.hostToolText()
        val state = when {
            success && hasProjectUiAssertion(body) -> StudioTimelineState.PASSED
            success && isProjectUiObservation(body) -> StudioTimelineState.OBSERVED
            !success && result[PROJECT_UI_ASSERTION_FAILED] == JsonPrimitive(true) -> StudioTimelineState.FAILED
            else -> StudioTimelineState.UNCONFIRMED
        }
        return StudioTimelineOutcome(state)
    }
    if (!success) return StudioTimelineOutcome(StudioTimelineState.FAILED)
    if (name == "run_project_script") {
        val exit = (result[PROJECT_SCRIPT_EXIT] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
        if (exit == null || exit !in 0..255) return StudioTimelineOutcome(StudioTimelineState.UNCONFIRMED)
        return StudioTimelineOutcome(if (exit == 0) StudioTimelineState.PASSED else StudioTimelineState.FAILED,
            "退出码 $exit")
    }
    val detail = when (name) {
        "gradle_start_job" -> "已提交，等待构建器结果"
        "gradle_job_status", "gradle_list_jobs" -> "状态查询已完成"
        "gradle_cancel_job" -> "停止请求已返回"
        else -> null
    }
    return StudioTimelineOutcome(StudioTimelineState.PASSED, detail)
}

private fun JsonObject.hostToolText(): String? {
    val item = (get("contentItems") as? JsonArray)?.singleOrNull() as? JsonObject
    return (item?.get("text") as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
}

private fun uiReceipt(text: String?): JsonObject? {
    val payload = text?.takeIf { it.length <= 16 * 1024 } ?: return null
    return try { Json.parseToJsonElement(payload) as? JsonObject }
        catch (_: IllegalArgumentException) { null }
}

private val projectUiSnapshotId = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

/** A host snapshot proves observation, not that any assertion passed. */
private fun isProjectUiObservation(text: String?): Boolean {
    val receipt = uiReceipt(text) ?: return false
    val id = (receipt["snapshot"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: return false
    val nodes = receipt["nodes"] as? JsonArray ?: return false
    return receipt.keys == setOf("snapshot", "nodes") && projectUiSnapshotId.matches(id) &&
        nodes.size <= 129 && nodes.all { it is JsonObject }
}

private fun hasProjectUiAssertion(text: String?): Boolean {
    val receipt = uiReceipt(text) ?: return false
    if (receipt["status"] != JsonPrimitive("VERIFIED")) return false
    val steps = receipt["steps"] as? JsonArray ?: return false
    val initial = receipt.uiAssertionText("initial")
    if (steps.size > uiStepLimit || (initial == null && ("initial" in receipt || steps.isEmpty()))) return false
    var observed = initial
    for (raw in steps) {
        val step = raw as? JsonObject ?: return false
        if (step["status"] != JsonPrimitive("VERIFIED")) return false
        // Only a scroll of the unique eligible container can omit a target label.
        val unlabeledScroll = step["action"] == JsonPrimitive(UiAction.SCROLL.wire) && "clicked" !in step
        if (!unlabeledScroll && step.uiAssertionText("clicked") == null) return false
        observed = step.uiAssertionText("observed") ?: return false
    }
    return observed != null && receipt.uiAssertionText("observed") == observed
}

private fun JsonObject.uiAssertionText(field: String): String? =
    (get(field) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        ?.takeIf { it.isNotBlank() && it.length <= 160 && '\u0000' !in it }

/** Also used when the host directly runs the built-in test tool after the user narrows scope. */
internal fun studioProjectTestTimelineOutcome(
    text: String?,
    toolSucceeded: Boolean? = null,
): StudioTimelineOutcome {
    val receipt = text?.takeIf { it.length <= 16 * 1024 }?.let(::projectTestReceipt)
    if (toolSucceeded != false && receipt?.passed == true) {
        return StudioTimelineOutcome(StudioTimelineState.PASSED, receipt.headline, StudioJUnitCounts(receipt.tests, 0))
    }
    if (toolSucceeded != true && receipt != null && receipt.status == "failed" && receipt.failures in 1..receipt.tests) {
        return StudioTimelineOutcome(StudioTimelineState.FAILED, receipt.headline,
            StudioJUnitCounts(receipt.tests, receipt.failures))
    }
    if (toolSucceeded != true && receipt != null && receipt.status == "no_tests" && receipt.tests == 0 && receipt.failures == 0) {
        return StudioTimelineOutcome(StudioTimelineState.UNCONFIRMED, receipt.headline)
    }
    return StudioTimelineOutcome(StudioTimelineState.UNCONFIRMED, "未确认有实际执行且通过的 JUnit 测试")
}
