package dev.aah.gradleworker

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Xml
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.xmlpull.v1.XmlPullParser

internal data class JUnitSummary(val tests: Long, val failures: Long, val errors: Long, val skipped: Long) {
    fun addSuite(attribute: (String) -> String?): JUnitSummary {
        fun count(name: String) = requireNotNull(attribute(name)?.toLongOrNull()?.takeIf { it >= 0 })
        val total = count("tests")
        val failed = count("failures")
        val broken = count("errors")
        val ignored = count("skipped")
        require(failed <= total && broken <= total - failed && ignored <= total - failed - broken)
        return JUnitSummary(Math.addExact(tests, total), Math.addExact(failures, failed),
            Math.addExact(errors, broken), Math.addExact(skipped, ignored))
    }

    override fun toString() = "JUnit · $tests 项测试 · $failures 失败 · $errors 错误 · $skipped 跳过"
}

internal data class BuildResult(
    val exitCode: Int,
    val diagnostics: String,
    val apk: File? = null,
    val failure: String? = null,
    val tests: JUnitSummary? = null,
)

// Candidates for read-only observation, not a relaxation of test-filter admission.
internal fun GradleSelection.reportCandidates(assembleApk: Boolean): List<String> =
    if (assembleApk) (tasks + ":app:testDebugUnitTest").distinct() else tasks

internal class GradleBuild(private val app: Context) {
    fun run(
        projectUri: Uri,
        selection: GradleSelection,
        logFile: File? = null,
        assembleApk: Boolean = false,
        status: (String) -> Unit,
    ): BuildResult {
        buildLock.lockInterruptibly()
        try {
            require(projectUri.scheme == "content") { "构建需要 AAH 提供的工程 ZIP" }
            val jobDir = File(app.cacheDir, "gradle-jobs")
            val resultDir = File(app.cacheDir, "gradle-result")
            deleteTree(jobDir.toPath())
            if (assembleApk) deleteTree(resultDir.toPath())
            Files.createDirectory(jobDir.toPath())
            val output = logFile ?: jobDir.resolve("build.log")
            fun progress(message: String) {
                logFile?.appendText("$message\n")
                status(message)
            }
            try {
                val project = jobDir.resolve("project").directory().canonicalFile
                progress("正在复制工程")
                BuildArchives.extractProject(app, projectUri, project)
                check(project.resolve("settings.gradle.kts").isFile || project.resolve("settings.gradle").isFile) {
                    "工程 ZIP 根目录缺少 Gradle settings 文件"
                }
                checkWrapperVersion(project)

                progress("正在准备 JDK、Android SDK 和离线依赖")
                val toolchain = jobDir.resolve("toolchain").directory()
                BuildArchives.extractToolchain(app, toolchain)
                val user = jobDir.resolve("gradle-user").directory()
                BuildArchives.extractDependencies(app, user.resolve("caches").directory())
                val javaHome = toolchain.resolve("jre")
                val sdk = toolchain.resolve("sdk")
                val native = File(app.applicationInfo.nativeLibraryDir)
                for ((path, lib) in mapOf(
                    "bin/java" to "java", "bin/javac" to "javac", "bin/jlink" to "jlink", "bin/jmod" to "jmod",
                    "lib/jspawnhelper" to "jspawnhelper",
                )) link(javaHome.resolve(path), executable(native, lib))
                val aapt2 = sdk.resolve("build-tools/34.0.0/aapt2")
                link(aapt2, executable(native, "aapt2"))
                val tmp = jobDir.resolve("tmp").directory()
                val home = jobDir.resolve("home").directory()
                val distribution = toolchain.resolve("gradle-$VERSION/lib/gradle-gradle-cli-main-$VERSION.jar")
                check(distribution.isFile && javaHome.resolve("lib/modules").isFile) { "内置 Gradle 工具链不完整" }
                val jvm = mutableListOf(
                    "-Djava.io.tmpdir=${tmp.path}", "-Duser.home=${home.path}", "-XX:-UsePerfData", "-XX:ActiveProcessorCount=2",
                    "-Dorg.sqlite.lib.path=${native.path}", "-Dorg.sqlite.lib.name=libgradle_sqlitejdbc.so",
                )
                if (Build.SUPPORTED_ABIS.first() == "arm64-v8a") {
                    jvm += listOf("-Xint", "-XX:-UseCompressedOops", "-XX:-UseCompressedClassPointers")
                }
                val groupFile = jobDir.resolve("process-group")
                val reportCandidates = selection.reportCandidates(assembleApk)
                val observe = reportCandidates.isNotEmpty()
                val init = jobDir.resolve("aah-aggregate-tests.gradle")
                if (observe) {
                    app.assets.open(init.name).use { input -> init.outputStream().use { input.copyTo(it) } }
                    // The legacy build can run this test as a dependency rather than a CLI selector.
                    if (assembleApk) jobDir.resolve("aah-legacy-apk").createNewFile()
                }
                val command = listOf(
                    "/system/bin/setsid", "/system/bin/sh", "-c",
                    "printf '%s\\n' \"\$\$\" > \"\$1\" || exit 1; shift; IFS= read -r start || exit 1; exec \"\$@\"",
                    "aah-gradle", groupFile.path, javaHome.resolve("bin/java").path,
                    "-Xmx256m", "-Dorg.gradle.native=false", "-classpath", distribution.path, "org.gradle.launcher.GradleMain",
                    "--offline", "--no-daemon", "--no-configuration-cache", "--no-watch-fs", "--console=plain", "--max-workers=1",
                    "-Dorg.gradle.jvmargs=-Xmx${daemonHeapMiB()}m -Dfile.encoding=UTF-8", "-Dorg.gradle.java.installations.auto-download=false",
                    "-Pkotlin.compiler.execution.strategy=out-of-process", "-Pandroid.aapt2FromMavenOverride=${aapt2.path}",
                ) + (if (observe) listOf("--init-script", init.path) else emptyList()) + selection.arguments()
                val process = ProcessBuilder(command).directory(project).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(output))
                process.environment().apply {
                    clear()
                    put("JAVA_HOME", javaHome.path)
                    put("HOME", home.path)
                    put("TMPDIR", tmp.path)
                    put("ANDROID_HOME", sdk.path)
                    put("ANDROID_SDK_ROOT", sdk.path)
                    // AGP keeps its default debug signing key here across clean builds.
                    put("ANDROID_USER_HOME", app.noBackupFilesDir.resolve("android-sdk-user").directory().path)
                    put("GRADLE_USER_HOME", user.path)
                    put("JAVA_TOOL_OPTIONS", jvm.joinToString(" "))
                    put("LD_LIBRARY_PATH", listOf(javaHome.resolve("lib/server"), javaHome.resolve("lib"), toolchain.resolve("aapt2"), native).joinToString(":"))
                    put("PATH", "${javaHome.resolve("bin").path}:/system/bin")
                    put("LANG", "C.UTF-8")
                }
                progress("正在运行 Gradle")
                val outputStart = output.length()
                val exitCode = execute(process, groupFile)
                if (exitCode == -1) output.appendText("\nGradle 构建超过 30 分钟\n")
                val diagnostics = readTail(output, outputStart)
                val report = testReport(project, reportCandidates, jobDir.resolve("aah-test-suites.tsv"))
                report?.let { logFile?.appendText("\n${it.message}\n") }
                val apk = if (assembleApk && exitCode == 0) publishApk(project, resultDir) else null
                val failure = if (exitCode == 0) null else failureSummary(exitCode, diagnostics)
                return BuildResult(
                    exitCode, listOfNotNull(failure, diagnostics, report?.message).joinToString("\n"),
                    apk, failure, report?.summary,
                )
            } finally {
                deleteTree(jobDir.toPath())
            }
        } finally {
            buildLock.unlock()
        }
    }

    private fun checkWrapperVersion(project: File) {
        val wrapper = project.resolve("gradle/wrapper/gradle-wrapper.properties")
        check(wrapper.isFile) { "工程缺少 Gradle Wrapper 版本声明。当前构建器包含 Gradle $VERSION" }
        val settings = Properties().apply { wrapper.inputStream().use(::load) }
        val archive = try {
            URI(settings.getProperty("distributionUrl").orEmpty()).path?.substringAfterLast('/').orEmpty()
        } catch (_: java.net.URISyntaxException) { "" }
        val requested = wrapperDistribution.matchEntire(archive)?.groupValues?.get(1)
        check(requested != null) { "无法识别工程声明的 Gradle 版本。当前构建器包含 Gradle $VERSION" }
        check(requested == VERSION) { "工程声明 Gradle $requested。当前构建器包含 Gradle $VERSION" }
    }

    private fun failureSummary(exitCode: Int, output: String): String {
        val cause = output.lineSequence().dropWhile { it.trim() != "* What went wrong:" }.drop(1).firstOrNull()
            ?: output.lineSequence().filter(String::isNotBlank).lastOrNull()
        return "Gradle $VERSION · 退出码 $exitCode" + if (cause.isNullOrBlank()) "" else "\n${cause.take(400)}"
    }

    private fun daemonHeapMiB(): Long {
        val memory = ActivityManager.MemoryInfo()
        app.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        // D8 merges the full dependency graph in a fresh worker; reserve the remaining device memory for Android.
        return (memory.totalMem / (1024 * 1024) * 2 / 3).coerceIn(896, 2048)
    }

    private fun execute(builder: ProcessBuilder, groupFile: File): Int {
        val process = builder.start()
        var group = 0
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (process.isAlive && System.nanoTime() < deadline) {
                group = groupFile.takeIf(File::isFile)?.readText()
                    ?.takeIf { it.endsWith('\n') }?.trimEnd()?.toIntOrNull() ?: 0
                if (group > 1) break
                Thread.sleep(20)
            }
            check(group > 1) { "无法启动 Gradle 进程组" }
            // The launcher waits for this byte so a cancellation always knows which process group to stop.
            process.outputStream.use { it.write('\n'.code) }
            return if (process.waitFor(30, TimeUnit.MINUTES)) process.exitValue() else -1
        } finally {
            try {
                if (group > 1) Os.kill(-group, OsConstants.SIGKILL)
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.ESRCH) android.util.Log.w("AAHGradleWorker", "无法清理 Gradle 进程组", error)
            }
            if (process.isAlive) process.destroyForcibly()
            process.outputStream.close()
        }
    }

    private fun readTail(output: File, start: Long): String = RandomAccessFile(output, "r").use { file ->
        val end = file.length()
        val offset = maxOf(start, end - MAX_OUTPUT * 4)
        file.seek(offset)
        val bytes = ByteArray((end - offset).coerceAtLeast(0).toInt())
        file.readFully(bytes)
        bytes.toString(Charsets.UTF_8).trimEnd().takeLast(MAX_OUTPUT)
    }

    private fun publishApk(project: File, output: File): File? {
        val files = checkedDirectory(project, "app/build/outputs/apk/debug")?.listFiles().orEmpty()
            .filter { it.extension == "apk" && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
        val apk = files.singleOrNull() ?: return null
        check(apk.length() in 1..(192L * 1024 * 1024)) { "Gradle APK 大小无效" }
        return Files.createDirectory(output.toPath()).toFile().resolve("app-debug.apk").also { apk.copyTo(it) }
    }

    private data class TestReport(val summary: JUnitSummary?, val message: String)

    private fun testReport(project: File, tasks: List<String>, evidence: File): TestReport? {
        if (tasks.isEmpty()) return null
        val observed = readAggregateSuites(evidence, tasks.toSet())
            ?: return TestReport(null, "无法核对 Gradle 本次测试清单")
        var total = JUnitSummary(0, 0, 0, 0)
        var found = false
        for (expected in observed.values) {
            val reports = checkedDirectory(project, expected.reportPath)
                ?: return TestReport(null, "缺少 Gradle 本次执行的 JUnit 报告")
            val report = taskReport(reports)
                ?: return TestReport(null, "缺少 Gradle 本次执行的 JUnit 报告")
            val suite = report.summary ?: return report
            if (!expected.matches(suite)) return TestReport(null, "JUnit 报告与本次测试计数不一致")
            total = try {
                JUnitSummary(Math.addExact(total.tests, suite.tests), Math.addExact(total.failures, suite.failures),
                    Math.addExact(total.errors, suite.errors), Math.addExact(total.skipped, suite.skipped))
            } catch (_: ArithmeticException) { return TestReport(null, "JUnit 测试计数超限") }
            found = true
        }
        return if (found) TestReport(total, total.toString()) else null
    }

    private fun taskReport(directory: File): TestReport? {
        val reports = directory.listFiles().orEmpty()
            .filter { it.name.startsWith("TEST-") && it.extension == "xml" && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
        if (reports.isEmpty()) return null
        var summary = JUnitSummary(0, 0, 0, 0)
        for (report in reports) {
            if (report.length() > 2L * 1024 * 1024) return TestReport(null, "JUnit 报告超过读取上限")
            try {
                report.inputStream().use { input ->
                    val parser = Xml.newPullParser()
                    parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                    parser.setInput(input, null)
                    // Gradle writes one suite per TEST-*.xml. Neither a missing counter
                    // nor an interrupted file is evidence of zero failures.
                    require(parser.nextTag() == XmlPullParser.START_TAG && parser.name == "testsuite")
                    summary = summary.addSuite { parser.getAttributeValue(null, it) }
                    var closed = false
                    while (parser.next() != XmlPullParser.END_DOCUMENT) {
                        if (parser.eventType == XmlPullParser.START_TAG) require(!closed && parser.name != "testsuite")
                        if (parser.eventType == XmlPullParser.END_TAG && parser.depth == 1) closed = parser.name == "testsuite"
                    }
                    require(closed)
                }
            } catch (_: Exception) {
                return TestReport(null, "无法读取 JUnit 报告 ${report.name}")
            }
        }
        return TestReport(summary, summary.toString())
    }

    private fun checkedDirectory(project: File, path: String): File? {
        val directory = project.resolve(path)
        return directory.takeIf { it.isDirectory && it.canonicalFile == it.absoluteFile }
    }

    private fun File.directory(): File = Files.createDirectories(toPath()).toFile()

    private fun executable(native: File, name: String): File = native.resolve("libgradle_$name.so").also {
        check(it.canExecute()) { "安装包缺少 $name 启动器" }
    }

    private fun link(path: File, target: File) {
        path.parentFile?.directory()
        Files.deleteIfExists(path.toPath())
        Files.createSymbolicLink(path.toPath(), target.toPath())
    }

    private fun deleteTree(directory: Path) {
        if (!Files.exists(directory, NOFOLLOW_LINKS)) return
        Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(directory: Path, error: java.io.IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(directory)
                return FileVisitResult.CONTINUE
            }
        })
    }

    companion object {
        private val buildLock = ReentrantLock()
        private val wrapperDistribution = Regex("gradle-([0-9][A-Za-z0-9.-]*)-(?:bin|all)\\.zip")
        const val VERSION = "8.11.1"
        private const val MAX_OUTPUT = 36_000
    }
}
