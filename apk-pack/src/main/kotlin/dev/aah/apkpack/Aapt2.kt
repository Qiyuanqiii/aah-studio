package dev.aah.apkpack

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

internal class Aapt2(private val app: Context) {
    suspend fun run(directory: File, stage: String, arguments: List<String>) {
        val executable = File(app.applicationInfo.nativeLibraryDir, "libaah_aapt2.so")
        check(executable.canExecute()) { "APK 中缺少可执行的 AAPT2" }
        val dependencies = libraries()
        val process = ProcessBuilder(listOf(executable.absolutePath) + arguments)
            .directory(directory)
            .redirectErrorStream(true)
            .apply {
                environment()["LD_LIBRARY_PATH"] = dependencies.absolutePath
                environment()["TMPDIR"] = directory.absolutePath
            }
            .start()
        val output = StringBuilder()
        val reader = thread(name = "aapt2-output", isDaemon = true) {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line -> synchronized(output) {
                        if (output.length < 16_384) output.appendLine(line.take(4096))
                    } }
                }
            } catch (_: IOException) {
                // The parent closes the pipe after cancellation.
            }
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
            while (!process.waitFor(150, TimeUnit.MILLISECONDS)) {
                currentCoroutineContext().ensureActive()
                check(System.nanoTime() < deadline) { "$stage 超时" }
            }
            reader.join(2000)
            check(process.exitValue() == 0) { "$stage 失败\n${synchronized(output) { output.toString().trim() }}" }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
        }
    }

    private fun libraries(): File = synchronized(extractionLock) {
        val revision = app.assets.open("apk-pack/aapt2-libs.sha256").bufferedReader().use { it.readText().trim() }
        check(revision.matches(Regex("[a-f0-9]{64}"))) { "无效的 AAPT2 库版本标识" }
        val cache = File(app.codeCacheDir, "aapt2").apply { check(isDirectory || mkdirs()) }
        val libraries = File(cache, revision)
        if (libraries.isDirectory) return@synchronized libraries
        val packed = app.assets.open("apk-pack/aapt2-libs.zip").use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(packed).joinToString("") { "%02x".format(it) }
        check(digest == revision) { "AAPT2 库校验失败" }
        val temporary = Files.createTempDirectory(cache.toPath(), "unpack-").toFile()
        try {
            ZipInputStream(packed.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    check(!entry.isDirectory && entry.name.matches(Regex("lib[A-Za-z0-9_.+\\-]+"))) {
                        "无效的 AAPT2 库名称 ${entry.name}"
                    }
                    val destination = File(temporary, entry.name)
                    destination.outputStream().use { zip.copyTo(it) }
                    check(destination.setReadOnly()) { "无法保护 AAPT2 库 ${entry.name}" }
                }
            }
            Files.move(temporary.toPath(), libraries.toPath(), ATOMIC_MOVE)
            libraries
        } finally {
            temporary.deleteRecursively()
        }
    }

    private companion object { val extractionLock = Any() }
}
