package dev.aah.lab

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal enum class StudioTestScopeResult { APPLIED, ALREADY_APPLIED, NOT_RUNNING }

internal const val TEST_ONLY_SCOPE_NOTICE = "要求已更改：只跑测试，不安装"
internal const val TEST_ONLY_WRAPPER_NOTICE = "此工程使用 Gradle Wrapper；只核对已经启动的测试，不会新启动 Gradle 作业。"
internal const val TEST_ONLY_MODEL_UPDATE =
    "Change my current task: only check tests on the files as they are now. Do not change files, build an APK, " +
        "install, launch or operate an app, or start a new Gradle job. Preserve completed actions. " +
        "For the built-in compiler use test_project; for a Gradle project only read results of jobs already started."

internal class StudioTaskScopeChanged : IllegalStateException("用户已将当前任务改为只跑测试，不安装。本步骤没有执行。")

private val testScopeTools = setOf(
    "read_file", "read_project_lines", "list_files", "list_project_files", "search_project",
    "git_status", "git_diff", "git_log", "list_skills", "read_skill",
    "gradle_list_jobs", "gradle_job_status", "gradle_job_log", "test_project",
)

internal fun allowedInTestScope(name: String) = name in testScopeTools

internal val StudioTaskRecord.canRequestTestsOnly: Boolean
    get() {
        val active = run ?: return false
        return status == StudioTaskStatus.RUNNING && active.kind == RunKind.MODEL &&
            phase in setOf(RunPhase.ACTIVE, RunPhase.WAITING) &&
            (scope.mode == TaskMode.PROJECT || scope.mode == TaskMode.NEW_PROJECT && active.child.isNotBlank())
    }

internal data class ProjectTestReceipt(val status: String, val tests: Int, val failures: Int) {
    val passed get() = status == "passed" && tests > 0 && failures == 0
    val headline get() = when {
        passed -> "JUnit · $tests 项测试通过"
        status == "failed" && failures > 0 -> "JUnit · $tests 项测试 · $failures 项失败"
        status == "no_tests" -> "没有实际执行的 JUnit 测试"
        else -> "未确认有实际执行且通过的 JUnit 测试"
    }

    fun durableJson(): String = buildJsonObject {
        put("status", status)
        put("tests_run", tests)
        put("failures", failures)
    }.toString()
}

internal fun projectTestReceipt(text: String): ProjectTestReceipt? {
    val item = try { Json.parseToJsonElement(text) as? JsonObject }
        catch (_: IllegalArgumentException) { null } ?: return null
    val status = (item["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val tests = (item["tests_run"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
    val failures = (item["failures"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
    if (status !in setOf("passed", "failed", "no_tests") || tests < 0 || failures < 0) return null
    return ProjectTestReceipt(status, tests, failures)
}
