package dev.aah.lab.compiler

import java.io.File
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW

/** A fresh app-private directory. Only regular files and their parent directories are extracted. */
class ArchiveDirectory(directory: File) {
    private val root = directory.toPath().toRealPath()

    init {
        check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) && directory.list()?.isEmpty() == true) {
            "ZIP 解压目录必须为空"
        }
    }

    fun target(name: String): File {
        check(validPath(name)) { "ZIP 路径无效 " + name.take(120) }
        val path = root.resolve(name).normalize()
        if (!path.startsWith(root)) throw IllegalStateException("ZIP 路径越界 " + name.take(120))
        val file = path.toFile()
        check(file.canonicalFile == file) { "ZIP 路径包含链接 " + name.take(120) }
        Files.createDirectories(path.parent)
        return file
    }

    fun copy(name: String, source: InputStream, duplicate: () -> String): File {
        val file = target(name)
        val output = try {
            Files.newOutputStream(file.toPath(), CREATE_NEW)
        } catch (error: FileAlreadyExistsException) {
            throw IllegalStateException(duplicate(), error)
        }
        output.use { source.copyTo(it) }
        return file
    }

    companion object {
        fun validPath(name: String): Boolean =
            '\\' !in name && ':' !in name && '\u0000' !in name &&
                name.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }
}
