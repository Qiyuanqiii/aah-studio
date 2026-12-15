package dev.aah.lab

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal class ProjectInstallation(private val activity: ComponentActivity) {
    private var pending: CompletableDeferred<Unit>? = null
    private val launcher = activity.activityResultRegistry.register(
        "install-task-apk", activity, ActivityResultContracts.StartActivityForResult(),
    ) {
        val result = pending
        pending = null
        result?.complete(Unit)
    }

    suspend fun install(
        project: ProjectSession, apk: ProjectApk,
        checkScope: () -> Unit = {}, beforeInstall: () -> Unit = {},
    ): JsonObject {
        val identity = runInterruptible(Dispatchers.IO) { inspectProjectArtifact(activity, apk) }
        when (projectInstallStart(installedMatches(identity), activity.packageManager.canRequestPackageInstalls())) {
            ProjectInstallStart.INSTALLED -> return installedReceipt(identity)
            ProjectInstallStart.SOURCE_PERMISSION -> {
                openAndWait(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")), checkScope)
                checkScope()
                if (!activity.packageManager.canRequestPackageInstalls())
                    throw ProjectInstallRefused("blocked", "系统未授权 AAH 安装应用")
            }
            ProjectInstallStart.PROCEED -> Unit
        }
        withContext(Dispatchers.Main.immediate) { check(project.apk == apk) { "当前构建产物已变更" } }
        commit(apk, identity, beforeInstall)
        val verified = withTimeoutOrNull(6_000) {
            while (!installedMatches(identity)) delay(175)
            true
        } ?: false
        if (!verified) throw ProjectInstallRefused("unknown", "系统安装器返回后，未找到与本次 APK 一致的已安装应用")
        return installedReceipt(identity)
    }

    private fun installedReceipt(identity: ProjectArtifactIdentity) = buildJsonObject {
        put("status", "installed")
        put("package", identity.applicationId)
        put("sha256", identity.sha256)
    }

    /** The session result is the only place a refused install reports its status and reason. */
    private suspend fun commit(apk: ProjectApk, identity: ProjectArtifactIdentity, beforeInstall: () -> Unit) {
        val installer = activity.packageManager.packageInstaller
        val action = activity.packageName + ".install-result"
        val results = Channel<Intent>(Channel.UNLIMITED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { intent?.let { results.trySend(it) } }
        }
        var session: PackageInstaller.Session? = null
        var sessionId = -1
        var settled = false
        try {
            ContextCompat.registerReceiver(activity, receiver, IntentFilter(action), ContextCompat.RECEIVER_EXPORTED)
            val (id, opened) = withContext(Dispatchers.IO) {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(identity.applicationId)
                val created = installer.createSession(params)
                val open = installer.openSession(created)
                open.openWrite("base.apk", 0, apk.file.length()).use { output ->
                    apk.file.inputStream().use { it.copyTo(output) }
                    open.fsync(output)
                }
                created to open
            }
            sessionId = id
            session = opened
            withContext(Dispatchers.Main.immediate) { beforeInstall() }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val callback = PendingIntent.getBroadcast(activity, id, Intent(action).setPackage(activity.packageName), flags)
            withContext(Dispatchers.IO) { opened.commit(callback.intentSender) }
            while (true) {
                val result = withTimeoutOrNull(150_000) { results.receive() }
                    ?: throw ProjectInstallRefused("unknown", "等待系统安装结果超时，请在系统中完成或取消后重试")
                if (result.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != id) continue
                val status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    val confirm = IntentCompat.getParcelableExtra(result, Intent.EXTRA_INTENT, Intent::class.java)
                        ?: throw ProjectInstallRefused("unknown", "系统安装器未提供确认页面")
                    openAndWait(confirm)
                    continue
                }
                settled = true
                if (status == PackageInstaller.STATUS_SUCCESS) return
                val message = result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                throw ProjectInstallRefused(projectInstallReason(status), message.ifBlank { "系统安装器未给出原因" })
            }
        } catch (refused: ProjectInstallRefused) {
            throw refused
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (changed: StudioTaskScopeChanged) {
            throw changed
        } catch (failure: Exception) {
            // Session setup and commit fail before the system reports anything, so no status exists to map.
            val reason = if (failure is SecurityException) "blocked" else "unknown"
            throw ProjectInstallRefused(reason, failure.message ?: failure.javaClass.simpleName)
        } finally {
            session?.close()
            results.close()
            runCatching { activity.unregisterReceiver(receiver) }
            if (!settled && sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
        }
    }

    private suspend fun installedMatches(identity: ProjectArtifactIdentity): Boolean = runInterruptible(Dispatchers.IO) {
        val info = try { activity.packageManager.getPackageInfo(identity.applicationId, PackageManager.GET_SIGNING_CERTIFICATES) }
        catch (_: PackageManager.NameNotFoundException) { return@runInterruptible false }
        if (info.packageName != identity.applicationId ||
            info.signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray()?.inputStream()?.studioHash() != identity.signer) return@runInterruptible false
        val installed = checkNotNull(info.applicationInfo)
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        check(installed.flags and systemFlags == 0) { "当前包名属于系统应用" }
        val file = File(installed.sourceDir)
        installed.splitSourceDirs.isNullOrEmpty() && file.length() == identity.bytes && projectApkSha256(file) == identity.sha256
    }

    private suspend fun openAndWait(intent: Intent, beforeLaunch: () -> Unit = {}) = withContext(Dispatchers.Main.immediate) {
        check(pending == null) { "请先关闭上一次系统安装页面" }
        beforeLaunch()
        val result = CompletableDeferred<Unit>()
        pending = result
        try { launcher.launch(intent) }
        catch (failure: Exception) { pending = null; throw failure }
        check(withTimeoutOrNull(150_000) { result.await(); true } == true) { "等待系统安装页面超时，请在系统中完成或取消后重试" }
    }
}

/** Stable semantics for a system installer status; the raw status message is reported next to it. */
internal fun projectInstallReason(status: Int): String = when (status) {
    PackageInstaller.STATUS_SUCCESS -> "installed"
    PackageInstaller.STATUS_FAILURE_BLOCKED -> "blocked"
    PackageInstaller.STATUS_FAILURE_CONFLICT -> "conflict"
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "incompatible"
    PackageInstaller.STATUS_FAILURE_INVALID -> "invalid"
    PackageInstaller.STATUS_FAILURE_STORAGE -> "storage"
    PackageInstaller.STATUS_FAILURE_ABORTED -> "aborted"
    else -> "unknown"
}

internal enum class ProjectInstallStart { INSTALLED, SOURCE_PERMISSION, PROCEED }

/** Pre-checks before the system installer is involved; a missing source permission never falls through silently. */
internal fun projectInstallStart(installed: Boolean, canRequestPackageInstalls: Boolean): ProjectInstallStart = when {
    installed -> ProjectInstallStart.INSTALLED
    canRequestPackageInstalls -> ProjectInstallStart.PROCEED
    else -> ProjectInstallStart.SOURCE_PERMISSION
}

internal class ProjectInstallRefused(val reason: String, val detail: String) :
    IllegalStateException("安装失败 · $reason · $detail")

internal data class ProjectArtifactIdentity(val applicationId: String, val bytes: Long, val sha256: String, val signer: String)

internal fun inspectProjectArtifact(activity: android.content.Context, apk: ProjectApk): ProjectArtifactIdentity {
    val file = apk.file.canonicalFile
    check(file.parentFile == File(activity.filesDir, "project-apks").canonicalFile && file.isFile) { "本次构建产物不可用" }
    val info = checkNotNull(activity.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)) {
        "无法解析本次 APK"
    }
    check(info.packageName == apk.applicationId && info.packageName != activity.packageName &&
        info.signingInfo?.apkContentsSigners?.isNotEmpty() == true) { "本次 APK 的包名或签名无效" }
    return ProjectArtifactIdentity(info.packageName, file.length(), projectApkSha256(file), info.signingInfo!!.apkContentsSigners.single().toByteArray().inputStream().studioHash())
}

internal fun projectApkSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            check(!Thread.currentThread().isInterrupted) { "APK 核验已取消" }
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal class ProjectReleaseTools(
    private val queue: StudioQueue,
    private val project: ProjectSession,
    private val onTree: () -> AndroidProjectTree,
    private val execution: StudioTaskExecution,
    private val journal: ProjectChangeJournal,
    private val protectDangerous: Boolean,
    private val buildTestReport: () -> String?,
    private val inspectImage: suspend (ByteArray) -> String,
) {
    private val library = queue.library
    private val development = StudioDevelopment(execution)
    private var installed: Pair<String, JsonObject>? = null
    private var verified: Pair<String, JsonObject>? = null

    fun tools() = listOf(
        extensionTool("install_project_apk", "Install the current project's already built signed APK through Android's confirmation screen. " +
            "Reports success only after verifying the installed APK's identity. A refused install fails with a stable reason " +
            "(blocked, conflict, incompatible, invalid, storage, aborted or unknown) and is never retried. " +
            "Use when the user wants installation.") { install() },
        extensionTool("verify_project_ui", "Launch the installed build and verify ordered transitions. " +
            "Use initial_text for the unique start value. Each step needs expected_text, which must be newly visible and unique after the action. " +
            "action selects the step kind: tap (default) and long_press need tap_label, the unique visible label of a clickable control; " +
            "input needs tap_label naming the field's own label or hint text plus input_text to type; " +
            "scroll needs scroll_direction (forward or backward) and may add tap_label to pick the container. " +
            "Typed text stays in the target app and is not reported, so expected_text must be other visible text. " +
            "A single tap_label and expected_text is also supported. " +
            "capture_window requests separate authorization for local visual evidence (API 34+).",
            mapOf("tap_label" to extensionType("string"), "expected_text" to extensionType("string"),
                "initial_text" to extensionType("string"), "steps" to extensionArray(uiStepSchema, uiStepLimit),
                "capture_window" to extensionType("boolean")),
            optional = setOf("tap_label", "expected_text", "initial_text", "steps", "capture_window")) { args -> verify(args) },
        extensionTool("present", "Record actual delivery for this project task. Optionally reference up to eight existing text files " +
            "and a completed Gradle job from this conversation. Includes verified changed files and the current signed APK when available.",
            mapOf("files" to extensionArray(extensionType("string"), 8), "test_job_id" to extensionType("string")),
            optional = setOf("files", "test_job_id")) { args -> present(args) },
    )

    private suspend fun install(): String {
        checkedTree()
        val artifact = withContext(Dispatchers.Main.immediate) { checkNotNull(project.apk) { "请先构建 APK" } }
        val run = requireNotNull(execution.record.run)
        check(artifact.changeId == execution.record.changeId && run.fact("version") != null &&
            run.fact("apk") == projectApkSha256(artifact.file)) { "须使用本次构建产物" }
        val installer = withContext(Dispatchers.Main.immediate) { queue.foreground().installation }
        val result = try {
            installer.install(project, artifact,
                checkScope = { execution.enforceLiveToolScope("install_project_apk", JsonObject(emptyMap())) },
                beforeInstall = execution::admitProjectInstall)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (denied: ToolApprovalDenied) {
            throw denied
        } catch (changed: StudioTaskScopeChanged) {
            throw changed
        } catch (failure: Exception) {
            // A refused install is never retried here; the reason stays in the evidence and the tool error.
            val refused = failure as? ProjectInstallRefused
            library.evidence(execution.record.changeId, artifact.file.name, "安装失败",
                refused?.let { "${it.reason} · ${it.detail}" } ?: failure.message.orEmpty())
            throw failure
        }
        development.facts("installed" to run.fact("version"), "installReceipt" to result.toString())
        library.evidence(execution.record.changeId, artifact.file.name, "系统安装", "已核验包名、签名与 APK 摘要")
        installed = artifact.file.name to result
        return result.toString()
    }

    private suspend fun verify(args: JsonObject): String {
        val sequence = uiSteps(args)
        val initial = args.text("initial_text")
        requireSafeUiSteps(sequence)
        checkedTree()
        val artifact = withContext(Dispatchers.Main.immediate) { checkNotNull(project.apk) { "请先构建并安装 APK" } }
        val name = artifact.file.name
        val record = execution.record
        val run = requireNotNull(record.run)
        val current = artifact.changeId == record.changeId && run.fact("apk") == projectApkSha256(artifact.file)
        check(current && run.fact("version") != null && run.fact("installed") == run.fact("version")) {
            "请先安装当前 APK"
        }
        val activity = withContext(Dispatchers.Main.immediate) { queue.foreground() }
        val checkScope = { execution.enforceLiveToolScope("verify_project_ui", args) }
        val gui = GuiVerifier(activity, protectDangerous, sequence, checkScope) { project.apk }
        val results = mutableListOf<JsonObject>()
        var visual = ""
        var window: ByteArray? = null
        var stage = "启动 ${artifact.applicationId}"
        var observation: String
        try {
            gui.start(artifact)
            gui.launch()
            if (current) {
                development.facts("launched" to run.fact("version"))
                library.evidence(record.changeId, name, "启动", "已进入目标窗口")
            }
            if (initial != null) {
                stage = "初始文字 $initial"
                gui.expect(initial)
            }
            observation = gui.observe()
            for ((index, step) in sequence.withIndex()) {
                stage = "第 ${index + 1} 步 · ${step.describe()} → ${step.expected}"
                execution.checkpoint { it.copy(step = stage) }
                val snapshot = Json.parseToJsonElement(gui.observe()).jsonObject.getValue("snapshot").jsonPrimitive.content
                gui.act(snapshot, step)
                val result = gui.waitForText(step.expected)
                gui.verifyFinalText(step.expected)
                results.add(Json.parseToJsonElement(result).jsonObject)
                execution.checkpoint { it.note("已核验 · $stage") }
            }
            if (args["capture_window"] == JsonPrimitive(true)) {
                checkScope()
                if (!current) visual = "非本次版本，未保存截图"
                else try {
                    val image = gui.captureWindow()
                    library.screenshot(record.changeId, name, image)
                    window = image
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { visual = "视觉未核验 · ${error.message}" }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (denied: ToolApprovalDenied) {
            throw denied
        } catch (changed: StudioTaskScopeChanged) {
            if (results.isNotEmpty()) library.evidence(record.changeId, name, "界面验收", "范围变更前已确认 ${results.size} 步；后续停止")
            throw changed
        } catch (error: Exception) {
            val message = "$stage · ${error.message}"
            if (current) {
                development.facts("verified" to null)
                library.evidence(record.changeId, name, "界面验收", "失败 · $message")
            }
            throw IllegalStateException(message, error)
        } finally {
            try { gui.returnToStudio() } finally { gui.stop() }
        }
        if (window != null) visual = inspectImage(window)
        if (visual.isNotBlank()) {
            library.evidence(record.changeId, name, "视觉观察", visual)
            development.facts("visual" to visual)
        }
        if (results.isEmpty() && initial == null) return observation
        val receipt = buildJsonObject {
            put("status", "VERIFIED")
            initial?.let { put("initial", it) }
            put("steps", JsonArray(results))
            put("observed", sequence.lastOrNull()?.expected ?: initial.orEmpty())
            if (visual.isNotEmpty()) put("visual", visual)
        }
        verified = name to receipt
        if (current) {
            if (results.isNotEmpty()) development.facts("verified" to run.fact("version"),
                "uiReceipt" to receipt.toString().takeIf { it.length <= 2800 })
            library.evidence(record.changeId, name, "界面验收", (listOfNotNull(initial) + sequence.map { it.expected }).joinToString(" → "))
        }
        return receipt.toString()
    }

    private suspend fun present(args: JsonObject): String {
        val tree = checkedTree()
        val files = (args["files"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }.distinct()
        require(files.size <= 8 && files.sumOf(String::length) <= 1700) { "交付文件列表过长" }
        val changed = runInterruptible(Dispatchers.IO) {
            files.forEach { tree.readRepositoryPage(it, ProjectTextPosition(), 128, 4) }
            journal.review(ProjectChangeJournal.projectKey(tree.uri), execution.record.changeId).map { it.path }
        }
        val jobId = args.text("test_job_id")
        val tests = jobId?.let { id ->
            val task = execution.record
            check(task.target == tree.uri.toString() && task.isCurrentGradleJob(id)) { "请使用本次任务最后一次修改后提交的测试作业" }
            val result = checkNotNull(queue.host().gradleWorker.jobStatus(id)) { "找不到测试作业" }
            check(result.terminal && result.counts != null) { "该作业没有已完成的测试统计" }
            Json.parseToJsonElement(result.asToolResult(id))
        }
        val apk = withContext(Dispatchers.Main.immediate) { project.apk?.takeIf { it.changeId == execution.record.changeId } }
        val identity = apk?.let { runInterruptible(Dispatchers.IO) { inspectProjectArtifact(queue.app, it) } }
        val run = requireNotNull(execution.record.run)
        fun prior(key: String): JsonObject? = run.fact(key)?.let { Json.parseToJsonElement(it).jsonObject }
        val bound = identity != null && run.fact("apk") == identity.sha256 && run.fact("version") != null
        val receipt = buildJsonObject {
            put("change_id", execution.record.changeId)
            put("files", JsonArray(files.map(::JsonPrimitive)))
            put("changed_files", changed.size)
            if (tests != null) put("tests", tests)
            else if (bound) (buildTestReport() ?: run.fact("tests"))?.let { put("build_tests", redactTaskText(it).take(1600)) }
            if (identity != null) put("apk", buildJsonObject {
                put("name", apk.file.name)
                put("package", identity.applicationId)
                put("bytes", identity.bytes)
                put("sha256", identity.sha256)
            })
            if (bound && run.fact("installed") == run.fact("version"))
                (installed?.takeIf { it.first == apk.file.name }?.second ?: prior("installReceipt"))?.let { put("install", it) }
            if (bound && run.fact("verified") == run.fact("version"))
                (verified?.takeIf { it.first == apk.file.name }?.second ?: prior("uiReceipt"))?.let { put("ui", it) }
        }
        if (files.isNotEmpty()) withContext(Dispatchers.IO) {
            val delivered = files.associateWith { path ->
                tree.deliveryText(path).also { if (path.isSvg()) checkSvgDocument(it) }
            }
            val credentials = listOf(ModelVault(queue.app).loadApiKey()?.key.orEmpty(), StudioExtensionVault(queue.app).load().mcpToken)
            val version = library.list().find { version ->
                version.change == execution.record.changeId && version.project == tree.uri.toString() &&
                    version.files == delivered.mapValues { studioDigest(it.value) }
            } ?: library.save(tree.uri.toString(), project.name,
                execution.record, null, texts = delivered, summary = execution.record.task, credentials = credentials)
            development.facts("files" to version.id)
        }
        execution.recordDelivery(receipt)
        return receipt.toString()
    }

    private suspend fun checkedTree(): AndroidProjectTree {
        val tree = withContext(Dispatchers.Main.immediate) { onTree() }
        runInterruptible(Dispatchers.IO) { tree.checkAccess() }
        return tree
    }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
}
