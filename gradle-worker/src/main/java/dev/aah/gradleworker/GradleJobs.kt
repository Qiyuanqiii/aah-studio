package dev.aah.gradleworker

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

internal const val AAH_PACKAGE = "dev.aah"
internal const val BUILD_PERMISSION = "dev.aah.gradleworker.permission.BUILD"
private val jobIdPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

internal fun requireJobId(value: String?): String =
    requireNotNull(value?.takeIf(jobIdPattern::matches)) { "Gradle 任务 ID 无效" }

internal fun isProjectArchive(uri: Uri): Boolean {
    val segments = uri.pathSegments
    return uri.scheme == "content" && uri.authority == "$AAH_PACKAGE.project-apks" &&
        uri.query == null && uri.fragment == null && segments.size == 2 &&
        segments.first() == "gradle-inputs" && segments.last().endsWith(".zip") &&
        '/' !in segments.last()
}

internal data class GradleJobRequest(
    val id: String,
    val projectName: String,
    val operation: String,
    val selection: GradleSelection,
) {
    init {
        val valid = when (operation) {
            "list" -> selection.listTasks
            "task" -> !selection.listTasks && selection.testFilter == null
            "test" -> selection.tasks.size == 1 && selection.testTasks.size == 1
            else -> false
        }
        require(valid) { "Gradle 操作与所选任务不匹配" }
    }
}

internal enum class JobState(val wireValue: String) {
    AWAITING_APPROVAL("awaiting_approval"),
    RUNNING("running"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    CANCELLED("cancelled"),
    INTERRUPTED("interrupted"),
}

internal data class GradleJobStatus(
    val request: GradleJobRequest,
    val state: JobState,
    val message: String,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    val exitCode: Int? = null,
    val tests: JUnitSummary? = null,
) {
    fun update(state: JobState, message: String) =
        copy(state = state, message = message.take(1000), updatedAt = System.currentTimeMillis())

    fun toJson(): JSONObject = JSONObject().apply {
        put("jobId", request.id)
        put("projectName", request.projectName)
        put("operation", request.operation)
        put("tasks", JSONArray(request.selection.tasks))
        put("testFilter", request.selection.testFilter)
        put("state", state.wireValue)
        put("message", message)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        exitCode?.let { put("exitCode", it) }
        tests?.let { summary ->
            put("tests", summary.tests)
            put("failures", summary.failures)
            put("errors", summary.errors)
            put("skipped", summary.skipped)
        }
    }

    companion object {
        fun fromJson(json: JSONObject): GradleJobStatus {
            val operation = json.getString("operation")
            val tasks = json.getJSONArray("tasks")
            val request = GradleJobRequest(
                json.getString("jobId"), json.getString("projectName"), operation,
                GradleSelection(
                    List(tasks.length(), tasks::getString),
                    if (json.has("testFilter")) json.getString("testFilter") else null,
                    operation == "list",
                ),
            )
            val tests = if (json.has("tests")) JUnitSummary(
                json.getLong("tests"), json.getLong("failures"), json.getLong("errors"), json.getLong("skipped"),
            ) else null
            return GradleJobStatus(
                request, JobState.entries.first { it.wireValue == json.getString("state") }, json.getString("message"),
                json.getLong("createdAt"), json.getLong("updatedAt"),
                if (json.has("exitCode")) json.getInt("exitCode") else null, tests,
            )
        }
    }
}

internal class GradleJobs private constructor(private val app: Context) {
    private val directory = app.noBackupFilesDir.resolve("gradle-jobs")
    private val awaiting = mutableSetOf<String>()
    private var active: ActiveJob? = null

    private class ActiveJob(val id: String, var thread: Thread? = null, var stopAs: JobState? = null)

    @Synchronized
    fun register(request: GradleJobRequest): GradleJobStatus {
        status(request.id)?.let {
            require(it.request == request) { "Gradle 任务 ID 已被使用" }
            return it
        }
        val initial = GradleJobStatus(request, JobState.AWAITING_APPROVAL, "等待确认", System.currentTimeMillis())
        return save(initial).also { awaiting.add(request.id) }
    }

    @Synchronized
    fun status(id: String): GradleJobStatus? {
        val file = statusFile(id)
        val bytes = try {
            file.readFully()
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            return null
        }
        val job = GradleJobStatus.fromJson(JSONObject(bytes.toString(Charsets.UTF_8)))
        val interrupted = when (job.state) {
            JobState.AWAITING_APPROVAL -> id !in awaiting
            JobState.RUNNING -> active?.id != id
            else -> false
        }
        return if (interrupted) save(job.update(JobState.INTERRUPTED, "Gradle 构建器已退出，任务中断")) else job
    }

    @Synchronized
    fun approve(id: String): Boolean {
        val job = status(id)?.takeIf { it.state == JobState.AWAITING_APPROVAL } ?: return false
        check(active == null) { "已有 Gradle 任务正在运行" }
        save(job.update(JobState.RUNNING, "正在启动 Gradle"))
        awaiting.remove(id)
        active = ActiveJob(id)
        return true
    }

    @Synchronized
    fun completeAwaiting(id: String, state: JobState, message: String) {
        val job = status(id)?.takeIf { it.state == JobState.AWAITING_APPROVAL } ?: return
        save(job.update(state, message))
        awaiting.remove(id)
    }

    @Synchronized
    fun start(id: String, project: Uri, finished: () -> Unit): Boolean {
        val work = active?.takeIf { it.id == id && it.thread == null } ?: return false
        val request = checkNotNull(status(id)).request
        val worker = thread(start = false, name = "gradle-job") { execute(request, project, finished) }
        work.thread = worker
        worker.start()
        return true
    }

    @Synchronized
    fun launchFailed(id: String, message: String) {
        if (active?.id != id || active?.thread != null) return
        val job = checkNotNull(status(id))
        save(job.update(JobState.FAILED, message))
        active = null
    }

    @Synchronized
    fun cancel(id: String): GradleJobStatus? {
        val job = status(id) ?: return null
        return when (job.state) {
            JobState.AWAITING_APPROVAL -> save(job.update(JobState.CANCELLED, "已取消 Gradle 任务"))
                .also { awaiting.remove(id) }
            JobState.RUNNING -> stop(job, JobState.CANCELLED)
            else -> job
        }
    }

    @Synchronized
    fun interrupt(id: String) {
        status(id)?.takeIf { it.state == JobState.RUNNING }?.let { stop(it, JobState.INTERRUPTED) }
    }

    fun logFile(id: String): File = directory.resolve("$id.log")

    private fun stop(job: GradleJobStatus, state: JobState): GradleJobStatus {
        val work = checkNotNull(active)
        if (work.stopAs != null) return job
        val worker = work.thread
        if (worker == null) return save(job.update(state, stopMessage(state))).also { active = null }
        work.stopAs = state
        worker.interrupt()
        return if (state == JobState.CANCELLED) save(job.update(JobState.RUNNING, "正在取消 Gradle 任务")) else job
    }

    private fun execute(request: GradleJobRequest, project: Uri, finished: () -> Unit) {
        var result: BuildResult? = null
        var error: String? = null
        var interrupted = false
        try {
            result = GradleBuild(app).run(project, request.selection, logFile(request.id)) { progress ->
                updateProgress(request.id, progress)
            }
        } catch (_: InterruptedException) {
            interrupted = true
        } catch (failure: Exception) {
            Log.w(TAG, "Gradle 任务失败", failure)
            error = failure.message ?: failure.javaClass.simpleName
        } finally {
            try {
                complete(request.id, result, error, interrupted)
            } finally {
                finished()
            }
        }
    }

    @Synchronized
    private fun updateProgress(id: String, message: String) {
        if (active?.id != id || active?.stopAs != null) return
        status(id)?.let { save(it.update(JobState.RUNNING, message)) }
    }

    @Synchronized
    private fun complete(id: String, result: BuildResult?, error: String?, interrupted: Boolean) {
        val work = active?.takeIf { it.id == id } ?: return
        try {
            val job = checkNotNull(status(id))
            val state = work.stopAs ?: when {
                interrupted -> JobState.INTERRUPTED
                result?.exitCode == 0 -> JobState.SUCCEEDED
                else -> JobState.FAILED
            }
            var message = when (state) {
                JobState.SUCCEEDED -> "Gradle 任务完成"
                JobState.FAILED -> error ?: result?.failure ?: "Gradle 任务失败"
                else -> stopMessage(state)
            }
            if (error != null && state == JobState.FAILED) {
                try {
                    logFile(id).appendText("$message\n")
                } catch (failure: IOException) {
                    Log.w(TAG, "无法写入 Gradle 日志", failure)
                    message += "\n无法写入 Gradle 日志"
                }
            }
            save(job.update(state, message).copy(exitCode = result?.exitCode, tests = result?.tests))
        } finally {
            active = null
        }
    }

    private fun stopMessage(state: JobState) =
        if (state == JobState.CANCELLED) "已取消 Gradle 任务" else "Gradle 任务中断"

    private fun statusFile(id: String) = AtomicFile(directory.resolve("$id.json"))

    private fun save(job: GradleJobStatus): GradleJobStatus {
        check(directory.isDirectory || directory.mkdirs()) { "无法保存 Gradle 任务" }
        val file = statusFile(job.request.id)
        val stream = file.startWrite()
        try {
            stream.write(job.toJson().toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
        return job
    }

    companion object {
        private const val TAG = "AAHGradleWorker"
        private var instance: GradleJobs? = null

        @Synchronized
        fun of(context: Context): GradleJobs = instance ?: GradleJobs(context.applicationContext).also { instance = it }
    }
}
