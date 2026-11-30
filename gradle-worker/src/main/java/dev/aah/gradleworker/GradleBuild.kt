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
import java.net.URI
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.xmlpull.v1.XmlPullParser

internal data class BuildResult(val exitCode: Int, val diagnostics: String, val apk: File? = null)

internal class GradleBuild(private val app: Context) {
    fun run(projectUri: Uri, tasks: List<String>, testFilter: String?, status: (String) -> Unit): BuildResult =
        synchronized(buildLock) {
            require(projectUri.scheme == "content") { "构建需要 AAH 提供的工程 ZIP" }
            require(tasks.size in 1..8 && tasks.all(taskName::matches)) { "Gradle 任务名称无效" }
            val testTask = tasks.singleOrNull { it.substringAfterLast(':').startsWith("test") }
            require(testFilter == null || (testTask != null && filterName.matches(testFilter))) { "测试过滤器无效" }
            val jobDir = File(app.cacheDir, "gradle-jobs")
            val resultDir = File(app.cacheDir, "gradle-result")
            deleteTree(jobDir.toPath())
            deleteTree(resultDir.toPath())
            Files.createDirectory(jobDir.toPath())
            try {
                val project = jobDir.resolve("project").directory().canonicalFile
                status("正在复制工程")
                BuildArchives.extractProject(app, projectUri, project)
                check(project.resolve("settings.gradle.kts").isFile || project.resolve("settings.gradle").isFile) {
                    "工程 ZIP 根目录缺少 Gradle settings 文件"
                }
                checkWrapperVersion(project)

                status("正在准备 JDK、Android SDK 和离线依赖")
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
                val command = mutableListOf(
                    "/system/bin/setsid", "/system/bin/sh", "-c", "printf 'AAH_GRADLE_PID=%s\\n' \"\$\$\"; exec \"\$@\"",
                    "aah-gradle", javaHome.resolve("bin/java").path,
                    "-Xmx256m", "-Dorg.gradle.native=false", "-classpath", distribution.path, "org.gradle.launcher.GradleMain",
                    "--offline", "--no-daemon", "--no-configuration-cache", "--no-watch-fs", "--console=plain", "--max-workers=1",
                    "-Dorg.gradle.jvmargs=-Xmx${daemonHeapMiB()}m -Dfile.encoding=UTF-8", "-Dorg.gradle.java.installations.auto-download=false",
                    "-Pkotlin.compiler.execution.strategy=out-of-process", "-Pandroid.aapt2FromMavenOverride=${aapt2.path}",
                )
                for (task in tasks) {
                    command += task
                    if (task == testTask && testFilter != null) command += listOf("--tests", testFilter)
                }
                val process = ProcessBuilder(command).directory(project).redirectErrorStream(true)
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
                status("正在运行 Gradle")
                val (exitCode, diagnostics) = execute(process)
                val tests = testReport(project)
                deleteTree(resultDir.toPath())
                val apk = if (exitCode == 0) publishApk(project, resultDir) else null
                val summary = if (exitCode == 0) null else failureSummary(exitCode, diagnostics)
                BuildResult(exitCode, listOfNotNull(summary, diagnostics, tests).joinToString("\n"), apk)
            } finally {
                deleteTree(jobDir.toPath())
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

    private fun execute(builder: ProcessBuilder): Pair<Int, String> {
        val process = builder.start()
        process.outputStream.close()
        val tail = StringBuilder()
        val processGroup = AtomicInteger()
        val reader = thread(name = "gradle-output", isDaemon = true) {
            try {
                process.inputStream.bufferedReader().use { input ->
                    val first = input.readLine()
                    if (first != null) {
                        val group = first.takeIf { it.startsWith("AAH_GRADLE_PID=") }?.substringAfter('=')?.toIntOrNull()
                        if (group != null && group > 1) processGroup.set(group) else synchronized(tail) { tail.appendLine(first) }
                    }
                    val buffer = CharArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        synchronized(tail) {
                            tail.append(buffer, 0, count)
                            if (tail.length > MAX_OUTPUT) tail.delete(0, tail.length - MAX_OUTPUT)
                        }
                    }
                }
            } catch (_: java.io.IOException) {
                // The read end is closed below when Gradle is cancelled or times out.
            }
        }
        try {
            val exited = process.waitFor(30, TimeUnit.MINUTES)
            if (exited) reader.join(1500)
            val log = synchronized(tail) { tail.toString().trimEnd() }
            return if (exited) process.exitValue() to log else -1 to "$log\nGradle 构建超过 30 分钟"
        } finally {
            try {
                val group = processGroup.get()
                if (group > 1) Os.kill(-group, OsConstants.SIGKILL)
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.ESRCH) android.util.Log.w("AAHGradleWorker", "无法清理 Gradle 进程组", error)
            }
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
        }
    }

    private fun publishApk(project: File, output: File): File? {
        val files = checkedDirectory(project, "app/build/outputs/apk/debug")?.listFiles().orEmpty()
            .filter { it.extension == "apk" && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
        val apk = files.singleOrNull() ?: return null
        check(apk.length() in 1..(192L * 1024 * 1024)) { "Gradle APK 大小无效" }
        return Files.createDirectory(output.toPath()).toFile().resolve("app-debug.apk").also { apk.copyTo(it) }
    }

    private fun testReport(project: File): String? {
        val reports = checkedDirectory(project, "app/build/test-results/testDebugUnitTest")?.listFiles().orEmpty()
            .filter { it.name.startsWith("TEST-") && it.extension == "xml" && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
        if (reports.isEmpty()) return null
        var tests = 0L
        var failures = 0L
        var errors = 0L
        var skipped = 0L
        for (report in reports) {
            if (report.length() > 2L * 1024 * 1024) return "JUnit 报告超过读取上限"
            try {
                report.inputStream().use { input ->
                    val parser = Xml.newPullParser()
                    parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                    parser.setInput(input, null)
                    while (parser.next() != XmlPullParser.END_DOCUMENT) {
                        if (parser.eventType != XmlPullParser.START_TAG || parser.name != "testsuite") continue
                        fun count(name: String) = parser.getAttributeValue(null, name)?.toLongOrNull() ?: 0
                        tests += count("tests")
                        failures += count("failures")
                        errors += count("errors")
                        skipped += count("skipped")
                        break
                    }
                }
            } catch (_: Exception) {
                return "无法读取 JUnit 报告 ${report.name}"
            }
        }
        return "JUnit · $tests 项测试 · $failures 失败 · $errors 错误 · $skipped 跳过"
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

    private companion object {
        private val buildLock = Any()
        private val taskName = Regex("(?::[A-Za-z][A-Za-z0-9_-]{0,63}){1,6}")
        private val filterName = Regex("[A-Za-z0-9_.*$]{1,255}")
        private val wrapperDistribution = Regex("gradle-([0-9][A-Za-z0-9.-]*)-(?:bin|all)\\.zip")
        private const val VERSION = "8.11.1"
        private const val MAX_OUTPUT = 36_000
    }
}
