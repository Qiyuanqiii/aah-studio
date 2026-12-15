package dev.aah.gradleworker

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** Package structure only. Never evaluate a project or grant access to worker-private files. */
internal enum class WorkerInput(val wireValue: String) {
    PRESENT("present"), MISSING("missing"), INVALID("invalid"), UNKNOWN("unknown"),
}

internal data class DependencyEvidence(val state: WorkerInput, val missingHashes: List<String>?)

internal object WorkerReadiness {
    private val nativeTools = listOf("java", "javac", "jlink", "jmod", "jspawnhelper", "aapt2", "sqlitejdbc")
    private val sha256 = Regex("[0-9a-f]{64}")

    fun toolchain(context: Context): WorkerInput = inspect {
        val assets = context.assets
        val names = assets.list("gradle-worker") ?: return@inspect WorkerInput.UNKNOWN
        if ("toolchain.zip" !in names || "toolchain.sha256" !in names) return@inspect WorkerInput.MISSING
        val digest = assets.open("gradle-worker/toolchain.sha256").bufferedReader().use { reader ->
            buildString {
                while (length < 67) {
                    val char = reader.read()
                    if (char == -1) break
                    append(char.toChar())
                }
            }
        }
        if (digest.length > 66 || !sha256.matches(digest.trim())) return@inspect WorkerInput.INVALID
        // Full SHA-256 is checked during extraction, not on every Binder call.
        assets.open("gradle-worker/toolchain.zip").use { stream ->
            if (stream.read() != 0x50 || stream.read() != 0x4b || stream.read() != 3 || stream.read() != 4) {
                return@inspect WorkerInput.INVALID
            }
        }
        val native = context.applicationInfo.nativeLibraryDir ?: return@inspect WorkerInput.UNKNOWN
        for (tool in nativeTools) {
            val file = File(native, "libgradle_$tool.so")
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile || attributes.size() == 0L ||
                (tool != "sqlitejdbc" && !file.canExecute())) return@inspect WorkerInput.INVALID
        }
        WorkerInput.PRESENT
    }

    fun dependencies(file: File, hashes: List<String>? = null): DependencyEvidence {
        if (hashes != null) {
            require(hashes.size in 1..64 && hashes.all { sha256.matches(it) } && hashes.distinct().size == hashes.size) {
                "依赖检查需要 1 至 64 个不重复的 SHA-256"
            }
        }
        val remaining = hashes?.toMutableSet()
        val state = inspect {
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile || attributes.size() !in 1..OfflineCache.MAX_BYTES) {
                return@inspect WorkerInput.INVALID
            }
            OfflineCache.validate(file, verifyContents = false, remaining)
            WorkerInput.PRESENT
        }
        return DependencyEvidence(state, if (state == WorkerInput.PRESENT) remaining?.toList() else null)
    }

    internal inline fun inspect(block: () -> WorkerInput): WorkerInput = try {
        block()
    } catch (_: NoSuchFileException) {
        WorkerInput.MISSING
    } catch (_: ZipException) {
        WorkerInput.INVALID
    } catch (_: IllegalArgumentException) {
        WorkerInput.INVALID
    } catch (_: IOException) {
        WorkerInput.UNKNOWN
    } catch (_: SecurityException) {
        WorkerInput.UNKNOWN
    }
}

/** Gradle's modules-2 export. SHA-1 here is the cache key, not a trust decision. */
internal object OfflineCache {
    const val MAX_BYTES = 3L * 1024 * 1024 * 1024
    const val MAX_ENTRIES = 90_000
    private const val ARTIFACTS = "modules-2/files-2.1/"
    private const val METADATA = "modules-2/metadata-2.107/"
    private val contentKey = Regex("[0-9a-f]{1,40}")

    fun accepts(path: String) = path.startsWith(ARTIFACTS) || path.startsWith(METADATA)

    fun validate(file: File, verifyContents: Boolean, requested: MutableSet<String>? = null) {
        require(file.length() in 1..MAX_BYTES) { "离线依赖 ZIP 大小无效" }
        ZipFile(file).use { zip ->
            require(zip.size() in 1..MAX_ENTRIES) { "离线依赖 ZIP 条目数无效" }
            var remaining = MAX_BYTES
            var artifact = false
            var metadata = false
            val names = HashSet<String>()
            val digest = requested?.let { MessageDigest.getInstance("SHA-256") }
            var previous: String? = null
            for (entry in zip.entries()) {
                val name = entry.name
                require(accepts(name) && !entry.isDirectory && safeArchivePath(name) && names.add(name) &&
                    (entry.method == ZipEntry.STORED || entry.method == ZipEntry.DEFLATED) && entry.size in 0..remaining) {
                    "离线依赖 ZIP 条目无效或超过上限"
                }
                remaining -= entry.size
                if (name.startsWith(ARTIFACTS)) {
                    val parts = name.split('/')
                    require(parts.size == 7 && contentKey.matches(parts[5])) { "Gradle 缓存文件路径无效" }
                    if (entry.size > 0) artifact = true
                    if (digest != null && !requested.isNullOrEmpty()) {
                        // A POM alone counts as an occurrence, never as proof of full resolution.
                        val coordinate = parts[2] + ":" + parts[3] + ":" + parts[4]
                        if (coordinate != previous) {
                            requested.remove(digest.digest(coordinate.toByteArray(Charsets.UTF_8)).hex())
                            previous = coordinate
                        }
                    }
                }
                if (name == METADATA + "module-metadata.bin" && entry.size > 0) metadata = true
            }
            require(artifact && metadata) {
                "依赖 ZIP 应包含 Gradle " + GradleBuild.VERSION + " 的 modules-2/files-2.1 和 metadata-2.107"
            }
            if (verifyContents) verifyStreams(file, zip, names)
        }
    }

    private fun ByteArray.hex() = buildString {
        val digits = "0123456789abcdef"
        for (byte in this@hex) {
            append(digits[(byte.toInt() ushr 4) and 15])
            append(digits[byte.toInt() and 15])
        }
    }

    // Check the local entries that the worker will extract, not only the ZIP directory.
    private fun verifyStreams(file: File, zip: ZipFile, names: MutableSet<String>) {
        val buffer = ByteArray(64 * 1024)
        val digest = MessageDigest.getInstance("SHA-1")
        ZipInputStream(file.inputStream().buffered()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                val name = entry.name
                require(names.remove(name)) { "离线依赖 ZIP 文件目录不一致" }
                val expected = zip.getEntry(name)
                val artifact = name.startsWith(ARTIFACTS)
                var size = 0L
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    require(size <= expected.size) { "离线依赖文件超过声明大小" }
                    if (artifact) digest.update(buffer, 0, count)
                }
                require(size == expected.size && entry.crc == expected.crc) { "离线依赖 ZIP 校验失败" }
                if (artifact) {
                    require(digest.digest().hex() == name.substringBeforeLast('/').substringAfterLast('/').padStart(40, '0')) {
                        "Gradle 缓存文件内容与路径不符"
                    }
                }
            }
            require(names.isEmpty()) { "离线依赖 ZIP 文件不完整" }
        }
    }
}

internal fun safeArchivePath(name: String) = name.length in 1..1024 && name.split('/').all { part ->
    part.isNotEmpty() && part != "." && part != ".." && part.none { it == '\\' || it == ':' || it.isISOControl() }
}
