package dev.aah.maven

import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.coroutines.CoroutineContext

internal class MavenCentralCache(
    private val cache: File,
    private val context: CoroutineContext,
    private val repository: MavenCentralRepository,
) {
    private val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3)
    private val loaded = mutableMapOf<String, File>()
    private var total = 0L

    fun pom(coordinate: Coordinate): File = get(coordinate, "pom", 1024 * 1024)
    fun jar(coordinate: Coordinate): File = get(coordinate, "jar", 24 * 1024 * 1024)

    private fun get(coordinate: Coordinate, extension: String, limit: Int): File {
        val path = "${coordinate.path}.$extension"
        loaded[path]?.let { return it }
        val artifact = File(cache, "${repository.cacheVersion}/$path")
        val hash = File(artifact.path + ".sha256")
        checkBudget()
        if (!verified(artifact, hash, limit)) {
            try {
                download(path, artifact, hash, limit, extension)
            } catch (error: IOException) {
                throw IOException("Maven 下载失败 · ${repository.baseUrl}/$path · ${error.message}", error)
            }
        }
        total += artifact.length()
        check(total <= 96 * 1024 * 1024) { "Maven POM 和 JAR 合计超过 96 MiB" }
        loaded[path] = artifact
        return artifact
    }

    private fun verified(artifact: File, hash: File, limit: Int): Boolean {
        if (!artifact.isFile || artifact.length() !in 1..limit.toLong() || hash.length() != 64L) return false
        val expected = hash.readText(Charsets.US_ASCII)
        if (!expected.matches(sha256Pattern)) return false
        val digest = MessageDigest.getInstance("SHA-256")
        artifact.inputStream().buffered().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                checkBudget()
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.hex() == expected
    }

    private fun download(path: String, artifact: File, hash: File, limit: Int, extension: String) {
        val bytes = ByteArrayOutputStream()
        request("$path.sha1", 1024, bytes)
        val expected = bytes.toString("US-ASCII").trim().substringBefore(' ').lowercase()
        check(expected.matches(sha1Pattern)) { "Maven Central 缺少有效校验和 $path" }
        val directory = Files.createDirectories(checkNotNull(artifact.parentFile).toPath())
        val staged = Files.createTempDirectory(directory, "download-").toFile()
        try {
            val temporary = File(staged, artifact.name)
            val hashes = downloadTo(path, limit, temporary)
            check(hashes.sha1 == expected) { "Maven Central 文件校验失败 $path" }
            if (extension == "jar") checkJar(temporary)
            val marker = File(staged, "sha256").apply { writeText(hashes.sha256, Charsets.US_ASCII) }
            Files.move(temporary.toPath(), artifact.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            Files.move(marker.toPath(), hash.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.deleteRecursively()
        }
    }

    private fun downloadTo(path: String, limit: Int, file: File): Digests = retry {
        file.outputStream().buffered().use { requestOnce(path, limit, it) }
    }

    private fun request(path: String, limit: Int, output: ByteArrayOutputStream) = retry {
        output.reset()
        requestOnce(path, limit, output)
    }

    private fun requestOnce(path: String, limit: Int, output: OutputStream): Digests {
        checkBudget()
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
        val connection = URL("${repository.baseUrl}/$path").openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = minOf(10_000L, remaining).toInt()
        connection.readTimeout = minOf(15_000L, remaining).toInt()
        connection.setRequestProperty("Accept-Encoding", "identity")
        try {
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                throw HttpFailure("Maven Central HTTP $status · $path", status == 408 || status == 429 || status in 500..599)
            }
            val contentLength = connection.contentLengthLong
            check(contentLength != 0L && contentLength <= limit) { "Maven 文件大小无效 · $path（上限 $limit 字节）" }
            val sha1 = MessageDigest.getInstance("SHA-1")
            val sha256 = MessageDigest.getInstance("SHA-256")
            var length = 0L
            connection.inputStream.buffered().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    checkBudget()
                    val size = input.read(buffer)
                    if (size < 0) break
                    length += size
                    check(length <= limit && total + length <= 96 * 1024 * 1024) { "Maven 下载超过大小上限 · $path" }
                    sha1.update(buffer, 0, size)
                    sha256.update(buffer, 0, size)
                    output.write(buffer, 0, size)
                }
            }
            if (length == 0L || (contentLength >= 0 && contentLength != length)) throw IOException("Maven Central 文件不完整 · $path")
            return Digests(sha1.hex(), sha256.hex())
        } finally {
            connection.disconnect()
        }
    }

    private fun checkBudget() {
        context.ensureActive()
        check(System.nanoTime() < deadline) { "Maven 依赖解析超过 3 分钟" }
    }

    private fun <T> retry(download: () -> T): T {
        try {
            return download()
        } catch (error: IOException) {
            if (error is HttpFailure && !error.retryable) throw error
        }
        return download()
    }

    private fun checkJar(file: File) {
        ZipFile(file).use { archive ->
            val names = mutableSetOf<String>()
            var expanded = 0L
            for (entry in archive.entries().asSequence().filterNot { it.isDirectory }) {
                val path = entry.name
                require(path.split('/').none { it.isEmpty() || it == "." || it == ".." } && '\\' !in path &&
                    ':' !in path && '\u0000' !in path && names.add(path)) { "Maven JAR 含无效或重复文件 ${file.name}: $path" }
                require(!unsupportedEntry.containsMatchIn(path.lowercase())) {
                    "Maven JAR 必须为纯 Java 库 ${file.name}: $path"
                }
                check(entry.size in 0..(80L * 1024 * 1024)) { "Maven JAR 文件解压过大 ${file.name}: $path" }
                expanded += entry.size
                check(expanded <= 80 * 1024 * 1024 && names.size <= 32_768) { "Maven JAR 解压超过上限 ${file.name}" }
            }
        }
    }

    private class HttpFailure(message: String, val retryable: Boolean) : IOException(message)
    private data class Digests(val sha1: String, val sha256: String)

    private companion object {
        val sha1Pattern = Regex("[a-f0-9]{40}")
        val sha256Pattern = Regex("[a-f0-9]{64}")
        val unsupportedEntry = Regex("\\.(?:so(?:\\.\\d+)*|dll|dylib|jnilib|a|jar|aar|dex)$")
        fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
    }
}
