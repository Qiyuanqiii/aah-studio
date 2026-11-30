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
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal class GradleWorkerClient(
    private val activity: ComponentActivity,
    private val onRestoredResult: (Uri, ActivityResult) -> Unit,
) {
    private data class PendingBuild(
        val project: Uri,
        val archiveName: String,
        val reply: CompletableDeferred<ActivityResult>? = null,
        val discarded: Boolean = false,
    )

    private val worker = "dev.aah.gradleworker"
    private var pending: PendingBuild? = null
    private val launcher = activity.activityResultRegistry.register(
        "gradle-build", activity, ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val build = pending ?: return@register
        pending = null
        releaseInput(archiveFile(build.archiveName))
        if (!build.discarded) {
            if (build.reply != null) build.reply.complete(result)
            else onRestoredResult(build.project, result)
        }
    }

    fun savePendingBuild(): Bundle? = pending?.let { build ->
        Bundle().apply {
            putString("project", build.project.toString())
            putString("archive", build.archiveName)
            putBoolean("discarded", build.discarded)
        }
    }

    fun restorePendingBuild(state: Bundle?) {
        val project = state?.getString("project") ?: return
        val archiveName = state.getString("archive") ?: return
        if (!archiveName.matches(Regex("project-[a-f0-9-]{36}\\.zip"))) return
        pending = PendingBuild(Uri.parse(project), archiveName, discarded = state.getBoolean("discarded"))
    }

    fun discardPendingBuild() {
        val build = pending?.takeUnless { it.discarded } ?: return
        // Keep the launch reserved until Android delivers its result.
        pending = build.copy(reply = null, discarded = true)
        releaseInput(archiveFile(build.archiveName))
    }

    fun installed(): Boolean = activity.packageManager.checkSignatures(activity.packageName, worker) ==
        PackageManager.SIGNATURE_MATCH

    suspend fun build(tree: AndroidProjectTree, projectName: String, report: (String) -> Unit): Pair<ProjectApk, String> = withContext(Dispatchers.IO) {
        check(installed()) { "请安装与 AAH 签名一致的 Gradle 构建器" }
        val archive = archiveFile("project-${UUID.randomUUID()}.zip")
        archive.parentFile?.mkdirs()
        check(archive.createNewFile()) { "无法创建 Gradle 工程归档" }
        var launched = false
        try {
            val input = inputUri(archive)
            runInterruptible { tree.writeGradleArchive(archive) }
            val intent = Intent("dev.aah.gradleworker.BUILD").setClassName(worker, "$worker.BuildActivity")
                .setDataAndType(input, "application/zip")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra("projectName", projectName)
            val result = withContext(Dispatchers.Main.immediate) {
                check(pending == null) { "上一项 Gradle 构建尚未返回" }
                val reply = CompletableDeferred<ActivityResult>()
                pending = PendingBuild(tree.uri, archive.name, reply)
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
            // Once launched, the result callback owns the input across activity recreation.
            if (!launched) releaseInput(archive)
        }
    }

    suspend fun readResult(result: ActivityResult, report: (String) -> Unit): Pair<ProjectApk, String> {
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
                return ProjectApk(apk, info.packageName) to diagnostics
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

    private fun inputUri(archive: File) =
        FileProvider.getUriForFile(activity, activity.packageName + ".project-apks", archive)

    private fun releaseInput(archive: File) {
        try {
            activity.revokeUriPermission(worker, inputUri(archive), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (failure: RuntimeException) {
            Log.w("AAH", "无法撤销 Gradle 工程归档授权", failure)
        } finally {
            archive.delete()
        }
    }
}
