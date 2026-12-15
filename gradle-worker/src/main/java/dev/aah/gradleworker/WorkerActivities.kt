package dev.aah.gradleworker

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import kotlin.concurrent.thread

class SetupActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var importButton: Button
    private var importing: Thread? = null
    private var checking: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = workerLayout("AAH Gradle 构建")
        val toolchain = content.label("正在检查构建器")
        status = content.label("正在检查离线依赖包")
        checking = thread(name = "gradle-readiness") {
            val tools = WorkerReadiness.toolchain(applicationContext)
            val cache = WorkerReadiness.dependencies(BuildArchives.dependencyArchive(applicationContext)).state
            runOnUiThread {
                if (!isDestroyed) {
                    toolchain.text = when (tools) {
                        WorkerInput.PRESENT -> "Gradle " + GradleBuild.VERSION + " · Android SDK 35"
                        WorkerInput.MISSING, WorkerInput.INVALID -> "Gradle 工具链缺失或无效，请安装配套构建器"
                        WorkerInput.UNKNOWN -> "暂时无法检查 Gradle 工具链"
                    }
                    if (importing == null) status.text = when (cache) {
                        WorkerInput.PRESENT -> "已导入离线依赖包"
                        WorkerInput.MISSING -> "尚未导入离线依赖包"
                        WorkerInput.INVALID -> "离线依赖包无效，请重新导入"
                        WorkerInput.UNKNOWN -> "暂时无法检查离线依赖包"
                    }
                }
            }
        }
        content.label("请从可信来源导入离线依赖 ZIP。是否覆盖当前工程所需依赖，需实际构建确认。构建请求由 AAH 发起。")
        importButton = content.button("导入离线依赖 ZIP") {
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
            startActivityForResult(picker, PICK_DEPENDENCIES)
        }
    }

    @Deprecated("Activity result delivery for the system document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_DEPENDENCIES || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        importButton.isEnabled = false
        status.text = "正在导入离线依赖"
        importing = thread(name = "gradle-dependencies") {
            val message = try {
                BuildArchives.importDependencies(applicationContext, uri)
                "已导入离线依赖"
            } catch (_: InterruptedException) {
                return@thread
            } catch (failure: Exception) {
                "导入失败\n${failure.message.orEmpty()}"
            }
            runOnUiThread {
                if (!isDestroyed) {
                    status.text = message
                    importButton.isEnabled = true
                }
            }
        }
    }

    override fun onDestroy() {
        checking?.interrupt()
        importing?.interrupt()
        super.onDestroy()
    }

    private companion object { const val PICK_DEPENDENCIES = 1 }
}

class BuildActivity : Activity() {
    private var building: Thread? = null
    private var trackedId: String? = null
    private var hostConnection: ServiceConnection? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hostBindTimeout = Runnable { failHostBinding("连接 AAH 构建会话超时，请重试") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = intent
        val project = request.data
        if (request.action != "dev.aah.gradleworker.BUILD" || project?.scheme != "content" ||
            callingPackage != AAH_PACKAGE || packageManager.checkSignatures(AAH_PACKAGE, packageName) != PackageManager.SIGNATURE_MATCH
        ) {
            finish()
            return
        }
        val projectName = request.getStringExtra("projectName").orEmpty().lineSequence().first().trim().take(80)
            .ifBlank { "AAH 所选工程" }
        if (request.hasExtra("jobId")) showTrackedBuild(request, project, projectName)
        else showLegacyBuild(request, project, projectName)
    }

    private fun showTrackedBuild(request: Intent, project: Uri, projectName: String) {
        val jobs = GradleJobs.of(this)
        val job = try {
            require(isProjectArchive(project) &&
                checkUriPermission(project, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                    PackageManager.PERMISSION_GRANTED
            ) { "Gradle 任务需要 AAH 提供的只读工程 ZIP" }
            val id = requireJobId(request.getStringExtra("jobId"))
            val operation = requireNotNull(request.getStringExtra("operation")) { "缺少 Gradle 操作" }
            val tasks = request.getStringArrayListExtra("tasks")
            val filter = request.getStringExtra("testFilter")
            require((tasks != null || !request.hasExtra("tasks")) && (filter != null || !request.hasExtra("testFilter"))) {
                "Gradle 任务参数无效"
            }
            jobs.register(GradleJobRequest(id, projectName, operation, GradleSelection(tasks.orEmpty(), filter, operation == "list")))
        } catch (failure: Exception) {
            finishBuild(BuildResult(-1, failure.message ?: "无法记录 Gradle 任务"))
            return
        }
        val id = job.request.id
        trackedId = id
        if (job.state != JobState.AWAITING_APPROVAL) {
            finishTracked(id)
            return
        }

        val content = workerLayout("运行 Gradle 任务")
        content.label(projectName, 21f)
        val selection = job.request.selection
        content.label(if (selection.listTasks) "tasks --all" else selection.tasks.joinToString("\n"))
        selection.testFilter?.let { content.label(it) }
        content.label("工程脚本将在独立的 Gradle 伴随应用中执行，并可以访问网络。Gradle 依赖解析使用离线缓存。")
        val unavailable = toolchainProblem()
        val status = content.label(unavailable.orEmpty())
        if (unavailable != null) {
            jobs.completeAwaiting(id, JobState.FAILED, unavailable)
            content.button("返回 AAH") { finishTracked(id) }
            return
        }
        content.button("运行任务") {
            val approved = try {
                jobs.approve(id)
            } catch (failure: Exception) {
                status.text = failure.message ?: "无法启动 Gradle 任务"
                return@button
            }
            if (approved) {
                val service = Intent(this, GradleJobService::class.java)
                    .setData(project)
                    .putExtra("jobId", id)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    checkNotNull(startForegroundService(service)) { "找不到 Gradle 构建服务" }
                } catch (failure: RuntimeException) {
                    jobs.launchFailed(id, failure.message ?: "无法启动 Gradle 构建服务")
                }
            }
            finishTracked(id)
        }
        content.button("取消") {
            jobs.completeAwaiting(id, JobState.CANCELLED, "已取消 Gradle 任务")
            finishTracked(id)
        }
    }

    private fun finishTracked(id: String) {
        setResult(RESULT_OK, Intent().putExtra("jobId", id))
        finish()
    }

    private fun showLegacyBuild(request: Intent, project: Uri, projectName: String) {
        val tasks = request.getStringArrayListExtra("tasks") ?: arrayListOf(":app:testDebugUnitTest", ":app:assembleDebug")
        val content = workerLayout("运行 Gradle 构建")
        content.label(projectName, 21f)
        content.label(tasks.take(8).joinToString("\n") { it.take(120) })
        content.label("工程脚本将在独立的 Gradle 伴随应用中执行，并可以访问网络。Gradle 依赖解析使用离线缓存。")
        val testFilterField = EditText(this).apply {
            hint = "测试类（可选）"
            isSingleLine = true
            setText(request.getStringExtra("testFilter").orEmpty())
            content.addView(this)
        }
        val status = content.label("")
        val run = content.button("运行构建") {
            it.isEnabled = false
            testFilterField.isEnabled = false
            val testFilter = testFilterField.text.toString().trim().takeIf(String::isNotEmpty)
            status.text = "正在连接 AAH"
            bindBuildHost {
                building = thread(name = "gradle-build") {
                    val result = try {
                        GradleBuild(applicationContext).run(project, GradleSelection(tasks, testFilter), assembleApk = true) { update ->
                            runOnUiThread { if (!isDestroyed) status.text = update }
                        }
                    } catch (_: InterruptedException) {
                        return@thread
                    } catch (failure: Exception) {
                        BuildResult(-1, failure.message ?: failure.javaClass.simpleName)
                    }
                    runOnUiThread { if (!isDestroyed && !isFinishing) finishBuild(result) }
                }
            }
        }
        content.button("取消") { finish() }
        status.text = toolchainProblem().orEmpty()
        run.isEnabled = status.text.isEmpty()
        if (!run.isEnabled) {
            content.button("返回 AAH") { finishBuild(BuildResult(-1, status.text.toString())) }
        }
    }

    private fun toolchainProblem(): String? = when {
        !BuildArchives.hasToolchain(this) -> "当前安装包未包含 Gradle 工具链"
        !BuildArchives.dependencyArchive(this).isFile -> "请先在 Gradle 构建应用中导入离线依赖 ZIP"
        else -> null
    }

    private fun bindBuildHost(startBuild: () -> Unit) {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (hostConnection !== this || isFinishing || isDestroyed || building != null) return
                mainHandler.removeCallbacks(hostBindTimeout)
                startBuild()
            }

            // Android can reconnect this binding after the AAH process is recreated.
            override fun onServiceDisconnected(name: ComponentName) = Unit

            override fun onBindingDied(name: ComponentName) {
                failHostBinding("与 AAH 的构建会话连接已失效，请重试")
            }

            override fun onNullBinding(name: ComponentName) {
                failHostBinding("AAH 未提供构建会话，请更新 AAH")
            }
        }
        hostConnection = connection
        val service = Intent().setClassName(AAH_PACKAGE, "$AAH_PACKAGE.GradleBuildSessionService")
        val bound = try {
            bindService(service, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        } catch (_: SecurityException) {
            try { releaseBuildHost() } catch (_: IllegalArgumentException) { /* Binding was never registered. */ }
            finishBuild(BuildResult(-1, "AAH 拒绝连接，请安装与构建器签名一致的新版 AAH"))
            return
        }
        if (bound) {
            mainHandler.postDelayed(hostBindTimeout, 10_000)
        } else {
            failHostBinding("找不到 AAH 构建会话，请更新 AAH")
        }
    }

    private fun failHostBinding(message: String) {
        releaseBuildHost()
        // Once Gradle has started, deliver its result even if the host binding is lost.
        if (building == null && !isDestroyed && !isFinishing) finishBuild(BuildResult(-1, message))
    }

    private fun releaseBuildHost() {
        mainHandler.removeCallbacks(hostBindTimeout)
        val connection = hostConnection ?: return
        hostConnection = null
        unbindService(connection)
    }

    private fun finishBuild(result: BuildResult) {
        val reply = Intent().putExtra("exitCode", result.exitCode).putExtra("diagnostics", result.diagnostics)
        result.tests?.let {
            reply.putExtra("tests", it.tests).putExtra("failures", it.failures)
                .putExtra("errors", it.errors).putExtra("skipped", it.skipped)
        }
        result.apk?.let {
            reply.data = FileProvider.getUriForFile(this, "dev.aah.gradleworker.artifacts", it)
            reply.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        setResult(RESULT_OK, reply)
        finish()
    }

    override fun onDestroy() {
        if (isFinishing) trackedId?.let { GradleJobs.of(this).completeAwaiting(it, JobState.CANCELLED, "已取消 Gradle 任务") }
        building?.interrupt()
        releaseBuildHost()
        super.onDestroy()
    }
}

private fun Activity.workerLayout(title: String): LinearLayout {
    val spacing = (24 * resources.displayMetrics.density).toInt()
    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(spacing, spacing * 2, spacing, spacing)
        val content = this
        setContentView(ScrollView(this@workerLayout).apply { addView(content) })
        label(title, 26f)
    }
}

private fun LinearLayout.label(text: String, size: Float = 16f): TextView = TextView(context).also {
    it.text = text
    it.textSize = size
    val margin = (14 * resources.displayMetrics.density).toInt()
    addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        bottomMargin = margin
    })
}

private fun LinearLayout.button(text: String, action: (Button) -> Unit): Button = Button(context).also { button ->
    button.text = text
    button.setOnClickListener { action(button) }
    addView(button)
}
