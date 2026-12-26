package dev.aah.lab

import android.content.ContentResolver
import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CancellationException

internal const val STUDIO_LOCAL_MEDIA_MAX_BYTES = 48L * 1024 * 1024

// Android's MPEG4Extractor probes top-level boxes beginning before byte 128.
private const val MP4_PROBE_LIMIT = 128
private const val MP4_MAX_BOX_HEADER = 16

internal enum class StudioLocalMediaKind(val mimeType: String, val isVideo: Boolean) {
    MP4_VIDEO("video/mp4", true),
    MP4_AUDIO("audio/mp4", false),
    WAV("audio/wav", false),
    MP3("audio/mpeg", false);

    internal val probeBytes get() = when (this) {
        MP4_VIDEO, MP4_AUDIO -> MP4_PROBE_LIMIT + MP4_MAX_BOX_HEADER
        WAV, MP3 -> 12
    }

    internal fun recognizes(data: ByteArray, fileBytes: Long): Boolean {
        fun token(start: Int, value: String) = data.size >= start + value.length &&
            value.indices.all { data[start + it] == value[it].code.toByte() }
        return when (this) {
            MP4_VIDEO, MP4_AUDIO -> recognizesMp4(data, fileBytes)
            WAV -> token(0, "RIFF") && token(8, "WAVE")
            MP3 -> token(0, "ID3") ||
                data.size >= 4 && data[0] == 0xff.toByte() && (data[1].toInt() and 0xe0) == 0xe0 &&
                (data[1].toInt() and 0x06) != 0
        }
    }

    companion object {
        fun fromPath(path: String): StudioLocalMediaKind? =
            when (path.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                "mp4", "m4v" -> MP4_VIDEO
                "m4a" -> MP4_AUDIO
                "wav" -> WAV
                "mp3" -> MP3
                else -> null
            }

        internal fun fromSelection(name: String, mimeType: String?): StudioLocalMediaKind? =
            fromPath(name) ?: when (mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)) {
                "video/mp4", "video/x-m4v" -> MP4_VIDEO
                "audio/mp4", "audio/x-m4a" -> MP4_AUDIO
                "audio/wav", "audio/wave", "audio/x-wav" -> WAV
                "audio/mpeg", "audio/mp3" -> MP3
                else -> null
            }
    }
}

// Only skip explicit, bounded top-level padding. Do not scan payloads for magic
// strings or try to validate codecs; the platform decoder remains authoritative.
private fun recognizesMp4(prefix: ByteArray, fileBytes: Long): Boolean {
    val data = ByteBuffer.wrap(prefix) // ISO BMFF sizes and box types are big endian.
    var offset = 0
    while (offset < MP4_PROBE_LIMIT && offset + 8 <= data.limit()) {
        val shortSize = data.getInt(offset).toLong() and 0xffff_ffffL
        val headerSize = if (shortSize == 1L) 16 else 8
        if (offset + headerSize > data.limit()) return false
        val remaining = fileBytes - offset
        val size = when (shortSize) {
            0L -> remaining // This box extends to EOF.
            1L -> data.getLong(offset + 8)
            else -> shortSize
        }
        if (size < headerSize || size > remaining) return false
        when (data.getInt(offset + 4)) {
            0x66747970 -> { // ftyp: major brand, minor version, zero or more brands.
                val payload = size - headerSize
                return payload >= 8 && payload % 4 == 0L
            }
            0x66726565 -> { // free
                if (size >= MP4_PROBE_LIMIT - offset) return false
                offset += size.toInt()
            }
            else -> return false
        }
    }
    return false
}

internal fun String.isStudioMediaPreview() = StudioLocalMediaKind.fromPath(this) != null

internal class StudioLocalMediaException(message: String) : IOException(message)

/** A bounded, transient local source. No URI or pathname is given to the platform decoder. */
internal class StudioLocalMedia private constructor(
    val displayName: String,
    val byteCount: Long,
    val kind: StudioLocalMediaKind,
    private val input: FileInputStream,
    private val remainingSnapshot: File?,
) : Closeable {
    private var closed = false

    @Synchronized
    fun setDataSource(player: MediaPlayer) {
        if (closed) throw StudioLocalMediaException("本地媒体预览已关闭，请重新打开")
        // Android duplicates the descriptor; the exact bounded span is used on every prepare.
        player.setDataSource(input.fd, 0L, byteCount)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            input.close()
        } finally {
            remainingSnapshot?.delete()
        }
    }

    companion object {
        fun openSelected(context: Context, source: Uri): StudioLocalMedia = localMediaOperation {
            if (source.scheme != ContentResolver.SCHEME_CONTENT) {
                throw StudioLocalMediaException("请用系统文件选择器打开本地音视频")
            }
            val resolver = context.contentResolver
            val name = SelectedDocument.displayName(resolver, source)
            val kind = StudioLocalMediaKind.fromSelection(name, resolver.getType(source)) ?: throw unsupportedLocalMedia()
            snapshot(name, kind, context.cacheDir) { output ->
                val input = resolver.openInputStream(source) ?: throw StudioLocalMediaException("无法打开所选媒体")
                input.use { it.copyLocalMediaTo(output) }
            }
        }

        // The callback must resolve and copy the file the user explicitly selected in the
        // retained project grant. Here the final writer is capped even if that caller errs.
        internal fun openProjectSnapshot(path: String, cache: File, copy: (OutputStream) -> Long): StudioLocalMedia =
            localMediaOperation {
                val kind = StudioLocalMediaKind.fromPath(path) ?: throw unsupportedLocalMedia()
                snapshot(path.substringAfterLast('/'), kind, cache, copy)
            }

        internal fun openSnapshot(name: String, kind: StudioLocalMediaKind, input: InputStream, cache: File): StudioLocalMedia =
            localMediaOperation { snapshot(name, kind, cache) { input.copyLocalMediaTo(it) } }

        private fun snapshot(
            name: String, kind: StudioLocalMediaKind, cache: File, copy: (OutputStream) -> Long,
        ): StudioLocalMedia {
            val temp = File.createTempFile("local-media-preview-", ".media", cache)
            var acquired: FileInputStream? = null
            try {
                val bytes = temp.outputStream().use { copy(LocalMediaSnapshotOutput(it)) }
                mediaCancellation()
                if (bytes !in 1..STUDIO_LOCAL_MEDIA_MAX_BYTES || temp.length() != bytes)
                    throw StudioLocalMediaException("无法读取媒体，文件不能为空或超过 48 MiB")
                val source = FileInputStream(temp)
                acquired = source
                val header = ByteArray(minOf(kind.probeBytes.toLong(), bytes).toInt())
                var read = 0
                while (read < header.size) {
                    mediaCancellation()
                    val count = source.read(header, read, header.size - read)
                    if (count <= 0) throw unsupportedLocalMedia()
                    read += count
                }
                if (!kind.recognizes(header, bytes)) throw unsupportedLocalMedia()
                mediaCancellation()
                val remaining = temp.takeUnless(File::delete)
                val safeName = name.substringAfterLast('/').substringAfterLast('\\')
                    .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                    .take(160).dropLastWhile(Character::isHighSurrogate).ifBlank { "本地媒体" }
                return StudioLocalMedia(safeName, bytes, kind, source, remaining)
            } catch (failure: Throwable) {
                runCatching { acquired?.close() }
                runCatching { temp.delete() }
                throw failure
            }
        }
    }
}

private class LocalMediaSnapshotOutput(output: OutputStream) : FilterOutputStream(output) {
    private var written = 0L

    private fun admit(count: Int) {
        mediaCancellation()
        if (count < 0 || count > STUDIO_LOCAL_MEDIA_MAX_BYTES - written)
            throw StudioLocalMediaException("媒体文件不能超过 48 MiB")
        written += count
    }

    override fun write(value: Int) {
        admit(1)
        out.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        admit(length)
        out.write(bytes, offset, length)
    }
}

private fun InputStream.copyLocalMediaTo(output: OutputStream): Long {
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        mediaCancellation()
        val count = read(buffer, 0, minOf(buffer.size.toLong(), STUDIO_LOCAL_MEDIA_MAX_BYTES - total + 1).toInt())
        if (count == -1) return total
        if (count <= 0 || count > STUDIO_LOCAL_MEDIA_MAX_BYTES - total)
            throw StudioLocalMediaException("媒体文件不能超过 48 MiB，或所选文件无法读取")
        output.write(buffer, 0, count)
        total += count
    }
}

private fun unsupportedLocalMedia() = StudioLocalMediaException("仅支持可识别的 MP4、M4A、WAV 或 MP3 本地文件")

private fun mediaCancellation() {
    if (Thread.currentThread().isInterrupted) throw CancellationException("已取消本地媒体预览")
}

private inline fun <T> localMediaOperation(block: () -> T): T {
    mediaCancellation()
    return try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: InterruptedException) {
        throw CancellationException("已取消本地媒体预览")
    } catch (known: StudioLocalMediaException) {
        throw known
    } catch (_: SecurityException) {
        throw StudioLocalMediaException("媒体授权已失效，请重新选择")
    } catch (_: ProjectAccessException) {
        throw StudioLocalMediaException("无法打开当前工程中的媒体，请检查文件与授权")
    } catch (_: IOException) {
        mediaCancellation()
        throw StudioLocalMediaException("无法读取所选媒体，请检查文件是否已移动或存储空间是否充足")
    }
}
