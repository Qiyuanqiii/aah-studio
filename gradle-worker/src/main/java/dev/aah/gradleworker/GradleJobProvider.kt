package dev.aah.gradleworker

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

class GradleJobProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val app = checkNotNull(context)
        // ContentProvider.call does not enforce the manifest's read and write permissions.
        app.enforceCallingPermission(BUILD_PERMISSION, null)
        if (callingPackage != AAH_PACKAGE ||
            app.packageManager.checkSignatures(Binder.getCallingUid(), Process.myUid()) != PackageManager.SIGNATURE_MATCH
        ) {
            throw SecurityException("Gradle 任务仅对同签名的 AAH 开放")
        }
        if (method == "readiness" || method == "dependencyHashes") {
            val hashes = if (method == "dependencyHashes") {
                require(arg == null && extras != null && extras.keySet() == setOf("hashes")) { "依赖检查参数无效" }
                requireNotNull(extras.getStringArrayList("hashes")) { "依赖检查需要 SHA-256 列表" }
            } else {
                require(arg == null && (extras == null || extras.isEmpty)) { "构建器检查不接受工程或任务参数" }
                null
            }
            val evidence = WorkerReadiness.dependencies(BuildArchives.dependencyArchive(app), hashes)
            return Bundle().apply {
                putInt("version", 1)
                putString("gradleVersion", GradleBuild.VERSION)
                putString("dependencies", evidence.state.wireValue)
                if (hashes == null) putString("toolchain", WorkerReadiness.toolchain(app).wireValue)
                evidence.missingHashes?.let { putStringArrayList("missingHashes", ArrayList(it)) }
            }
        }
        val id = requireJobId(arg)
        val jobs = GradleJobs.of(app)
        return when (method) {
            "status", "cancel" -> {
                require(extras == null || extras.isEmpty) { "Gradle 任务请求参数无效" }
                val job = if (method == "status") jobs.status(id) else jobs.cancel(id)
                job?.toBundle(gradleLogSize(jobs.logFile(id))) ?: missingJob()
            }
            "log" -> {
                require(extras == null || extras.keySet().all { it == "offset" || it == "limit" }) {
                    "Gradle 日志请求参数无效"
                }
                val offset = if (extras?.containsKey("offset") == true) extras.getLong("offset", -1) else 0L
                val limit = if (extras?.containsKey("limit") == true) extras.getInt("limit", -1) else 32 * 1024
                require(offset >= 0 && limit >= 4) { "Gradle 日志分页参数无效" }
                if (jobs.status(id) == null) return missingJob()
                val page = readGradleLog(jobs.logFile(id), offset, limit.coerceAtMost(64 * 1024))
                Bundle().apply {
                    putBoolean("found", true)
                    putByteArray("data", page.data)
                    putLong("nextOffset", page.nextOffset)
                    putLong("logSize", page.size)
                }
            }
            else -> throw IllegalArgumentException("未知 Gradle 任务请求")
        }
    }

    private fun GradleJobStatus.toBundle(logSize: Long) = Bundle().apply {
        putBoolean("found", true)
        putString("jobId", request.id)
        putString("state", state.wireValue)
        putString("message", message)
        putString("operation", request.operation)
        putStringArrayList("tasks", ArrayList(request.selection.tasks))
        request.selection.testFilter?.let { putString("testFilter", it) }
        putLong("createdAt", createdAt)
        putLong("updatedAt", updatedAt)
        putLong("logSize", logSize)
        exitCode?.let { putInt("exitCode", it) }
        tests?.let {
            putLong("tests", it.tests)
            putLong("failures", it.failures)
            putLong("errors", it.errors)
            putLong("skipped", it.skipped)
        }
    }

    private fun missingJob() = Bundle().apply { putBoolean("found", false) }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        throw UnsupportedOperationException()

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
