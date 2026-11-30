package dev.aah.lab.compiler

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/** Launches the build tools packaged in the APK. Project bytecode runs in the isolated test service. */
class KotlinToolchain(context: Context) {
    private val app = context.applicationContext

    fun standardLibrary(): File = File(image(), "compiler/kotlin-stdlib-2.3.21.jar")

    fun compile(
        sources: List<File>,
        output: File,
        classpath: List<File>,
        compose: Boolean = false,
        friendPaths: List<File> = emptyList(),
        diagnostics: (String) -> Unit,
    ): Boolean {
        val root = image()
        check(sources.isNotEmpty() && sources.all { it.isFile && it.extension in setOf("kt", "java") })
        check(output.isDirectory || output.mkdirs())
        val jars = File(root, "compiler").listFiles().orEmpty().filter { it.extension == "jar" }.sortedBy { it.name }
        val arguments = mutableListOf("-no-jdk", "-no-stdlib", "-no-reflect", "-jvm-target", "1.8",
            "-classpath", classpath.joinToString(":") { it.absolutePath }, "-d", output.absolutePath)
        if (compose) {
            val plugin = jars.single { it.name.startsWith("kotlin-compose-compiler-plugin-embeddable-") }
            arguments += "-Xplugin=${plugin.absolutePath}"
        }
        if (friendPaths.isNotEmpty()) arguments += "-Xfriend-paths=${friendPaths.joinToString(",") { it.absolutePath }}"
        arguments += sources.map { it.absolutePath }
        return runTool(root, Tool.KOTLIN, jars, arguments, if (compose) 150 else 65, diagnostics)
    }

    fun mergeManifest(classpath: List<File>, arguments: List<String>, diagnostics: (String) -> Unit): Boolean {
        val root = image()
        return runTool(root, Tool.MANIFEST, classpath + File(root, "compiler/kotlin-stdlib-2.3.21.jar"),
            arguments, 65, diagnostics)
    }

    private enum class Tool(val switches: List<String>, val label: String) {
        KOTLIN(emptyList(), "Kotlin/JVM compiler"),
        MANIFEST(listOf("--manifest-merger"), "Android manifest merger"),
    }

    private fun runTool(
        root: File, tool: Tool, jars: List<File>, arguments: List<String>, timeout: Long, diagnostics: (String) -> Unit,
    ): Boolean {
        val jre = File(root, "jre")
        val nativeDir = File(app.applicationInfo.nativeLibraryDir)
        val launcher = File(nativeDir, "libjava_launcher.so")
        check(launcher.canExecute()) { "APK 中缺少 Android OpenJDK 启动器" }
        val tmp = Files.createTempDirectory(app.cacheDir.toPath(), "jvm-tool-").toFile()
        try {
            val command = mutableListOf(launcher.absolutePath)
            command += tool.switches
            command += listOf("-Xmx512m", "-XX:-UsePerfData", "-XX:ActiveProcessorCount=2")
            // This Android OpenJDK build needs the interpreter on ARM64 devices with tagged native heap pointers.
            if (Build.SUPPORTED_ABIS.first() == "arm64-v8a") {
                command += listOf("-Xint", "-XX:-UseCompressedOops", "-XX:-UseCompressedClassPointers")
            }
            command += listOf(
                "-Djava.awt.headless=true", "-Djava.io.tmpdir=${tmp.absolutePath}",
                "-Dkotlin.colors.enabled=false", "-Djava.class.path=" + jars.joinToString(":") { it.absolutePath },
                "--",
            )
            if (tool == Tool.KOTLIN) {
                val argfile = File(tmp, "kotlinc.args")
                argfile.bufferedWriter().use { writer ->
                    for (argument in arguments) {
                        writer.append('"').append(argument.replace("\\", "\\\\").replace("\"", "\\\"")).appendLine('"')
                    }
                }
                command += "@${argfile.absolutePath}"
            } else {
                command += arguments
            }
            val builder = ProcessBuilder(command).directory(tmp).redirectErrorStream(true)
            builder.environment().apply {
                for (variable in listOf("_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH")) remove(variable)
                put("JAVA_HOME", jre.absolutePath)
                put("HOME", tmp.absolutePath)
                put("TMPDIR", tmp.absolutePath)
                put("LD_LIBRARY_PATH", "${jre.absolutePath}/lib/server:${jre.absolutePath}/lib:${nativeDir.absolutePath}")
            }
            val child = builder.start()
            val text = StringBuilder()
            val reader = thread(name = "jvm-tool-output", isDaemon = true) {
                try {
                    child.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) synchronized(text) {
                            if (text.length < 16_384) text.appendLine(line.take(4096))
                        }
                    }
                } catch (_: IOException) {
                    // The parent also closes the pipe when cancelling or stopping a timed-out child.
                }
            }
            try {
                if (!child.waitFor(timeout, TimeUnit.SECONDS)) {
                    diagnostics("${tool.label} timed out.")
                    return false
                }
                reader.join(2000)
                val message = synchronized(text) { text.toString().trim() }
                if (child.exitValue() != 0) {
                    diagnostics("${tool.label} exited with code ${child.exitValue()}.\n$message")
                    return false
                }
                if (message.isNotEmpty()) diagnostics(message)
                return true
            } finally {
                if (child.isAlive) child.destroyForcibly()
                child.inputStream.close()
            }
        } finally { tmp.deleteRecursively() }
    }

    /** Build the trusted image once per APK image revision. Atomic rename makes interrupted extraction retryable. */
    private fun image(): File = synchronized(installLock) {
        val revision = app.assets.open("kotlin-host/runtime.sha256").bufferedReader().use { it.readText().trim() }
        check(revision.matches(Regex("[a-f0-9]{64}"))) { "无效的 Kotlin 工具链版本标识" }
        val cache = File(app.codeCacheDir, "aah-kotlin").canonicalFile.apply {
            check(isDirectory || mkdirs()) { "无法创建 Kotlin 工具链缓存" }
        }
        val image = File(cache, revision)
        if (image.isDirectory) return@synchronized image
        val stage = Files.createTempDirectory(cache.toPath(), "install-").toFile()
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            app.assets.open("kotlin-host/runtime.zip").use { asset ->
                val checked = DigestInputStream(asset.buffered(), digest)
                val zip = ZipInputStream(checked)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val dest = File(stage, entry.name)
                    check(dest.canonicalFile == dest && dest.toPath().startsWith(stage.toPath()) && !entry.isDirectory) {
                        "工具链包含无效路径 ${entry.name}"
                    }
                    val parent = requireNotNull(dest.parentFile)
                    check(parent.isDirectory || parent.mkdirs())
                    // The descriptor opened by O_CREAT is writable; the inode has read-only mode from creation.
                    val fd = Os.open(dest.absolutePath,
                        OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW, 0x100)
                    try { FileOutputStream(fd).use { zip.copyTo(it) } }
                    finally { if (fd.valid()) Os.close(fd) }
                    zip.closeEntry()
                }
                val buffer = ByteArray(8192)
                while (checked.read(buffer) >= 0) { /* include the ZIP central directory in the digest */ }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == revision) { "Kotlin 工具链资产校验失败" }
            check(File(stage, "jre/lib/server/libjvm.so").isFile && File(stage, "jre/lib/modules").isFile)
            Files.move(stage.toPath(), image.toPath(), ATOMIC_MOVE)
            image
        } finally { if (stage.exists()) stage.deleteRecursively() }
    }

    private companion object { val installLock = Any() }
}
