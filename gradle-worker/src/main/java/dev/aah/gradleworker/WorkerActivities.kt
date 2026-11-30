package dev.aah.gradleworker

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = workerLayout("AAH Gradle 构建")
        content.label(if (BuildArchives.hasToolchain(this)) "Gradle 8.11.1 · Android SDK 35" else "当前安装包未包含 Gradle 工具链")
        status = content.label(if (BuildArchives.dependencyArchive(this).isFile) "已导入离线依赖" else "尚未导入离线依赖")
        content.label("从已信任的来源导入 Gradle 离线依赖 ZIP。构建请求由 AAH 发起。")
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
        importing?.interrupt()
        super.onDestroy()
    }

    private companion object { const val PICK_DEPENDENCIES = 1 }
}

class BuildActivity : Activity() {
    private var building: Thread? = null
    private var hostConnection: ServiceConnection? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hostBindTimeout = Runnable { failHostBinding("连接 AAH 构建会话超时，请重试") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = intent
        val project = request.data
        if (request.action != "dev.aah.gradleworker.BUILD" || project?.scheme != "content" || callingPackage != "dev.aah") {
            finish()
            return
        }
        val tasks = request.getStringArrayListExtra("tasks") ?: arrayListOf(":app:testDebugUnitTest", ":app:assembleDebug")
        val projectName = request.getStringExtra("projectName").orEmpty().lineSequence().first().trim().take(80)
            .ifBlank { "AAH 所选工程" }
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
                        GradleBuild(applicationContext).run(project, tasks, testFilter) { update ->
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
        if (!BuildArchives.hasToolchain(this)) status.text = "当前安装包未包含 Gradle 工具链"
        else if (!BuildArchives.dependencyArchive(this).isFile) status.text = "请先在 Gradle 构建应用中导入离线依赖 ZIP"
        run.isEnabled = status.text.isEmpty()
        if (!run.isEnabled) {
            content.button("返回 AAH") { finishBuild(BuildResult(-1, status.text.toString())) }
        }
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
        val service = Intent().setClassName("dev.aah", "dev.aah.GradleBuildSessionService")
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
        result.apk?.let {
            reply.data = FileProvider.getUriForFile(this, "dev.aah.gradleworker.artifacts", it)
            reply.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        setResult(RESULT_OK, reply)
        finish()
    }

    override fun onDestroy() {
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
