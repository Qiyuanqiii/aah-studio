package dev.aah.lab

import android.content.Context
import dev.aah.apkpack.DeviceApkBuilder
import dev.aah.lab.compiler.ComposeBuildDependencies
import dev.aah.lab.compiler.JavaLibraryModule
import dev.aah.maven.MavenCentralResolver
import dev.aah.lab.compiler.ComposeSdkCompiler
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal data class ProjectApk(val file: File, val applicationId: String)

internal class AndroidProjectTools(
    private val context: Context,
    tree: AndroidProjectTree?,
    private val report: (String) -> Unit,
    private val createChild: (suspend (String, String, String) -> Pair<AndroidProjectTree, String>)? = null,
    private val protectFileClearing: Boolean = false,
    private val onArtifact: (ProjectApk?) -> Unit,
) : SampleTools {
    private var currentTree = tree
    var gradleBuild: (suspend (AndroidProjectTree) -> Pair<ProjectApk, String>)? = null
    private val tree: AndroidProjectTree get() = checkNotNull(currentTree) { "请先调用 create_project 创建工程" }
    val hasCreatedProject get() = createChild != null && currentTree != null
    @Volatile var lastBuildSucceeded: Boolean? = null
        private set

    override suspend fun createProject(directoryName: String, applicationId: String, appName: String): String {
        check(currentTree == null) { "本次任务已经选定工程目录" }
        val create = checkNotNull(createChild) { "未授权创建工程目录" }
        val (created, summary) = create(directoryName, applicationId, appName)
        currentTree = created
        report("已新建工程目录 · $directoryName · $applicationId")
        return "$summary\nPaths are relative to the created project. Use app/build.gradle.kts directly, without the project folder name."
    }

    override fun createDirectory(path: String): String = tree.createProjectDirectory(path).also(report)

    override fun initializeProject(applicationId: String, appName: String): String =
        tree.initializeProject(applicationId, appName).also { report("已创建 Android 工程 · $applicationId") }

    override fun listFiles(): String = listProjectFiles("", "").ifBlank { "No project files found in the selected directory." }

    override fun listProjectFiles(directory: String, after: String): String = buildString {
        val page = tree.listRepositoryFiles(directory.takeUnless { it == "." }.orEmpty(), after)
        for (file in page.files) appendLine(file.path)
        if (page.after != null) {
            append("[Continues. Use list_project_files with the same directory and after=${page.after}]")
        }
    }

    override fun searchProject(query: String): String = searchProject(query, "", "")

    override fun searchProject(query: String, directory: String, after: String): String = buildString {
        require(query.length in 1..256 && '\n' !in query && '\r' !in query) { "请输入 1 至 256 个字符的单行搜索词" }
        val root = directory.takeUnless { it == "." }.orEmpty()
        val page = tree.searchRepository(query, root, after.takeIf(String::isNotEmpty)?.let(ProjectSearchCursor::decode))
        for (match in page.matches) appendLine("${match.path}:${match.line} ${match.preview}")
        if (page.next != null) {
            append("[Continues. Use search_project with the same query and directory and after=${page.next.encode()}]")
        } else if (page.matches.isEmpty()) {
            append("No matching lines.")
        }
    }

    override fun readFile(path: String): String = buildString {
        val page = tree.readRepositoryPage(path, ProjectTextPosition(), 12_000, Int.MAX_VALUE)
        append(page.content)
        page.next?.let { append("\n[Continues. Use read_project_lines with first_line=${it.line} and first_column=${it.column}]") }
    }

    override fun readProjectLines(path: String, firstLine: Int): String = readProjectLines(path, firstLine, 1)

    override fun readProjectLines(path: String, firstLine: Int, firstColumn: Int): String = buildString {
        val page = tree.readRepositoryPage(path, ProjectTextPosition(firstLine, firstColumn), 10_000, 100)
        if (page.content.isNotEmpty()) {
            val lines = page.content.lines()
            val trailingNewline = page.content.last() in "\r\n"
            for (index in 0 until if (trailingNewline) lines.lastIndex else lines.size) {
                append(firstLine + index)
                if (index == 0 && firstColumn != 1) append(':').append(firstColumn)
                append(' ').appendLine(lines[index])
            }
        }
        page.next?.let { append("[Continues. Use first_line=${it.line} and first_column=${it.column}]") }
    }

    override fun writeFile(path: String, content: String): String {
        return recordChange { tree.writeFile(path, content, protectFileClearing) }
    }

    override fun gitStatus(): String = tree.gitStatus()

    override suspend fun runScript(script: String, path: String): String {
        if (path.isEmpty() && isGitStatusCommand(script)) {
            return withContext(Dispatchers.IO) {
                try {
                    val page = readGitStatusPage(runInterruptible { gitStatus() }, 0, MAX_SHELL_OUTPUT_CHARS)
                    shellResult(0, output = page.text.trimEnd('\n'), truncated = page.nextOffset != null)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    shellResult(1, error = (failure.message ?: "Git 状态读取失败").take(MAX_SHELL_OUTPUT_CHARS))
                }
            }
        }
        return runProjectScript(context, script, if (path.isEmpty()) "" else tree.readFile(path))
    }

    override fun replaceInFile(path: String, old: String, new: String): String {
        return recordChange { tree.replaceInFile(path, old, new, protectFileClearing) }
    }

    private inline fun recordChange(write: () -> ProjectFileChange): String {
        val change = try {
            write()
        } catch (denied: ToolApprovalDenied) {
            throw denied
        } catch (failure: Exception) {
            // A document provider may fail after partially writing the file.
            invalidateBuild()
            throw failure
        }
        if (change.before != change.after) invalidateBuild()
        return change.summary.also(report)
    }

    private fun invalidateBuild() {
        lastBuildSucceeded = null
        onArtifact(null)
    }

    override suspend fun buildApk(): String = withContext(Dispatchers.IO) {
        lastBuildSucceeded = false
        onArtifact(null)
        check(runInterruptible { tree.hasAppModule() }) { "此目录没有 app 模块，无法构建 Android APK" }
        val worker = gradleBuild
        if (worker != null && tree.hasGradleWrapper()) {
            report("使用工程指定的 Gradle 构建")
            val (apk, diagnostics) = worker(tree)
            onArtifact(apk)
            lastBuildSucceeded = true
            val summary = "已生成调试 APK · ${apk.applicationId} · ${apk.file.length()} 字节"
            report(diagnostics)
            report(summary)
            return@withContext "$diagnostics\n$summary"
        }
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "android-build-").toFile()
        try {
            report("正在读取工程快照")
            runInterruptible { tree.createBuildSnapshot() }.use { snapshot ->
                val project = try {
                    OfflineComposeProject.read(snapshot.root)
                } catch (error: IllegalArgumentException) {
                    throw IllegalStateException("本地构建器无法读取此工程的 Gradle 配置。源码编译尚未开始。\n${error.message}", error)
                }
                val module = snapshot.root.resolve("app")
                report("准备离线 Compose SDK · ${project.applicationId}")
                val compiler = ComposeSdkCompiler(context)
                val sdk = runInterruptible { compiler.prepare() }
                val reachable = project.requiredLibraries()
                val groups = reachable + ("app" to project.appDependencies)
                val requested = groups.mapValues { it.value.maven.toList() }
                if (requested.values.any { it.isNotEmpty() }) {
                    report("解析 Maven Central 依赖 · " + (project.repositoryUrl ?: "repo.maven.apache.org"))
                }
                val artifacts = MavenCentralResolver(File(context.cacheDir, "maven-central"), project.repositoryUrl).resolveGroups(requested, sdk.providedMavenVersions)
                for ((group, jars) in artifacts) {
                    if (jars.isNotEmpty()) report(":$group · " + jars.joinToString { it.coordinate })
                }
                fun jars(group: String, compile: Boolean) = artifacts[group].orEmpty().filter { it.compileVisible == compile }.map { it.jar }
                val libraries = reachable.map { (name, deps) ->
                    JavaLibraryModule(name, snapshot.root.resolve(name), deps.projects.toList(), jars(name, true), jars(name, false))
                }
                val dependencies = ComposeBuildDependencies(libraries, project.appDependencies.projects.toList(),
                    jars("app", true), jars("app", false))
                val copyBudget = CopyBudget()
                for (task in project.preBuild) {
                    val files = runInterruptible { task.execute(module, copyBudget) }
                    report(":app:${task.name} · 已复制 $files 个文件")
                }
                val builder = DeviceApkBuilder(context)
                report("编译资源和清单")
                val resources = builder.prepare(module, work.resolve("resources").apply { mkdirs() },
                    sdk.androidJar, sdk.dependencyAars, project.namespace, project.applicationId,
                    project.minSdk, project.targetSdk, project.versionCode, project.versionName)
                currentCoroutineContext().ensureActive()
                report("编译项目源码、生成 DEX、运行 JUnit")
                val compilation = runInterruptible {
                    compiler.compile(module, work.resolve("classes").apply { mkdirs() },
                        sdk, resources.generatedSources, project.minSdk, dependencies)
                }
                val tests = compilation.tests
                val testSummary = tests?.output ?: "工程中没有 JUnit 测试"
                report(testSummary)
                check(tests == null || tests.passed) { testSummary }
                currentCoroutineContext().ensureActive()
                report("打包并校验签名")
                val output = builder.assemble(resources, compilation.dex, sdk.dependencyDex,
                    sdk.runtimeEntries + compilation.runtimeEntries, work.resolve("debug.apk"))
                check(output.isFile && output.length() > 0) { "打包工具未输出 APK" }
                currentCoroutineContext().ensureActive()
                val published = File(context.filesDir, "project-apks").apply { mkdirs() }
                    .resolve("${UUID.randomUUID()}.apk")
                Files.move(output.toPath(), published.toPath(), ATOMIC_MOVE)
                onArtifact(ProjectApk(published, project.applicationId))
                lastBuildSucceeded = true
                val summary = "已生成调试 APK · ${project.applicationId} · ${published.length()} 字节"
                report(summary)
                "$testSummary\n$summary\nAPK 保存在 AAH 私有目录。请在 Android 工程中使用「安装 APK」或「导出 APK」。"
            }
        } catch (error: LinkageError) {
            throw IllegalStateException("构建工具缺少运行依赖：${error.message ?: error.javaClass.simpleName}", error)
        } finally { work.deleteRecursively() }
    }
}
