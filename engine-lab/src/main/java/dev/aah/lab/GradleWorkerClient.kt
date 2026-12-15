package dev.aah.lab

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal data class GradleApkResult(val apk: ProjectApk, val diagnostics: String, val testReport: String?)

internal class GradleWorkerClient(
    private val activity: ComponentActivity,
    private val onRestoredResult: (Uri, ActivityResult, File) -> Unit,
) {
    private data class PendingBuild(
        val project: Uri,
        val archiveName: String,
        val reply: CompletableDeferred<ActivityResult>? = null,
        val discarded: Boolean = false,
        val jobId: String? = null,
    )

    private val worker = "dev.aah.gradleworker"
    private var pending: PendingBuild? = null
    private val launcher = activity.activityResultRegistry.register(
        "gradle-build", activity, ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val build = pending ?: return@register
        pending = null
        if (build.jobId != null) {
            if (result.resultCode != Activity.RESULT_OK || result.data?.getStringExtra("jobId") != build.jobId) {
                releaseInput(archiveFile(build.archiveName))
            }
            return@register
        }
        val archive = archiveFile(build.archiveName)
        val waiting = build.reply ?: liveBuilds[build.archiveName]
        if (!build.discarded && waiting == null) onRestoredResult(build.project, result, archive)
        else {
            releaseInput(archive)
            if (build.discarded) waiting?.cancel() else waiting?.complete(result)
        }
    }

    fun savePendingBuild(): Bundle? = pending?.let { build ->
        Bundle().apply {
            putString("project", build.project.toString())
            putString("archive", build.archiveName)
            putBoolean("discarded", build.discarded)
            putString("jobId", build.jobId)
        }
    }

    fun restorePendingBuild(state: Bundle?) {
        val project = state?.getString("project") ?: return
        val archiveName = state.getString("archive") ?: return
        if (!archiveName.matches(Regex("(?:project|job)-[a-f0-9-]{36}\\.zip"))) return
        val jobId = state.getString("jobId")
        if (jobId != null && archiveName != "job-${checkedGradleJobId(jobId)}.zip") return
        pending = PendingBuild(Uri.parse(project), archiveName, discarded = state.getBoolean("discarded"), jobId = jobId)
    }

    fun discardPendingBuild() {
        val build = pending?.takeUnless { it.discarded || it.jobId != null } ?: return
        // Keep the launch reserved until Android delivers its result.
        pending = build.copy(reply = null, discarded = true)
        releaseInput(archiveFile(build.archiveName))
    }

    fun installed(): Boolean = activity.packageManager.checkSignatures(activity.packageName, worker) ==
        PackageManager.SIGNATURE_MATCH

    fun supportsJobs(): Boolean = installed() &&
        activity.packageManager.resolveContentProvider(JOBS_URI.authority.orEmpty(), 0)?.packageName == worker

    suspend fun startJob(tree: AndroidProjectTree, projectName: String, id: String, request: GradleJobRequest,
        register: () -> Unit) = withContext(Dispatchers.IO) {
        check(supportsJobs()) { "请安装支持作业的同签名 Gradle 构建器" }
        check(runInterruptible { tree.hasGradleWrapper() }) { "此工程没有 Gradle Wrapper 配置" }
        val archive = jobArchive(id)
        archive.parentFile?.mkdirs()
        check(archive.createNewFile()) { "无法创建 Gradle 作业工程归档" }
        var launched = false
        try {
            val input = inputUri(archive)
            runInterruptible { tree.writeGradleArchive(archive) }
            val intent = Intent("dev.aah.gradleworker.BUILD").setClassName(worker, "$worker.BuildActivity")
                .setDataAndType(input, "application/zip")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra("projectName", projectName)
                .putExtra("jobId", id)
                .putExtra("operation", request.operation)
                .putStringArrayListExtra("tasks", ArrayList(request.tasks))
            if (request.testFilter.isNotEmpty()) intent.putExtra("testFilter", request.testFilter)
            register()
            withContext(Dispatchers.Main.immediate) {
                check(pending == null) { "上一次构建器页面尚未返回" }
                pending = PendingBuild(tree.uri, archive.name, jobId = id)
                try {
                    activity.grantUriPermission(worker, input, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    launcher.launch(intent)
                    launched = true
                } catch (failure: Exception) {
                    pending = null
                    throw failure
                }
            }
        } finally {
            if (!launched) releaseInput(archive)
        }
    }

    suspend fun jobStatus(id: String, waitSeconds: Int = 0): GradleJobStatus? = withContext(Dispatchers.IO) {
        require(waitSeconds in 0..120) { "等待时间必须在 0 至 120 秒之间" }
        val deadline = android.os.SystemClock.elapsedRealtime() + waitSeconds * 1000L
        var status: GradleJobStatus?
        do {
            status = callJob("status", id)?.let(::GradleJobStatus)
            if (status?.terminal == true) {
                releaseInput(jobArchive(id))
                break
            }
            if (android.os.SystemClock.elapsedRealtime() >= deadline) break
            delay(1000)
        } while (true)
        status
    }

    suspend fun jobLog(id: String, offset: Long, limit: Int): GradleJobLog = withContext(Dispatchers.IO) {
        require(offset >= 0 && limit in 4..65_536) { "日志分页参数无效" }
        val result = callJob("log", id, Bundle().apply {
            putLong("offset", offset)
            putInt("limit", limit)
        }) ?: error("构建器未找到此作业")
        GradleJobLog(redactTaskText(result.getByteArray("data")?.toString(Charsets.UTF_8).orEmpty()),
            result.getLong("nextOffset"), result.getLong("logSize"))
    }

    suspend fun cancelJob(id: String): GradleJobStatus? = withContext(Dispatchers.IO) {
        callJob("cancel", id)?.let(::GradleJobStatus)?.also { if (it.terminal) releaseInput(jobArchive(id)) }
    }

    private fun callJob(method: String, id: String, extras: Bundle? = null): Bundle? {
        check(supportsJobs()) { "Gradle 构建器不可用" }
        return activity.contentResolver.call(JOBS_URI, method, checkedGradleJobId(id), extras)
            ?.takeIf { it.getBoolean("found") }
    }

    suspend fun build(tree: AndroidProjectTree, projectName: String, report: (String) -> Unit, capture: (File) -> Unit = {}): GradleApkResult = withContext(Dispatchers.IO) {
        check(installed()) { "请安装与 AAH 签名一致的 Gradle 构建器" }
        val archive = archiveFile("project-${UUID.randomUUID()}.zip")
        archive.parentFile?.mkdirs()
        check(archive.createNewFile()) { "无法创建 Gradle 工程归档" }
        var launched = false
        try {
            val input = inputUri(archive)
            runInterruptible { tree.writeGradleArchive(archive); capture(archive) }
            val intent = Intent("dev.aah.gradleworker.BUILD").setClassName(worker, "$worker.BuildActivity")
                .setDataAndType(input, "application/zip")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra("projectName", projectName)
            val result = withContext(Dispatchers.Main.immediate) {
                check(pending == null) { "上一项 Gradle 构建尚未返回" }
                val reply = CompletableDeferred<ActivityResult>()
                pending = PendingBuild(tree.uri, archive.name, reply)
                liveBuilds[archive.name] = reply
                try {
                    launcher.launch(intent)
                    launched = true
                } catch (failure: Exception) {
                    pending = null
                    throw failure
                }
                reply.await()
            }
            readResult(result, report)
        } finally {
            liveBuilds.remove(archive.name)
            // Once launched, the result callback owns the input across activity recreation.
            if (!launched) releaseInput(archive)
        }
    }

    suspend fun readResult(result: ActivityResult, report: (String) -> Unit): GradleApkResult {
        check(result.resultCode == Activity.RESULT_OK) { "Gradle 构建已取消或中断" }
        check(installed()) { "请安装与 AAH 签名一致的 Gradle 构建器" }
        val response = checkNotNull(result.data) { "构建器没有返回结果" }
        val diagnostics = response.getStringExtra("diagnostics").orEmpty().takeLast(12_000)
        try {
            if (response.getIntExtra("exitCode", -1) != 0) {
                val lines = diagnostics.lines()
                val error = lines.firstOrNull { it.startsWith("e: ") || " error:" in it }
                    ?: lines.dropWhile { "* What went wrong:" !in it }.drop(1).take(8).joinToString("\n").trim()
                throw IllegalStateException((error.ifBlank { "Gradle 构建失败" } + "\n" + diagnostics.takeLast(5500)).trim())
            }
            val uri = checkNotNull(response.data) { "Gradle 未返回可安装 APK。\n$diagnostics" }
            check(uri.scheme == "content" && activity.packageManager.resolveContentProvider(uri.authority.orEmpty(), 0)?.packageName == worker) {
                "Gradle 构建器返回的 APK 地址无效"
            }
            val published = File(activity.filesDir, "project-apks").apply { mkdirs() }
            val apk = published.resolve("${UUID.randomUUID()}.apk")
            check(apk.createNewFile()) { "无法创建 APK 产物文件" }
            try {
                runInterruptible {
                    checkNotNull(activity.contentResolver.openInputStream(uri)).use { source ->
                        apk.outputStream().use { target ->
                            val buffer = ByteArray(64 * 1024)
                            var bytes = 0L
                            while (true) {
                                val n = source.read(buffer)
                                if (n < 0) break
                                bytes += n
                                check(bytes <= 256L * 1024 * 1024) { "APK 超过 256 MiB" }
                                target.write(buffer, 0, n)
                            }
                        }
                    }
                }
                val info = checkNotNull(activity.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES))
                check(info.signingInfo?.apkContentsSigners?.isNotEmpty() == true) { "Gradle 未返回有效签名 APK" }
                val tests = passedGradleTests { response.getLongExtra(it, -1L) }
                return GradleApkResult(ProjectApk(apk, info.packageName), diagnostics, tests)
            } catch (failure: Throwable) {
                apk.delete()
                throw failure
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (diagnostics.isNotBlank()) report(diagnostics)
            throw failure
        }
    }

    private fun archiveFile(name: String) = File(File(activity.cacheDir, "gradle-inputs"), name)
    private fun jobArchive(id: String) = archiveFile("job-${checkedGradleJobId(id)}.zip")

    private fun inputUri(archive: File) =
        FileProvider.getUriForFile(activity, activity.packageName + ".project-apks", archive)

    internal fun releaseInput(archive: File) {
        if (!archive.exists()) return
        try {
            activity.revokeUriPermission(worker, inputUri(archive), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (failure: RuntimeException) {
            Log.w("AAH", "无法撤销 Gradle 工程归档授权", failure)
        } finally {
            archive.delete()
        }
    }

    private companion object {
        val liveBuilds = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<ActivityResult>>()
        val JOBS_URI: Uri = Uri.parse("content://dev.aah.gradleworker.jobs")
    }
}
