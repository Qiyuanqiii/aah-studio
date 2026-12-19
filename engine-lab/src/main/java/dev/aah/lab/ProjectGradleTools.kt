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
        }) { execution.recordGradleJob(id, uri, root) }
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

    override suspend fun gradleJobLog(id: String, offset: Int): String {
        requireJob(id)
        val page = worker.jobLog(id, offset.toLong(), 8192)
        return "byte_offset=$offset next_offset=${page.nextOffset} log_size=${page.logSize}\n${page.text}"
    }

    override suspend fun cancelGradleJob(id: String): String {
        requireJob(id)
        return checkNotNull(worker.cancelJob(id)) { "构建器未找到此作业" }.asToolResult(id)
    }

    suspend fun currentJobsOutcome(): String? = execution.record.currentGradleOutcome(uri) { worker.jobStatus(it) }

    private fun owns(ref: StudioGradleJobRef) = root?.let(ref::belongsTo) ?: (ref.project == uri && ref.projectId == null)

    private suspend fun requireJob(id: String) {
        checkedGradleJobId(id)
        verifyRoot()
        check(execution.record.gradleJobs.any { it.jobId == id && owns(it) }) { "作业不属于当前工程会话" }
        runInterruptible { tree.checkAccess() }
    }
}

internal suspend fun StudioTaskRecord.currentGradleOutcome(
    uri: String, lookup: suspend (String) -> GradleJobStatus?,
): String? {
    val jobId = gradleJobs.lastOrNull { it.project == uri && it.changeId == changeId }?.jobId ?: return null
    // Old jobs must neither satisfy verification nor block a later, independently verified build.
    if (!isCurrentGradleJob(jobId)) return "修改前提交的 Gradle 作业不计入当前验证"
    val status = lookup(jobId) ?: throw TaskHold(RunPhase.REVIEW, "Gradle 作业待确认 · $jobId")
    val outcome = "Gradle 作业${status.label}" + (status.counts?.let { " · $it" } ?: "")
    if (status.state != "succeeded") throw TaskHold(RunPhase.REVIEW, "$outcome · ${status.message.take(180)}")
    return outcome
}
