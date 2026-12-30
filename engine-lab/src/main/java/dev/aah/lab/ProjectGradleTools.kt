package dev.aah.lab

import java.util.UUID
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class ProjectGradleTools(
    project: AndroidProjectTools,
    private val tree: AndroidProjectTree,
    private val projectName: String,
    private val execution: StudioTaskExecution,
    private val worker: GradleWorkerClient,
    private val report: (String) -> Unit,
    private val root: StudioProjectRoot? = null,
    private val verifyRoot: () -> Unit = {},
) : SampleTools by project {
    private val uri = tree.uri.toString()

    override suspend fun startGradleJob(operation: String, tasks: List<String>, testFilter: String): String {
        val request = GradleJobRequest(operation, tasks, testFilter)
        val id = UUID.randomUUID().toString()
        worker.startJob(tree, projectName, id, request, beforeLaunch = {
            verifyRoot()
            execution.enforceLiveToolScope("gradle_start_job", JsonObject(emptyMap()))
        }) { execution.recordGradleJob(id, uri, root, request.operation) }
        report("已请求 Gradle 作业 · ${tasks.joinToString("、").ifBlank { "列出任务" }}")
        return buildJsonObject {
            put("job_id", id)
            put("state", "submitted")
        }.toString()
    }

    override fun listGradleJobs(): String {
        tree.checkAccess()
        return JsonArray(execution.record.gradleJobs.filter(::owns).map { JsonPrimitive(it.jobId) }).toString()
    }

    override suspend fun gradleJobStatus(id: String, waitSeconds: Int): String {
        requireJob(id)
        val status = worker.jobStatus(id, waitSeconds)
        return status?.asToolResult(id) ?: buildJsonObject {
            put("job_id", id)
            put("state", "unavailable")
            put("message", "构建器尚未登记此作业或记录已清理")
        }.toString()
    }

    override suspend fun gradleJobLog(id: String, offset: Int) = gradleJobLog(id, offset.toLong())

    override suspend fun gradleJobLog(id: String, offset: Long): String {
        requireJob(id)
        val page = worker.jobLog(id, offset, 8192)
        return "byte_offset=$offset next_offset=${page.nextOffset} log_size=${page.logSize}\n${page.text}"
    }

    override suspend fun cancelGradleJob(id: String): String {
        requireJob(id)
        return checkNotNull(worker.cancelJob(id)) { "构建器未找到此作业" }.asToolResult(id)
    }

    suspend fun currentJobsOutcome(redact: (String) -> String): String? =
        execution.record.currentGradleOutcome(uri, redact) { worker.jobStatus(it) }

    private fun owns(ref: StudioGradleJobRef) = root?.let(ref::belongsTo) ?: (ref.project == uri && ref.projectId == null)

    private suspend fun requireJob(id: String) {
        checkedGradleJobId(id)
        verifyRoot()
        check(execution.record.gradleJobs.any { it.jobId == id && owns(it) }) { "作业不属于当前工程会话" }
        runInterruptible { tree.checkAccess() }
    }
}

/** One status response from the worker; an identical request can be retried at the same source snapshot. */
internal data class GradleOutcomeStatus(
    val operation: String, val tasks: List<String>, val testFilter: String,
    val state: String, val label: String, val counts: String?, val message: String,
)
internal fun GradleJobStatus.toOutcome() = GradleOutcomeStatus(operation, tasks, testFilter, state, label, counts, message)

internal suspend fun StudioTaskRecord.currentGradleOutcome(
    uri: String, redact: (String) -> String = { it }, lookup: suspend (String) -> GradleJobStatus?,
): String? = selectGradleOutcome(uri, redact) { lookup(it)?.toOutcome() }

internal suspend fun StudioTaskRecord.selectGradleOutcome(
    uri: String, redact: (String) -> String = { it }, lookup: suspend (String) -> GradleOutcomeStatus?,
): String? {
    val scoped = gradleJobs.asReversed().filter { it.project == uri && it.changeId == changeId }
    if (scoped.isEmpty()) {
        requireCompleteGradleHistory(null)
        return null
    }
    // Do not query another snapshot, even if it contained a failure or an unresolved job.
    val current = scoped.takeWhile { isCurrentGradleJob(it.jobId) }
    if (current.isEmpty()) {
        requireCompleteGradleHistory(null)
        return "修改前提交的 Gradle 作业不计入当前验证"
    }
    return summarizeGradleJobs(current, lookup, { it }, redact).also { requireCompleteGradleHistory(null) }
}

/** The multi-project finish path must query this precise grant and its own last edit boundary. */
internal suspend fun <T> StudioTaskRecord.crossProjectGradleOutcome(
    root: StudioProjectRoot, lookup: suspend (String) -> T?, describe: (T) -> GradleOutcomeStatus,
    redact: (String) -> String = { it }, onUnsuccessful: (String, T) -> Unit,
): String? {
    val current = gradleJobs.asReversed().filter { it.belongsTo(root) && crossProjectJobIsCurrent(root, it.jobId) }
    return try {
        val outcome = if (current.isEmpty()) null else summarizeGradleJobs(
            current, lookup, describe, redact, onUnsuccessful, root.studioTaskLabel() + " · ",
        )
        requireCompleteGradleHistory(root)
        outcome?.let(redact)
    } catch (hold: TaskHold) {
        throw TaskHold(hold.phase, redact(hold.message.orEmpty()), hold)
    }
}

private fun StudioTaskRecord.requireCompleteGradleHistory(root: StudioProjectRoot?) {
    if (hasGradleHistoryGap(root)) {
        val scope = root?.let { it.studioTaskLabel() + " · " }.orEmpty()
        throw TaskHold(RunPhase.REVIEW, scope + "较早 Gradle 作业未能核验；请另起一轮，只核验所需的构建或测试。")
    }
}

private suspend fun <T> summarizeGradleJobs(
    current: List<StudioGradleJobRef>, lookup: suspend (String) -> T?, describe: (T) -> GradleOutcomeStatus,
    redact: (String) -> String, onUnsuccessful: (String, T) -> Unit = { _, _ -> }, context: String = "",
): String {
    val seen = mutableSetOf<Triple<String, List<String>, String>>()
    val outcomes = mutableListOf<String>()
    var listed = false
    for (ref in current) {
        val reply = lookup(ref.jobId) ?: throw TaskHold(RunPhase.REVIEW, "${context}Gradle 作业待确认 · ${ref.jobId}")
        val status = describe(reply)
        if (status.operation == "list" && (listed || outcomes.isNotEmpty())) continue
        if (status.operation in setOf("test", "task") && status.tasks.isNotEmpty() &&
            !seen.add(Triple(status.operation, status.tasks, status.testFilter))) continue
        val title = status.tasks.joinToString("、").ifBlank { if (status.operation == "list") "列出 Gradle 任务" else "Gradle 作业" }
        val selection = if (status.testFilter.isEmpty()) title else "$title --tests ${status.testFilter}"
        val outcome = "$selection · ${status.label}" + (status.counts?.let { " · $it" } ?: "")
        if (status.state != "succeeded") {
            onUnsuccessful(ref.jobId, reply)
            val diagnostic = redact(status.message).take(180)
            throw TaskHold(RunPhase.REVIEW, "$context$outcome · $diagnostic")
        }
        if (status.operation == "list") listed = true else outcomes += outcome
    }
    return outcomes.joinToString("；").ifBlank { "已列出 Gradle 任务" }
}
