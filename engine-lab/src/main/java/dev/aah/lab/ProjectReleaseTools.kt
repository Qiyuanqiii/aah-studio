package dev.aah.lab

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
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
    suspend fun install(
        project: ProjectSession, apk: ProjectApk,
        checkScope: () -> Unit = {}, beforeInstall: () -> Unit = {},
    ): JsonObject {
        val target = withContext(Dispatchers.Main.immediate) { project.uri }
        return performInstall(apk, checkScope = {
            check(project.uri == target && project.apk == apk) { "当前工程或构建产物已变更" }
            checkScope()
        }, beforeInstall = beforeInstall)
    }

    suspend fun installApproved(
        project: ProjectSession, approved: ProjectReleaseTarget,
        checkScope: () -> Unit, beforeInstall: () -> Unit,
    ): JsonObject = performInstall(approved.artifact, expectedSha = approved.identity.sha256,
        expectedSigner = approved.identity.signer, checkScope = {
            check(project.uri == approved.project && project.apk == approved.artifact) { "已批准的工程或构建产物已变更" }
            checkScope()
        }, beforeInstall = beforeInstall)

    suspend fun installArchived(apk: ProjectApk, expectedSha: String, expectedSigner: String): JsonObject =
        performInstall(apk, archived = true, expectedSha = expectedSha, expectedSigner = expectedSigner)

    private suspend fun performInstall(
        apk: ProjectApk, archived: Boolean = false, expectedSha: String? = null, expectedSigner: String? = null,
        checkScope: () -> Unit = {}, beforeInstall: () -> Unit = {},
    ): JsonObject {
        if (!installLock.tryLock()) throw ProjectInstallRefused("blocked", "已有 APK 正在等待安装结果")
        try {
            withContext(Dispatchers.Main.immediate) { checkScope() }
            val identity = runInterruptible(Dispatchers.IO) {
                inspectInstallFile(activity, apk, archived).also {
                    check((expectedSha == null || expectedSha == it.sha256) &&
                        (expectedSigner == null || expectedSigner == it.signer)) { "已批准的 APK 签名或摘要已变更" }
                }
            }
            val installed = installedProjectUid(activity, identity) != null
            withContext(Dispatchers.Main.immediate) { checkScope() }
            when (projectInstallStart(installed, activity.packageManager.canRequestPackageInstalls())) {
                ProjectInstallStart.INSTALLED -> return installedReceipt(identity)
                ProjectInstallStart.SOURCE_PERMISSION -> {
                    openAndWait(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")), checkScope)
                    if (!activity.packageManager.canRequestPackageInstalls())
                        throw ProjectInstallRefused("blocked", "系统未授权 AAH 安装应用")
                }
                ProjectInstallStart.PROCEED -> Unit
            }
            awaitInstallerForeground()
            withContext(Dispatchers.Main.immediate) { checkScope() }
            commit(apk, identity, checkScope, beforeInstall)
            val verified = withTimeoutOrNull(6_000) {
                while (installedProjectUid(activity, identity) == null) delay(175)
                true
            } ?: false
            if (!verified) throw ProjectInstallRefused("unknown", "系统安装器返回后，未找到与本次 APK 一致的已安装应用")
            return installedReceipt(identity)
        } finally {
            installLock.unlock()
        }
    }

    private fun installedReceipt(identity: ProjectArtifactIdentity) = buildJsonObject {
        put("status", "installed")
        put("package", identity.applicationId)
        put("sha256", identity.sha256)
    }

    /** Register and release each resource even if create/open/write is cancelled during a dispatcher handoff. */
    private suspend fun commit(
        apk: ProjectApk, identity: ProjectArtifactIdentity, checkScope: () -> Unit, beforeInstall: () -> Unit,
    ) {
        val installer = activity.packageManager.packageInstaller
        val lifetime = ProjectInstallSessionLifetime(installer::abandonSession)
        var subscription: ProjectInstallResults.Subscription? = null
        var callback: PendingIntent? = null
        try {
            val (id, opened) = runInterruptible(Dispatchers.IO) {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(identity.applicationId)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                val created = installer.createSession(params).also(lifetime::created)
                val open = installer.openSession(created).also { lifetime.opened(it::close) }
                open.openWrite("base.apk", 0, identity.bytes).use { output ->
                    copyProjectInstallApk(apk.file, output, identity)
                    open.fsync(output)
                }
                created to open
            }
            val listener = ProjectInstallResults.subscribe(id, identity.applicationId).also { subscription = it }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val destination = Intent(activity, ProjectInstallResultReceiver::class.java).apply {
                action = PROJECT_INSTALL_RESULT_ACTION
                data = Uri.fromParts(PROJECT_INSTALL_RESULT_SCHEME, listener.token, null)
            }
            val sender = PendingIntent.getBroadcast(activity, id, destination, flags).also { callback = it }
            // Scope validation, durable admission and PackageInstaller handoff share the same main-thread turn.
            withContext(Dispatchers.Main.immediate) {
                ensureInstallerForeground()
                checkScope()
                beforeInstall()
                opened.commit(sender.intentSender)
            }
            val result = withTimeoutOrNull(INSTALL_TIMEOUT) {
                var event = listener.receive()
                while (event.status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    val confirm = event.confirmation
                        ?: throw ProjectInstallRefused("unknown", "系统安装器未提供确认页面")
                    openAndWait(confirm, checkScope)
                    event = listener.receive()
                }
                event
            } ?: throw ProjectInstallRefused("unknown", "等待系统安装结果超时，请核对设备中的安装状态")
            lifetime.terminal()
            if (result.status != PackageInstaller.STATUS_SUCCESS) {
                val message = redactTaskText(result.detail).filterNot(Char::isISOControl).take(350)
                throw ProjectInstallRefused(projectInstallReason(result.status), message.ifBlank { "系统安装器未给出原因" })
            }
        } catch (refused: ProjectInstallRefused) {
            throw refused
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (changed: StudioTaskScopeChanged) {
            throw changed
        } catch (failure: Exception) {
            val reason = if (failure is SecurityException) "blocked" else "unknown"
            throw ProjectInstallRefused(reason, redactTaskText(failure.message ?: failure.javaClass.simpleName).take(350))
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                subscription?.close()
                runCatching { callback?.cancel() }
                lifetime.dispose()
            }
        }
    }

    private fun installerInForeground() = !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun ensureInstallerForeground() {
        if (!installerInForeground()) throw ProjectInstallRefused("blocked", "请返回 AAH 前台进行系统安装")
    }

    private suspend fun awaitInstallerForeground() = withContext(Dispatchers.Main.immediate) {
        // ActivityResult can arrive during ON_START, just before the caller actually resumes.
        withTimeoutOrNull(1_500) {
            while (!installerInForeground() && !activity.isDestroyed && !activity.isFinishing) delay(16)
        }
        ensureInstallerForeground()
    }

    private suspend fun openAndWait(intent: Intent, beforeLaunch: () -> Unit) = withContext(Dispatchers.Main.immediate) {
        awaitInstallerForeground()
        beforeLaunch()
        val result = CompletableDeferred<Unit>()
        // A distinct callback key prevents late activity results from finishing another install.
        val launcher = activity.activityResultRegistry.register(
            "install-task-apk-${UUID.randomUUID()}", ActivityResultContracts.StartActivityForResult(),
        ) { result.complete(Unit) }
        try {
            launcher.launch(intent)
            withTimeoutOrNull(INSTALL_TIMEOUT) { result.await() }
                ?: throw ProjectInstallRefused("unknown", "等待系统安装页面超时，请核对设备中的安装状态")
        } finally {
            launcher.unregister()
        }
    }

    private companion object {
        const val INSTALL_TIMEOUT = 150_000L
        val installLock = Mutex()
    }
}

internal fun copyProjectInstallApk(file: File, output: OutputStream, identity: ProjectArtifactIdentity) {
    val digest = MessageDigest.getInstance("SHA-256")
    var written = 0L
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            check(!Thread.currentThread().isInterrupted) { "APK 安装已取消" }
            val count = input.read(buffer)
            if (count < 0) break
            written += count
            check(written <= identity.bytes) { "安装时 APK 大小发生变化" }
            digest.update(buffer, 0, count)
            output.write(buffer, 0, count)
        }
    }
    check(written == identity.bytes && digest.digest().toHexString() == identity.sha256) { "安装时 APK 摘要发生变化" }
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

internal data class ProjectReleaseTarget(
    val project: Uri, val artifact: ProjectApk, val version: String, val identity: ProjectArtifactIdentity,
) {
    fun requireCurrent(context: Context, session: ProjectSession, record: StudioTaskRecord) {
        val run = requireNotNull(record.run)
        check(session.uri == project && session.apk == artifact && record.target == project.toString() &&
            record.changeId == artifact.changeId && run.fact("version") == version &&
            run.fact("apk") == identity.sha256) { "当前工程或已批准的 APK 发生变化" }
        check(context.checkUriPermission(project.originalGrant(), android.os.Process.myPid(), android.os.Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED) { "当前工程目录授权已失效" }
    }
}

internal suspend fun projectReleaseTarget(
    context: Context, session: ProjectSession, execution: StudioTaskExecution,
): ProjectReleaseTarget {
    val (project, artifact, version) = withContext(Dispatchers.Main.immediate) {
        val current = execution.record
        val project = checkNotNull(session.uri) { "请先选择工程" }
        val artifact = checkNotNull(session.apk) { "请先构建本工程 APK" }
        val version = checkNotNull(current.run?.fact("version")) { "须使用本次构建产物" }
        check(artifact.changeId == current.changeId && current.target == project.toString()) { "须使用本次构建产物" }
        Triple(project, artifact, version)
    }
    val identity = runInterruptible(Dispatchers.IO) {
        AndroidProjectTree(context, project).checkAccess()
        inspectProjectArtifact(context, artifact)
    }
    return ProjectReleaseTarget(project, artifact, version, identity).also {
        withContext(Dispatchers.Main.immediate) { it.requireCurrent(context, session, execution.record) }
    }
}

internal fun inspectProjectArtifact(activity: Context, apk: ProjectApk): ProjectArtifactIdentity =
    inspectInstallFile(activity, apk, archived = false)

private fun inspectInstallFile(activity: Context, apk: ProjectApk, archived: Boolean): ProjectArtifactIdentity {
    val file = apk.file.canonicalFile
    val root = File(activity.filesDir, if (archived) "library" else "project-apks").canonicalFile
    check(file.isFile && if (archived) file.toPath().startsWith(root.toPath()) else file.parentFile == root) {
        "本次构建产物不可用"
    }
    val info = checkNotNull(activity.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)) {
        "无法解析本次 APK"
    }
    check(info.packageName == apk.applicationId && info.packageName != activity.packageName &&
        info.signingInfo?.apkContentsSigners?.size == 1) { "本次 APK 的包名或签名无效" }
    return ProjectArtifactIdentity(info.packageName, file.length(), projectApkSha256(file),
        info.signingInfo!!.apkContentsSigners.single().toByteArray().inputStream().studioHash())
}

/** A UID is useful for scoped diagnostics only if Android still has the exact approved APK installed. */
internal suspend fun installedProjectUid(context: Context, identity: ProjectArtifactIdentity): Int? =
    runInterruptible(Dispatchers.IO) {
        val info = try { context.packageManager.getPackageInfo(identity.applicationId, PackageManager.GET_SIGNING_CERTIFICATES) }
        catch (_: PackageManager.NameNotFoundException) { return@runInterruptible null }
        val installed = info.applicationInfo ?: return@runInterruptible null
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        check(installed.flags and systemFlags == 0) { "当前包名属于系统应用" }
        if (info.packageName != identity.applicationId ||
            info.signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray()?.inputStream()?.studioHash() != identity.signer)
            return@runInterruptible null
        val file = File(installed.sourceDir)
        installed.uid.takeIf {
            installed.splitSourceDirs.isNullOrEmpty() && file.length() == identity.bytes && projectApkSha256(file) == identity.sha256
        }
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
    private val takeInstallApproval: () -> ProjectReleaseTarget,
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
            "action selects the step kind: tap (default) and long_press need tap_label, the unique visible label of a control supporting the action; " +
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
        val approval = takeInstallApproval()
        val artifact = approval.artifact
        val installer = withContext(Dispatchers.Main.immediate) { queue.foreground().installation }
        val result = try {
            installer.installApproved(project, approval,
                checkScope = {
                    execution.enforceLiveToolScope("install_project_apk", JsonObject(emptyMap()))
                    approval.requireCurrent(queue.app, project, execution.record)
                }, beforeInstall = execution::admitProjectInstall)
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
        development.facts("installed" to approval.version, "installReceipt" to result.toString())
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
            if (error is ProjectUiAssertionFailed) throw ProjectUiAssertionFailed(message, error)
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
