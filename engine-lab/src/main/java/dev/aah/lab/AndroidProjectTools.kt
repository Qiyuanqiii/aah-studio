package dev.aah.lab

import android.content.Context
import dev.aah.apkpack.ApkResources
import dev.aah.apkpack.DeviceApkBuilder
import dev.aah.apkpack.ReleaseSigningKey
import dev.aah.lab.compiler.ComposeBuildDependencies
import dev.aah.lab.compiler.ComposeCompilation
import dev.aah.lab.compiler.ComposeSdk
import dev.aah.lab.compiler.DeviceCompiler
import dev.aah.lab.compiler.JavaLibraryModule
import dev.aah.maven.MavenCentralResolver
import dev.aah.lab.compiler.ComposeSdkCompiler
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class ProjectApk @JvmOverloads constructor(val file: File, val applicationId: String, val changeId: String? = null)

/** Keeps a commit receipt inside the tool text limit; the counts always describe the whole commit. */
private const val MAX_GIT_RECEIPT_PATHS = 100

internal class AndroidProjectTools(
    private val context: Context,
    tree: AndroidProjectTree?,
    private val report: (String) -> Unit,
    private val createChild: (suspend (String, String, String) -> Pair<AndroidProjectTree, String>)? = null,
    private val protectFileClearing: Boolean = false,
    private val onArtifact: (ProjectApk?) -> Unit,
) : SampleTools {
    private var currentTree = tree
    var captureInput: (File) -> Unit = {}
    var gradleBuild: (suspend (AndroidProjectTree) -> GradleApkResult)? = null
    private val tree: AndroidProjectTree get() = checkNotNull(currentTree) { "请先调用 create_project 创建工程" }
    val hasCreatedProject get() = createChild != null && currentTree != null
    @Volatile var lastBuildSucceeded: Boolean? = null
        private set
    @Volatile var lastBuildTestReport: String? = null
        private set
    var beforePackage: (DeviceCompiler.Result?) -> Unit = {}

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

    override fun listProjectFiles(directory: String, after: String): String = listProjectFiles(directory, after, "")

    override fun listProjectFiles(directory: String, after: String, glob: String): String = buildString {
        val page = tree.listRepositoryFiles(directory.takeUnless { it == "." }.orEmpty(), after, glob)
        for (file in page.files) appendLine(file.path)
        if (page.after != null) {
            append("[Continues. Use list_project_files with the same directory and glob and after=${page.after}]")
        } else if (glob.isNotEmpty() && page.files.isEmpty()) {
            append("No matching files.")
        }
    }

    override fun searchProject(query: String): String = searchProject(query, "", "")

    override fun searchProject(query: String, directory: String, after: String): String =
        searchProject(query, directory, after, regex = false, glob = "")

    override fun searchProject(query: String, directory: String, after: String, regex: Boolean, glob: String): String = buildString {
        val root = directory.takeUnless { it == "." }.orEmpty()
        val page = tree.searchRepository(query, root, after.takeIf(String::isNotEmpty)?.let(ProjectSearchCursor::decode), regex, glob)
        for (match in page.matches) appendLine("${match.path}:${match.line} ${match.preview}${match.columnHint}")
        if (page.skippedLongLines > 0) {
            appendLine("[Regex search skipped ${page.skippedLongLines} lines longer than 16384 characters on this page.]")
        }
        if (page.next != null) {
            append("[Continues. Use search_project with the same query, directory, regex, and glob and after=${page.next.encode()}]")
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

    override fun readProjectLines(path: String, firstLine: Int, firstColumn: Int): String =
        readProjectLines(path, firstLine, firstColumn, PROJECT_PAGE_LINES, PROJECT_PAGE_CHARS)

    override fun readProjectLines(path: String, firstLine: Int, firstColumn: Int, maxLines: Int, maxChars: Int): String = buildString {
        checkProjectPageLimits(maxLines, maxChars)
        val page = tree.readRepositoryPage(path, ProjectTextPosition(firstLine, firstColumn), maxChars, maxLines)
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

    override fun gitDiff(staged: Boolean, path: String, offset: Int): String {
        val page = tree.gitDiff(staged, path.takeUnless { it == "." }.orEmpty(), offset)
        return buildJsonObject {
            put("text", page.text)
            page.nextOffset?.let { put("next_offset", it) }
            if (page.truncated) put("truncated", true)
        }.toString()
    }

    override fun gitLog(limit: Int, offset: Int): String {
        val page = tree.gitLog(limit, offset)
        val commits = mutableListOf<JsonObject>()
        var length = 0
        for (commit in page.commits) {
            val json = buildJsonObject {
                put("id", commit.id)
                put("subject", commit.subject)
                put("author", commit.author)
                put("authored_at", commit.authoredAt)
            }
            length += json.toString().length + 1
            if (length > 15_000) break
            commits += json
        }
        return buildJsonObject {
            put("commits", JsonArray(commits))
            if (commits.size < page.commits.size) {
                put("next_offset", offset + commits.size)
            } else {
                page.nextOffset?.let { put("next_offset", it) }
                if (page.truncated) put("truncated", true)
            }
        }.toString()
    }


    override fun gitCommit(message: String, authorName: String, authorEmail: String): String {
        val result = tree.gitCommit(message, authorName, authorEmail)
        report("已创建 Git 提交 · ${result.id.take(12)} · ${result.committed.size} 个文件")
        return buildJsonObject {
            put("commit", result.id)
            put("committed", JsonArray(result.committed.take(MAX_GIT_RECEIPT_PATHS).map(::JsonPrimitive)))
            put("committed_count", result.committed.size)
            put("excluded", JsonArray(result.excluded.take(MAX_GIT_RECEIPT_PATHS).map(::JsonPrimitive)))
            put("excluded_count", result.excluded.size)
        }.toString()
    }

    /** 回执只带分支、远端名与去掉内嵌账号密码后的地址；令牌与密钥材料不进入回执。 */
    override fun gitPush(): String {
        val result = tree.gitPush()
        report("已推送 ${result.branch} 到 ${result.remote} · ${result.status}")
        return buildJsonObject {
            put("branch", result.branch)
            put("remote", result.remote)
            put("remote_url", result.url)
            put("destination", result.destination)
            put("commit", result.commit)
            put("status", result.status)
        }.toString()
    }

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
        val input = if (path.isEmpty()) "" else runInterruptible(Dispatchers.IO) { tree.readScriptInput(path) }
        return runProjectScript(context, script, input)
    }

    override fun replaceInFile(path: String, old: String, new: String): String {
        return recordChange { tree.replaceInFile(path, old, new, protectFileClearing) }
    }

    override fun applyProjectPatch(edits: List<ProjectPatchEdit>): String {
        val result = try {
            tree.applyProjectPatch(edits, protectFileClearing)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            invalidateBuild()
            throw cancelled
        }
        if (result.changed.isNotEmpty() || result.failure?.mayHaveChanged == true) invalidateBuild()
        for (path in result.changed) report("$path · 已应用补丁")
        result.failure?.let { report(it.message) }
        return result.encode()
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
        lastBuildTestReport = null
        onArtifact(null)
    }

    override suspend fun testProject(): String = withContext(Dispatchers.IO) {
        val project = tree
        check(runInterruptible { project.hasAppModule() }) { "此目录没有 app 模块，无法运行 Android 工程测试" }
        check(!runInterruptible { project.hasGradleWrapper() }) {
            "内置测试仅适用于无 Gradle Wrapper 的工程，不会自行启动 Gradle"
        }
        val tests = try {
            compileOffline(project, "android-test-") { it.compilation.tests }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            throw interrupted
        } catch (denied: ToolApprovalDenied) {
            throw denied
        } catch (access: ProjectAccessException) {
            throw access
        } catch (access: SecurityException) {
            throw access
        } catch (failure: Exception) {
            DeviceCompiler.Result("compile", false, 0, 0, failure.message ?: failure.javaClass.simpleName)
        }
        report(tests?.output ?: "工程中没有 JUnit 测试")
        projectJUnitResult(tests)
    }

    override suspend fun buildApk(): String = withContext(Dispatchers.IO) {
        lastBuildSucceeded = false
        lastBuildTestReport = null
        onArtifact(null)
        check(runInterruptible { tree.hasAppModule() }) { "此目录没有 app 模块，无法构建 Android APK" }
        if (runInterruptible { tree.hasGradleWrapper() }) {
            val worker = gradleBuild ?: throw TaskHold(RunPhase.REVIEW, "此工程需要 Gradle 构建器，请先在工程工具中进行构建预检")
            report("使用工程指定的 Gradle 构建")
            val (apk, diagnostics, testReport) = worker(tree)
            lastBuildTestReport = testReport
            onArtifact(apk)
            lastBuildSucceeded = true
            val summary = "已生成调试 APK · ${apk.applicationId} · ${apk.file.length()} 字节" +
                if (testReport == null) "\n未确认有实际执行且通过的 JUnit 测试" else ""
            report(diagnostics)
            report(summary)
            return@withContext "$diagnostics\n$summary"
        }
        // A saved configuration that cannot be read fails the build here; it never degrades to the device key.
        val releaseKey = runInterruptible { ReleaseSigningStore(context).identity() }.toReleaseSigningKey()
        compileOffline(tree, "android-build-", capture = captureInput) { result ->
            val (work, project, builder, resources, sdk, compilation) = result
            val tests = compilation.tests
            lastBuildTestReport = tests?.output
            val testSummary = tests?.output ?: "工程中没有 JUnit 测试"
            report(testSummary)
            beforePackage(tests)
            check(tests == null || tests.passed) { testSummary }
            currentCoroutineContext().ensureActive()
            report(if (releaseKey == null) "打包并校验签名" else "使用导入的自有密钥打包并校验签名")
            val output = builder.assemble(resources, compilation.dex, sdk.dependencyDex,
                sdk.runtimeEntries + compilation.runtimeEntries, work.resolve("debug.apk"), releaseKey)
            check(output.isFile && output.length() > 0) { "打包工具未输出 APK" }
            currentCoroutineContext().ensureActive()
            beforePackage(tests)
            val published = File(context.filesDir, "project-apks").apply { mkdirs() }
                .resolve("${UUID.randomUUID()}.apk")
            Files.move(output.toPath(), published.toPath(), ATOMIC_MOVE)
            onArtifact(ProjectApk(published, project.applicationId))
            lastBuildSucceeded = true
            val summary = (if (releaseKey == null) "已生成调试 APK" else "已生成签名 APK") +
                " · ${project.applicationId} · ${published.length()} 字节"
            // The summary stays the last reported line so the desk keeps recognising a generated build.
            if (releaseKey != null) report(releaseSigningNote(releaseKey.sha256))
            report(summary)
            val signing = if (releaseKey == null) "" else "\n${releaseSigningNote(releaseKey.sha256)}"
            "$testSummary\n$summary$signing\nAPK 保存在 AAH 私有目录。请在 Android 工程中使用「安装 APK」或「导出 APK」。"
        }
    }

    private data class OfflineCompilation(
        val work: File,
        val project: OfflineComposeProject,
        val builder: DeviceApkBuilder,
        val resources: ApkResources,
        val sdk: ComposeSdk,
        val compilation: ComposeCompilation,
    )

    private suspend fun <T> compileOffline(
        tree: AndroidProjectTree,
        prefix: String,
        capture: ((File) -> Unit)? = null,
        consume: suspend (OfflineCompilation) -> T,
    ): T {
        val work = Files.createTempDirectory(context.cacheDir.toPath(), prefix).toFile()
        return try {
            report("正在读取工程快照")
            runInterruptible { tree.createBuildSnapshot() }.use { snapshot ->
                capture?.invoke(snapshot.root)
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
                currentCoroutineContext().ensureActive()
                consume(OfflineCompilation(work, project, builder, resources, sdk, compilation))
            }
        } catch (error: LinkageError) {
            throw IllegalStateException("构建工具缺少运行依赖：${error.message ?: error.javaClass.simpleName}", error)
        } finally { work.deleteRecursively() }
    }
}

/** 未导入自有密钥时为 null，构建链沿用设备内自生成密钥；keystore 原文与口令不会进入 apk-pack。 */
internal fun SigningIdentity?.toReleaseSigningKey(): ReleaseSigningKey? =
    this?.let { ReleaseSigningKey(it.alias, it.privateKey, it.certificateChain) }

/** 回执与构建记录里的签名身份：只有证书指纹，别名、口令与密钥材料都不写。 */
internal fun releaseSigningNote(signerSha256: String): String = "签名身份 · 自有密钥 · 证书 SHA-256 $signerSha256"

/** Evidence is derived from the compiler/runner result, not from arbitrary text in diagnostics. */
internal fun projectJUnitResult(result: DeviceCompiler.Result?): String = buildJsonObject {
    val status = when {
        result == null -> "no_tests"
        result.passed && !result.noTests && result.testsRun > 0 && result.failures == 0 -> "passed"
        !result.passed && result.noTests && result.testsRun == 0 && result.failures == 0 -> "no_tests"
        else -> "failed"
    }
    put("status", status)
    put("tests_run", result?.testsRun ?: 0)
    put("failures", result?.failures ?: 0)
    put("diagnostics", redactTaskText(result?.output ?: "工程中没有 JUnit 测试")
        .take(2048).dropLastWhile(Character::isHighSurrogate))
}.toString()
