package dev.aah.lab

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val MAX_WORK_ATTEMPTS = 3
internal const val MAX_WORK_STEPS = 24

// The durable vocabulary is closed. Even display labels are regenerated, never stored as text.
internal enum class StudioPublicWorkKind(val title: String, private val hostTitle: String = title) {
    READ_FILE("读取工程文件"), LIST_FILES("查看工程目录"), SEARCH("搜索工程"),
    EDIT_FILE("修改工程文件"), APPLY_PATCH("应用工程补丁"), PREPARE_PROJECT("准备工程目录"),
    READ_GIT("查看 Git"), GIT_COMMIT("创建 Git 提交"), GIT_PUSH("推送 Git 提交"),
    COMPILE_TEST("编译并运行测试"), JUNIT("运行工程 JUnit"),
    BUILD("构建 APK"), SUBMIT_GRADLE("提交 Gradle 作业"), CHECK_GRADLE("查询 Gradle 状态"),
    READ_GRADLE_LOG("读取 Gradle 日志"), REQUEST_STOP_GRADLE("请求取消 Gradle 作业"),
    INSTALL("安装工程 APK"), VERIFY_UI("核验工程界面"), DELIVERY("记录交付物"),
    PROGRESS("任务进度工具", "更新任务进度"), USER_DECISION("请求用户决定"), CHILD_TASK("执行工程子任务"),
    PROJECT_SCRIPT("执行工程脚本"), SKILL("查看技能"), ATTACHMENT("读取选定附件"),
    DATABASE("读取选定数据库"), WEB("查询网页"), MCP("调用 MCP"),
    APPROVAL("工具审批"), SCOPE_CHANGE("执行要求已收窄"), MODEL_REQUEST("模型请求"),
    DIRECT_JUNIT("运行内置 JUnit"), GENERIC_TOOL("调用工具"),
    DEVICE_OPEN("打开指定应用"), DEVICE_CLICK("点击指定应用的控件"),
    DEVICE_SET_ALARM("设置系统时钟闹钟"), DEVICE_CANCEL_ALARM("取消系统时钟闹钟"),
    DEVICE_ADD_EVENT("添加 AAH 日历日程"), DEVICE_CANCEL_EVENT("取消 AAH 日历日程");

    val acceptsJUnitCounts get() = this == JUNIT || this == DIRECT_JUNIT

    companion object {
        private val byTitle = entries.associateBy(StudioPublicWorkKind::hostTitle)
        fun forHostTitle(title: String): StudioPublicWorkKind? = byTitle[title]
    }
}

internal enum class StudioPublicWorkState(val title: String) {
    WAITING("等待"), RUNNING("进行中"), PASSED("已完成"), FAILED("失败"),
    CANCELLED("已取消"), BLOCKED("待处理"), UNCONFIRMED("未确认结果"), OBSERVED("仅观察"), SUBMITTED("仅已提交");

    val pending get() = this == WAITING || this == RUNNING
}

internal data class StudioJUnitCounts(val tests: Int, val failures: Int) {
    val headline: String get() =
        if (failures == 0) "JUnit · $tests 项测试通过" else "JUnit · $tests 项测试 · $failures 项失败"

    fun matches(state: StudioPublicWorkState): Boolean =
        tests > 0 && failures in 0..tests &&
            (state == StudioPublicWorkState.PASSED && failures == 0 ||
                state == StudioPublicWorkState.FAILED && failures > 0)
}

internal data class StudioPublicWorkStep(
    val id: Long,
    val kind: StudioPublicWorkKind,
    val state: StudioPublicWorkState,
    val junit: StudioJUnitCounts? = null,
    val projectCode: String? = null,
)

// Persist only the host-generated short ID. Directory names and URIs stay outside work rows.
private val workProjectCode = Regex("[0-9a-f]{8}")
internal fun String?.validWorkProjectCode(): String? = this?.takeIf(workProjectCode::matches)
internal fun JsonObject.workProjectCode(): String? =
    (get("projectCode") as? JsonPrimitive)?.takeIf { it.isString }?.content.validWorkProjectCode()

internal data class StudioPublicWorkAttempt(
    val number: Int,
    val steps: List<StudioPublicWorkStep>,
    val outcome: StudioPublicWorkState? = null,
) {
    companion object {
        fun capture(
            number: Int,
            rows: List<StudioTimelineEntry>,
            outcome: StudioPublicWorkState? = null,
            showPending: Boolean = false,
        ): StudioPublicWorkAttempt {
            val steps = rows.retainLatestDeviceRow { StudioPublicWorkKind.forHostTitle(it.label)?.isDeviceAction == true }
                .mapNotNull { it.publicWorkStep(showPending) }
            return StudioPublicWorkAttempt(number, steps, outcome)
        }
    }
}

internal fun StudioTimelineEntry.publicWorkStep(showPending: Boolean = false): StudioPublicWorkStep? {
    val kind = StudioPublicWorkKind.forHostTitle(label) ?: return null
    val state = when (this.state) {
        StudioTimelineState.WAITING -> StudioPublicWorkState.WAITING
        StudioTimelineState.RUNNING -> StudioPublicWorkState.RUNNING
        StudioTimelineState.PASSED -> StudioPublicWorkState.PASSED
        StudioTimelineState.FAILED -> StudioPublicWorkState.FAILED
        StudioTimelineState.CANCELLED -> StudioPublicWorkState.CANCELLED
        StudioTimelineState.UNCONFIRMED -> StudioPublicWorkState.UNCONFIRMED
        StudioTimelineState.OBSERVED -> StudioPublicWorkState.OBSERVED
        StudioTimelineState.SUBMITTED -> StudioPublicWorkState.SUBMITTED
        StudioTimelineState.NEEDS_ATTENTION -> StudioPublicWorkState.BLOCKED
    }
    // A persisted start is not proof that the work is still running after cold start.
    val settled = if (state.pending && !showPending) StudioPublicWorkState.UNCONFIRMED else state
    val junit = this.junit?.takeIf { kind.acceptsJUnitCounts && it.matches(settled) }
    return StudioPublicWorkStep(id, kind, settled, junit, projectCode.validWorkProjectCode())
}

/** Only changed host projections reach the store; while throttled, keep the newest. */
internal suspend fun Flow<StudioLiveSnapshot>.collectPublicWorkCheckpoints(
    attempt: Int,
    afterWrite: suspend () -> Unit,
    write: (StudioPublicWorkAttempt) -> Unit,
) {
    map { StudioPublicWorkAttempt.capture(attempt, it.rows) }
        .filter { it.steps.isNotEmpty() }
        .distinctUntilChanged()
        .conflate()
        .collect { work ->
            write(work)
            afterWrite()
        }
}

internal fun studioPublicWorkOutcome(status: StudioTaskStatus, phase: RunPhase): StudioPublicWorkState? =
    when (status) {
        StudioTaskStatus.COMPLETED -> StudioPublicWorkState.PASSED
        StudioTaskStatus.FAILED -> StudioPublicWorkState.FAILED
        StudioTaskStatus.CANCELLED -> StudioPublicWorkState.CANCELLED
        StudioTaskStatus.INTERRUPTED -> StudioPublicWorkState.BLOCKED
        StudioTaskStatus.RUNNING -> if (phase.group == 1) StudioPublicWorkState.BLOCKED else null
    }

internal fun List<StudioPublicWorkAttempt>.retainingWorkAttempt(attempt: StudioPublicWorkAttempt?): List<StudioPublicWorkAttempt> {
    if (attempt == null || attempt.number <= 0 || (attempt.steps.isEmpty() && attempt.outcome == null)) return this
    val previous = firstOrNull { it.number == attempt.number }
    if (previous?.outcome != null) return this
    // Preserve observed tool rows, even if a long run has rotated its in-memory window.
    val byId = previous?.steps.orEmpty().associateBy(StudioPublicWorkStep::id).toMutableMap()
    for (step in attempt.steps) {
        val old = byId[step.id]?.state
        // Background checkpoints and the presentation flow are observed independently. A stale
        // live snapshot must not turn a previously confirmed completion back into "running".
        if (old == null || old.pending || old == StudioPublicWorkState.UNCONFIRMED) byId[step.id] = step
    }
    val rows = byId.values.sortedBy(StudioPublicWorkStep::id).retainLatestDeviceRow { it.kind.isDeviceAction }
    return (filterNot { it.number == attempt.number } + attempt.copy(steps = rows))
        .sortedBy(StudioPublicWorkAttempt::number).takeLast(MAX_WORK_ATTEMPTS)
}

internal fun StudioTaskRecord?.publicWorkForConversation(live: StudioLiveSnapshot?): List<StudioPublicWorkAttempt> {
    val record = this ?: return emptyList()
    val saved = record.publicWork
    val current = record.run?.attempt?.takeIf { it > 0 } ?: return saved
    val checkpoint = saved.firstOrNull { it.number == current }
    if (checkpoint?.outcome != null) return saved
    val outcome = studioPublicWorkOutcome(record.status, record.phase)
        .takeUnless { live != null && record.status == StudioTaskStatus.RUNNING }
    if (live == null && checkpoint == null) return saved
    // The live snapshot was matched by changeId + attempt in the caller. It is display-only.
    val visible = if (live == null) checkpoint?.copy(outcome = outcome)
        else StudioPublicWorkAttempt.capture(current, live.rows, outcome, showPending = outcome == null)
    return saved.retainingWorkAttempt(visible)
}

internal fun List<StudioPublicWorkAttempt>.publicWorkJson() = JsonArray(takeLast(MAX_WORK_ATTEMPTS).map { attempt ->
    buildJsonObject {
        put("attempt", attempt.number)
        attempt.outcome?.takeIf { it.isAttemptOutcome }?.let { put("outcome", it.name) }
        put("steps", JsonArray(attempt.steps.retainLatestDeviceRow { it.kind.isDeviceAction }.filterNot { it.state.pending }.map { step ->
            buildJsonObject {
                put("id", step.id)
                put("kind", step.kind.name)
                put("state", step.state.name)
                step.projectCode.validWorkProjectCode()?.let { put("projectCode", it) }
                step.junit?.takeIf { step.kind.acceptsJUnitCounts && it.matches(step.state) }?.let {
                    put("tests", it.tests)
                    put("failures", it.failures)
                }
            }
        }))
    }
})

internal fun JsonElement?.readPublicWork(): List<StudioPublicWorkAttempt> =
    (this as? JsonArray).orEmpty().takeLast(MAX_WORK_ATTEMPTS).mapNotNull { item ->
        val attempt = item as? JsonObject ?: return@mapNotNull null
        val number = attempt.number("attempt")?.intOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
        val outcome = attempt.workEnum<StudioPublicWorkState>("outcome")?.takeIf { it.isAttemptOutcome }
        val steps = (attempt["steps"] as? JsonArray).orEmpty().takeLast(MAX_WORK_STEPS).mapNotNull step@{ raw ->
            val step = raw as? JsonObject ?: return@step null
            val id = step.number("id")?.longOrNull?.takeIf { it > 0 } ?: return@step null
            val kind = step.workEnum<StudioPublicWorkKind>("kind") ?: return@step null
            val state = step.workEnum<StudioPublicWorkState>("state")?.takeUnless { it.pending } ?: return@step null
            if (!state.isStoredStepFor(kind)) return@step null
            val tests = step.number("tests")?.intOrNull
            val failures = step.number("failures")?.intOrNull
            val junit = if (kind.acceptsJUnitCounts && tests != null && failures != null)
                StudioJUnitCounts(tests, failures).takeIf { it.matches(state) } else null
            StudioPublicWorkStep(id, kind, state, junit, step.workProjectCode())
        }.distinctBy(StudioPublicWorkStep::id)
        StudioPublicWorkAttempt(number, steps, outcome).takeIf { it.steps.isNotEmpty() || outcome != null }
    }.distinctBy(StudioPublicWorkAttempt::number).sortedBy(StudioPublicWorkAttempt::number)

/**
 * A bounded preview of the last 24 rows, reserving at most one slot for the most recent
 * device result of that attempt. Ordering and row IDs are preserved; the full ledger
 * still contains all rows. Neither a retained old row nor a new ordinary row is a new action.
 */
private inline fun <T> List<T>.retainLatestDeviceRow(isDevice: (T) -> Boolean): List<T> {
    if (size <= MAX_WORK_STEPS) return this
    val device = indexOfLast(isDevice)
    return if (device >= 0 && device < size - MAX_WORK_STEPS)
        listOf(this[device]) + takeLast(MAX_WORK_STEPS - 1)
    else takeLast(MAX_WORK_STEPS)
}

/** The run's actual attempt may have no projected work yet, particularly after retry/restart. */
internal fun List<StudioPublicWorkAttempt>.currentWorkAttempt(actualAttempt: Int?): StudioPublicWorkAttempt? =
    if (actualAttempt == null) lastOrNull() else firstOrNull { it.number == actualAttempt }

private fun JsonObject.number(key: String): JsonPrimitive? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }

private inline fun <reified E : Enum<E>> JsonObject.workEnum(key: String): E? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { name ->
        enumValues<E>().firstOrNull { it.name == name }
    }
