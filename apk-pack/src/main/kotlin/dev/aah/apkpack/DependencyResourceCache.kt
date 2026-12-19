package dev.aah.apkpack

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.ConcurrentHashMap

/** One image of the bundled SDK. A build's own resources and merged outputs never enter it. */
internal class DependencyResourceCache(
    private val root: File,
    private val maxBytes: Long = 128L * 1024 * 1024,
) {
    private data class Image(val directory: File, val hit: Boolean)

    suspend fun <T> use(
        working: File,
        key: () -> String?,
        build: suspend (File) -> Unit,
        consume: suspend (File, Boolean) -> T,
    ): T {
        val stage = Files.createTempDirectory(working.toPath(), "dependencies-").toFile()
        try {
            val image = publication.withLock {
                val selected = acquire(stage, key, build)
                if (selected.directory != stage) readers.merge(selected.directory, 1) { count, n -> count + n }
                selected
            }
            try {
                currentCoroutineContext().ensureActive()
                return consume(image.directory, image.hit)
            } finally {
                readers.computeIfPresent(image.directory) { _, count -> if (count == 1) null else count - 1 }
            }
        } finally {
            if (stage.exists()) discard(stage)
        }
    }

    private suspend fun acquire(stage: File, key: () -> String?, build: suspend (File) -> Unit): Image {
        val id = runInterruptible { key() }
        require(id == null || keyPattern.matches(id))
        val candidates = if (id != null && !Files.isSymbolicLink(root.toPath()) &&
            (root.isDirectory || root.mkdirs())) {
            root.listFiles { file -> imageName.matches(file.name) }
        } else null
        if (id != null && candidates != null) {
            for (entry in candidates) {
                if (entry.name.startsWith("$id-") &&
                    runInterruptible { digest(entry, id) } == entry.name.substringAfter('-')) {
                    return Image(entry, true)
                }
            }
        }

        build(stage)
        currentCoroutineContext().ensureActive()
        val local = Image(stage, false)
        // An upgrade must not remove a file still used by a merger or linker.
        if (id == null || candidates == null || candidates.any { readers.containsKey(it) }) return local
        val checksum = runInterruptible {
            check(key() == id) { "内置资源依赖在构建期间发生变化" }
            digest(stage, id)
        } ?: return local
        currentCoroutineContext().ensureActive()
        if (!candidates.all(::discard)) return local
        currentCoroutineContext().ensureActive()
        val destination = File(root, "$id-$checksum")
        return try {
            Files.move(stage.toPath(), destination.toPath(), ATOMIC_MOVE)
            Image(destination, false)
        } catch (_: IOException) {
            // A cache on another volume does not prevent an uncached build.
            local
        }
    }

    /** Hash the complete tree, including file names, so missing, extra and renamed files all invalidate it. */
    private fun digest(directory: File, id: String): String? {
        val base = directory.toPath()
        if (!Files.isDirectory(base, NOFOLLOW_LINKS)) return null
        return try {
            val entries = Files.walk(base).use { stream ->
                stream.iterator().asSequence().drop(1).take(MAX_ENTRIES + 1).toList()
            }
            if (entries.isEmpty() || entries.size > MAX_ENTRIES) return null
            val digest = ResourceDigest()
            digest.add(id)
            var bytes = 0L
            for (path in entries.sorted()) {
                val name = base.relativize(path).toFile().invariantSeparatorsPath
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    digest.add("$name/")
                    continue
                }
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
                val file = path.toFile()
                bytes += file.length()
                if (bytes > maxBytes || (file.canWrite() && !file.setReadOnly())) return null
                digest.add(name)
                digest.addFile(file)
            }
            digest.finish()
        } catch (_: IOException) {
            null
        } catch (_: UncheckedIOException) {
            null
        }
    }

    private fun discard(file: File): Boolean {
        if (Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) {
            val children = file.listFiles() ?: return false
            if (!children.all(::discard)) return false
        }
        // Windows requires the read-only flag to be cleared before deleting a file.
        return file.delete() || (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.setWritable(true) && file.delete())
    }

    private companion object {
        const val MAX_ENTRIES = 4096
        val keyPattern = Regex("[a-f0-9]{64}")
        val imageName = Regex("$keyPattern-$keyPattern")
        val publication = Mutex()
        val readers = ConcurrentHashMap<File, Int>()
    }
}
