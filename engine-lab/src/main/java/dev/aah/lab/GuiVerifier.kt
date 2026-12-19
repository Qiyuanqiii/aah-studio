package dev.aah.lab

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class ProjectUiAssertionFailed(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

internal class GuiVerifier(
    private val activity: androidx.activity.ComponentActivity,
    private val protectDangerous: Boolean = true,
    private val approvedSteps: List<UiStep> = emptyList(),
    private val checkScope: () -> Unit = {},
    private val selectedApk: () -> ProjectApk?,
) {
    private data class InstalledApk(val file: File, val updatedAt: Long)
    private data class Snapshot(val token: String, val createdAt: Long, val frame: GuiFrame)
    private class Run(
        val apk: ProjectApk,
        val installed: InstalledApk,
        val service: GuiVerificationService,
        val interruption: Long = service.interruption,
        val expiresAt: Long = SystemClock.elapsedRealtime() + 120_000,
    ) {
        var launchAttempted = false
        var window: Int? = null
        var snapshot: Snapshot? = null
        var actions = 0
        var acted: UiStep? = null
        var beforeAction: GuiFrame? = null
    }

    private var active: Run? = null

    suspend fun start(approved: ProjectApk) = withContext(Dispatchers.Main.immediate) {
        requireForeground()
        check(active == null) { "已有界面验收正在运行" }
        check(selectedApk() == approved) { "请重新选择当前构建产物" }
        val service = GuiVerificationService.connected.value
            ?: error("请先启用 AAH 界面验收无障碍服务")
        val run = Run(approved, installedApk(approved.applicationId), service)
        runInterruptible(Dispatchers.IO) {
            val directory = File(activity.filesDir, "project-apks").canonicalFile
            val artifact = approved.file.canonicalFile
            check(artifact.parentFile == directory && artifact.isFile) { "本机构建产物已不可用" }
            check(artifact.length() == run.installed.file.length() &&
                digest(artifact).contentEquals(digest(run.installed.file))) {
                "已安装的应用与当前构建产物不同，请先安装当前 APK"
            }
        }
        requireForeground()
        check(active == null) { "已有界面验收正在运行" }
        requireAuthorized(run)
        active = run
    }

    suspend fun stop() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        active = null
    }

    suspend fun launch(): String = withContext(Dispatchers.Main.immediate) {
        val run = session()
        requireForeground()
        check(!run.launchAttempted) { "本次界面验收已尝试启动目标应用" }
        val packageName = run.apk.applicationId
        check(installedApk(packageName) == run.installed) { "目标应用已更新，请重新授权验收" }
        val intent = checkNotNull(activity.packageManager.getLaunchIntentForPackage(packageName)) {
            "目标应用没有可启动的入口"
        }
        check(intent.component?.packageName == packageName) { "目标应用没有可启动的入口" }
        checkScope()
        run.launchAttempted = true
        activity.startActivity(intent)
        val window = awaitResult(45_000) {
            check(session() === run) { "界面验收已取消" }
            capture(run, starting = true) { frame, _ -> frame.window }
        } ?: abort("未能进入目标应用；如系统询问是否允许启动，请手动确认后重试")
        run.window = window
        buildJsonObject {
            put("status", "OPENED")
            put("target", packageName)
        }.toString()
    }

    suspend fun expect(text: String) = withContext(Dispatchers.Main.immediate) {
        requireLabel(text)
        val run = launchedRun()
        var observed: String? = null
        awaitResult(6_000) {
            check(launchedRun() === run)
            capture(run) { frame, _ ->
                observed = frame.visibleText()
                true.takeIf { uiAssertion { frame.hasUniqueText(text) } }
            }
        } ?: run {
            val frame = observed ?: error("未取得目标窗口，无法核验初始文字")
            throw ProjectUiAssertionFailed("未找到初始文字「$text」，实测 $frame")
        }
    }

    suspend fun returnToStudio() = withContext(Dispatchers.Main.immediate) {
        val run = active ?: return@withContext
        if (run.window != null && activeTargetWindow(run) == run.window &&
            requestAahReturn(activity, run.service)) awaitAahFocus(activity)
    }

    suspend fun captureWindow(): ByteArray = withContext(Dispatchers.Main.immediate) {
        check(Build.VERSION.SDK_INT >= 34) { "窗口截图需要 Android 14 或更高版本" }
        val run = launchedRun()
        val window = checkNotNull(run.window)
        fun validate() {
            check(launchedRun() === run && activeTargetWindow(run) == window)
            capture(run) { _, handles -> check(handles.none { it.isEditable }) { "已跳过含输入框的窗口" } }
        }
        validate()
        val bytes = run.service.captureStudioWindow(window)
        validate()
        bytes
    }

    suspend fun observe(): String = withContext(Dispatchers.Main.immediate) {
        val run = launchedRun()
        checkNotNull(capture(run) { frame, _ ->
            val token = UUID.randomUUID().toString()
            frame.observation(token).also {
                run.snapshot = Snapshot(token, SystemClock.elapsedRealtime(), frame)
            }
        })
    }

    suspend fun act(snapshot: String, step: UiStep): String = withContext(Dispatchers.Main.immediate) {
        if (step.action != UiAction.SCROLL || step.tap.isNotEmpty()) requireLabel(step.tap)
        val run = launchedRun()
        if (approvedSteps.isNotEmpty()) {
            check(approvedSteps.getOrNull(run.actions) == step) { "操作超出本次授权步骤" }
        } else check(!protectDangerous || run.actions == 0) { "本次授权只允许操作一次" }
        val before = run.snapshot
        check(before != null && before.token == snapshot &&
            SystemClock.elapsedRealtime() - before.createdAt <= 30_000) { "观察结果已过期，请重新观察" }
        capture(run) { fresh, handles ->
            check(before.frame == fresh) { "界面已变化，请重新观察" }
            val index = locate(step, fresh, handles)
            val node = handles[index]
            check(node.refresh() && nodeAllowed(run, node, fresh.window) &&
                readNode(node, fresh.nodes[index].path) == fresh.nodes[index]) { "控件已变化，请重新观察" }
            if (activeTargetWindow(run) != fresh.window) abort("目标窗口已变化，验收已停止")
            if (protectDangerous && dangerous(step, fresh, handles, index))
                throw ToolApprovalDenied("审批已拦截危险控件，未执行操作")
            checkScope()
            run.actions++
            run.snapshot = null
            run.acted = null
            run.beforeAction = null
            check(perform(step, node)) { "系统未接受控件操作" }
            run.acted = step
            run.beforeAction = before.frame
        }
        buildJsonObject { put("status", "ACTION_SUBMITTED") }.toString()
    }

    private fun locate(step: UiStep, fresh: GuiFrame, handles: List<AccessibilityNodeInfo>): Int = when (step.action) {
        UiAction.TAP -> fresh.clickTarget(fresh, step.tap)
        UiAction.LONG_PRESS -> fresh.clickTarget(fresh, step.tap).also { index ->
            check(handles[index].actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }) { "控件不支持长按" }
        }
        // 输入框的现有内容不进入观察结果，只能按控件自身的标签或提示文字指定目标。
        UiAction.INPUT -> handles.indices.filter { index ->
            val node = handles[index]
            node.isEditable && node.isEnabled &&
                (node.contentDescription?.toString() == step.tap || node.hintText?.toString() == step.tap)
        }.singleOrNull() ?: error("找不到唯一匹配的输入框")
        UiAction.SCROLL -> {
            val wanted = if (step.scroll == UiScroll.FORWARD) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            handles.indices.filter { index ->
                handles[index].actionList.any { it.id == wanted } &&
                    (step.tap.isEmpty() || fresh.nodes[index].text == step.tap || fresh.nodes[index].description == step.tap)
            }.singleOrNull() ?: error("找不到唯一可滚动容器")
        }
    }

    private fun perform(step: UiStep, node: AccessibilityNodeInfo): Boolean = when (step.action) {
        UiAction.TAP -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        UiAction.LONG_PRESS -> node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        UiAction.SCROLL -> node.performAction(
            if (step.scroll == UiScroll.FORWARD) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        UiAction.INPUT -> node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, step.input)
        })
    }

    private fun dangerous(step: UiStep, fresh: GuiFrame, handles: List<AccessibilityNodeInfo>, index: Int): Boolean {
        // 滚动只移动容器、不激活任何子控件，因此只核对其自身；其余动作仍核对目标及其子树。
        val path = fresh.nodes[index].path
        return handles.indices.any { i ->
            (i == index || (step.action != UiAction.SCROLL && fresh.nodes[i].path.startsWith("$path."))) &&
                listOfNotNull(handles[i].text, handles[i].contentDescription,
                    handles[i].viewIdResourceName?.substringAfterLast('/')).any {
                        ToolApprovalPolicy.isDangerousUiLabel(it.toString())
                    }
        }
    }

    suspend fun waitForText(exactText: String): String = withContext(Dispatchers.Main.immediate) {
        requireLabel(exactText)
        val run = launchedRun()
        val step = checkNotNull(run.acted) { "请先在当前验收中提交一次操作" }
        val before = checkNotNull(run.beforeAction)
        uiAssertion { before.requireTextAbsent(exactText) }
        var observed: String? = null
        awaitResult(8_000) {
            check(launchedRun() === run) { "界面验收已取消" }
            capture(run) { frame, _ ->
                observed = frame.visibleText()
                exactText.takeIf { uiAssertion { frame.hasUniqueText(exactText) } }
            }
        } ?: run {
            val frame = observed ?: error("未取得目标窗口，无法核验文字变化")
            throw ProjectUiAssertionFailed("等待超时，预期「$exactText」，实测 $frame")
        }
        buildJsonObject {
            put("status", "VERIFIED")
            put("action", step.action.wire)
            if (step.tap.isNotEmpty()) put("clicked", step.tap)
            put("observed", exactText)
        }.toString()
    }

    suspend fun verifyFinalText(expected: String) = withContext(Dispatchers.Main.immediate) {
        val run = launchedRun()
        val before = checkNotNull(run.beforeAction) { "未提交成功的操作，无法核验最终结果" }
        checkNotNull(capture(run) { frame, _ ->
            check(frame.window == before.window) { "目标窗口已变化" }
            uiAssertion { frame.verifyTransitionFrom(before, expected) }
        })
    }

    // Only conditions checked against a real target frame count as failed assertions.
    private inline fun <T> uiAssertion(block: () -> T): T = try {
        block()
    } catch (failure: IllegalArgumentException) {
        throw ProjectUiAssertionFailed(failure.message.orEmpty(), failure)
    } catch (failure: IllegalStateException) {
        throw ProjectUiAssertionFailed(failure.message.orEmpty(), failure)
    }

    private suspend fun <T : Any> awaitResult(timeout: Long, probe: () -> T?): T? = withTimeoutOrNull(timeout) {
        var value = probe()
        while (value == null) {
            delay(120)
            value = probe()
        }
        value
    }

    private fun requireLabel(value: String) {
        require(value.isNotBlank() && value.length <= 160 && '\u0000' !in value) { "请提供完整控件文本（1 至 160 字）" }
    }

    private fun requireForeground() {
        check(!activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus()) {
            "请返回 AAH 前台启动界面验收"
        }
    }

    private fun requireAuthorized(run: Run) {
        check(selectedApk() == run.apk && !activity.isFinishing && !activity.isDestroyed) { "目标构建产物的授权已失效" }
        check(GuiVerificationService.connected.value === run.service && run.service.interruption == run.interruption) {
            "无障碍服务已中断，请重新启动验收"
        }
        check(SystemClock.elapsedRealtime() <= run.expiresAt) { "本次界面验收已超时" }
    }

    private fun session(): Run = checkNotNull(active) { "请先启动界面验收" }.also(::requireAuthorized)

    private fun launchedRun(): Run = session().also { check(it.window != null) { "请先启动目标应用" } }

    private fun installedApk(packageName: String): InstalledApk {
        require(packageName != activity.packageName) { "不能验收 AAH 自身" }
        val info = try {
            activity.packageManager.getPackageInfo(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            error("请先在系统安装器安装当前 APK")
        }
        val app = checkNotNull(info.applicationInfo)
        val system = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        check(app.flags and system == 0 && app.splitSourceDirs.isNullOrEmpty()) { "目标须为已安装的单 APK 用户应用" }
        return InstalledApk(File(app.sourceDir), info.lastUpdateTime)
    }

    private fun digest(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { source ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                check(!Thread.currentThread().isInterrupted) { "APK 核对已取消" }
                val count = source.read(bytes)
                if (count < 0) break
                digest.update(bytes, 0, count)
            }
        }
        return digest.digest()
    }

    private fun abort(message: String): Nothing {
        active = null
        error(message)
    }

    @Suppress("DEPRECATION")
    private fun activeTargetWindow(run: Run): Int? {
        val root = run.service.rootInActiveWindow ?: return null
        return try {
            root.windowId.takeIf { isTargetWindow(run, root) }
        } finally {
            root.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun isTargetWindow(run: Run, root: AccessibilityNodeInfo): Boolean {
        if (root.packageName?.toString() != run.apk.applicationId) return false
        val window = root.window ?: return false
        return try {
            window.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive && window.isFocused &&
                window.id == root.windowId && (run.window == null || run.window == root.windowId)
        } finally {
            window.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private inline fun <T> capture(
        run: Run,
        starting: Boolean = false,
        use: (GuiFrame, List<AccessibilityNodeInfo>) -> T,
    ): T? {
        if (activity.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked)
            abort("设备已锁定，验收已停止")
        val root = run.service.rootInActiveWindow
        if (root == null) {
            if (starting) return null
            abort("无法读取目标窗口，验收已停止")
        }
        val handles = mutableListOf(root)
        try {
            if (!isTargetWindow(run, root)) {
                if (starting) return null
                abort("当前窗口不属于本次验收，验收已停止")
            }
            val paths = mutableListOf("0")
            collectChildren(run, root, root.windowId, "0", 0, handles, paths)
            val nodes = handles.mapIndexed { index, node -> readNode(node, paths[index]) }
            return use(GuiFrame(root.windowId, nodes), handles)
        } finally {
            handles.forEach { it.recycle() }
        }
    }

    private fun collectChildren(
        run: Run,
        node: AccessibilityNodeInfo,
        window: Int,
        path: String,
        depth: Int,
        handles: MutableList<AccessibilityNodeInfo>,
        paths: MutableList<String>,
    ) {
        if (!nodeAllowed(run, node, window)) abort("界面含敏感字段或非目标节点，验收已停止")
        if (depth > 18 || handles.size > 128) abort("界面树超过安全核对范围，验收已停止")
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: abort("界面树已变化，无法核对当前窗口")
            val childPath = "$path.$index"
            handles += child
            paths += childPath
            collectChildren(run, child, window, childPath, depth + 1, handles, paths)
        }
    }

    private fun nodeAllowed(run: Run, node: AccessibilityNodeInfo, window: Int): Boolean =
        node.packageName?.toString() == run.apk.applicationId && node.windowId == window && !node.isPassword &&
            !(Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)

    private fun readNode(node: AccessibilityNodeInfo, path: String): GuiNode {
        val readable = node.isVisibleToUser && !node.isEditable
        return GuiNode(
            path,
            node.className?.toString(),
            Rect().also(node::getBoundsInScreen).toShortString(),
            if (readable) node.text?.toString()?.takeIf { it.length <= 160 } else null,
            if (readable) node.contentDescription?.toString()?.takeIf { it.length <= 160 } else null,
            readable && node.isEnabled && node.isClickable &&
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK },
        )
    }
}
