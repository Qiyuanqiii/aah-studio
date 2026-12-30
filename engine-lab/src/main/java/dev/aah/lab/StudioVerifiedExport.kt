package dev.aah.lab

import java.io.File
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.DELETE_ON_CLOSE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Render and verify the entire pinned history before asking a documents provider to truncate its file. */
internal suspend fun writeVerifiedConversation(
    cacheDirectory: File, render: suspend (Appendable) -> Unit, openDestination: () -> OutputStream,
) {
    val context = currentCoroutineContext()
    context.ensureActive()
    val path = Files.createTempFile(cacheDirectory.toPath(), "conversation-export-", ".tmp")
    try {
        FileChannel.open(path, READ, WRITE, DELETE_ON_CLOSE).use { snapshot ->
            // Finalize the UTF-8 encoder without closing the descriptor needed to read the snapshot back.
            val writing = object : WritableByteChannel by snapshot { override fun close() = Unit }
            Channels.newOutputStream(writing).bufferedWriter(Charsets.UTF_8).use { render(it) }
            snapshot.position(0)
            val input = Channels.newInputStream(snapshot)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            context.ensureActive()
            openDestination().use { target ->
                while (true) {
                    context.ensureActive()
                    val size = input.read(buffer)
                    if (size == -1) break
                    target.write(buffer, 0, size)
                }
            }
        }
    } finally {
        // Also removes the empty file if opening the delete-on-close descriptor failed.
        Files.deleteIfExists(path)
    }
}
