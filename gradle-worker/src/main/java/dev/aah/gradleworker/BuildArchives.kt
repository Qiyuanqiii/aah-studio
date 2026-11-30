package dev.aah.gradleworker

import android.content.Context
import android.net.Uri
import android.system.Os
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

internal object BuildArchives {
    private const val MAX_PROJECT = 256L * 1024 * 1024
    private const val MAX_TOOLCHAIN = 2L * 1024 * 1024 * 1024
    private const val MAX_DEPENDENCIES = 3L * 1024 * 1024 * 1024

    fun hasToolchain(context: Context) = context.assets.list("gradle-worker")?.contains("toolchain.zip") == true

    fun dependencyArchive(context: Context) = File(context.filesDir, "offline-modules-2.zip")

    fun importDependencies(context: Context, source: Uri) {
        require(source.scheme == "content") { "请选择离线依赖 ZIP" }
        val staged = Files.createTempFile(context.filesDir.toPath(), "dependencies-", ".zip")
        try {
            context.open(source).use { input ->
                Files.newOutputStream(staged).use { output -> transfer(input, output, MAX_DEPENDENCIES) }
            }
            ZipFile(staged.toFile()).use { zip ->
                val entries = zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toList()
                check(entries.any { it.startsWith("modules-2/files-2.1/") } &&
                    entries.any { it.startsWith("modules-2/metadata-2.107/") } && entries.all(::isDependency)) {
                    "依赖 ZIP 应包含 Gradle 8.11.1 的 modules-2/files-2.1 和 metadata-2.107"
                }
            }
            Files.move(staged, dependencyArchive(context).toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    fun extractProject(context: Context, source: Uri, destination: File) = context.open(source).use {
        unpack(it, destination, MAX_PROJECT, 12_000)
    }

    fun extractDependencies(context: Context, destination: File) {
        val archive = dependencyArchive(context)
        check(Files.isRegularFile(archive.toPath(), NOFOLLOW_LINKS)) { "请先在 Gradle 构建应用中导入离线依赖 ZIP" }
        archive.inputStream().use { unpack(it, destination, MAX_DEPENDENCIES, 90_000, allowedFile = ::isDependency) }
    }

    fun extractToolchain(context: Context, destination: File) {
        check(hasToolchain(context)) { "当前安装包未包含 Gradle 工具链" }
        val expected = context.assets.open("gradle-worker/toolchain.sha256").bufferedReader().use { it.readText().trim() }
        val digest = MessageDigest.getInstance("SHA-256")
        context.assets.open("gradle-worker/toolchain.zip").buffered().use { image ->
            val checked = DigestInputStream(image, digest)
            unpack(checked, destination, MAX_TOOLCHAIN, 30_000, readOnly = true)
            val buffer = ByteArray(16 * 1024)
            while (checked.read(buffer) != -1) checkInterrupted()
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } == expected) { "内置 Gradle 工具链校验失败" }
    }

    private fun Context.open(uri: Uri): InputStream = contentResolver.openInputStream(uri)
        ?: error("无法打开所选 ZIP")

    private fun isDependency(path: String) = path.startsWith("modules-2/files-2.1/") ||
        path.startsWith("modules-2/metadata-2.107/")

    private fun unpack(
        input: InputStream,
        directory: File,
        bytesLimit: Long,
        entryLimit: Int,
        readOnly: Boolean = false,
        allowedFile: (String) -> Boolean = { true },
    ) {
        val root = directory.toPath().toAbsolutePath()
        val zip = ZipInputStream(input)
        var available = bytesLimit
        var entries = 0
        while (true) {
            checkInterrupted()
            val entry = zip.nextEntry ?: break
            check(++entries <= entryLimit) { "ZIP 文件条目过多" }
            val name = entry.name.removeSuffix("/")
            check(name.length in 1..1024 && name.split('/').all { part ->
                part.isNotEmpty() && part != "." && part != ".." && part.none { it == '\\' || it == ':' || it.isISOControl() }
            }) { "ZIP 路径无效 ${entry.name.take(120)}" }
            val target = root.resolve(name).normalize()
            check(target.startsWith(root)) { "ZIP 路径无效 ${entry.name.take(120)}" }
            if (entry.isDirectory) {
                Files.createDirectories(target)
            } else {
                check(allowedFile(name)) { "离线依赖 ZIP 包含不支持的条目 ${entry.name.take(120)}" }
                Files.createDirectories(target.parent)
                Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
                    .use { output -> available -= transfer(zip, output, available) }
                if (readOnly) Os.chmod(target.toString(), 0x100)
            }
            zip.closeEntry()
        }
        check(entries > 0) { "ZIP 缺少文件" }
    }

    private fun transfer(input: InputStream, output: OutputStream, max: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            checkInterrupted()
            val count = input.read(buffer)
            if (count < 0) return size
            size += count
            check(size <= max) { "ZIP 超过大小上限" }
            output.write(buffer, 0, count)
        }
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }
}
