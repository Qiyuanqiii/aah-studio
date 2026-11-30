package dev.aah.lab

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

internal class DocumentReadException(message: String) : IOException(message)

/** A task reads only the document selected explicitly in the UI. */
internal class SelectedDocument private constructor(
    private val reader: DocumentTextReader,
    private val report: (String) -> Unit,
) : SampleTools {
    constructor(resolver: ContentResolver, uri: Uri, report: (String) -> Unit) :
        this(ContentDocument(resolver, uri).reader, report)

    var hasReadContent = false
        private set

    override fun readDocument(page: Int): String = access(if (page == -1) "读取末尾" else "读取第 ${page} 页") {
        reader.readPage(page)
    }

    override fun findDocumentText(query: String): String = access("搜索所选文件") { reader.findText(query) }

    private inline fun access(action: String, read: () -> String): String {
        val result = try {
            read()
        } catch (error: DocumentReadException) {
            throw error
        } catch (_: SecurityException) {
            throw DocumentReadException("文件读取授权已失效，请重新选择文件")
        } catch (_: IOException) {
            throw DocumentReadException("无法读取所选文件，请检查文件是否仍然可用")
        }
        hasReadContent = true
        report("$action · " + result.substringBefore('\n'))
        return result
    }

    companion object {
        fun fromText(text: String, report: (String) -> Unit): SelectedDocument {
            val bytes = text.toByteArray(Charsets.UTF_8)
            return SelectedDocument(DocumentTextReader(
                openAt = { offset ->
                    val start = offset.coerceAtMost(bytes.size.toLong()).toInt()
                    ByteArrayInputStream(bytes, start, bytes.size - start)
                },
                sizeHint = { bytes.size.toLong() },
            ), report)
        }

        fun displayName(resolver: ContentResolver, uri: Uri): String {
            return resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }?.takeIf { it.isNotBlank() } ?: "已选文件"
        }
    }
}

private class ContentDocument(private val resolver: ContentResolver, private val uri: Uri) {
    init {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    }

    val reader = DocumentTextReader(
        openAt = ::openAt,
        sizeHint = { openAsset().use { it.length.takeIf { size -> size >= 0 } } },
    )

    private fun openAsset(): AssetFileDescriptor =
        resolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("无法打开所选文件")

    private fun openAt(offset: Long): InputStream {
        val asset = openAsset()
        try {
            val input = asset.createInputStream()
            if (offset == 0L) return input
            // Regular files support seek. A provider can instead return a pipe or a slice of a larger file.
            // Use the asset stream's skip for regular files so its declared range is respected.
            val seekable = asset.parcelFileDescriptor.statSize >= 0
            var remaining = offset
            val buffer = ByteArray(16 * 1024)
            while (remaining > 0) {
                if (Thread.currentThread().isInterrupted) throw CancellationException("文档读取已取消")
                val skipped = if (seekable) input.skip(remaining) else 0L
                if (skipped > 0) {
                    remaining -= skipped
                } else {
                    val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (count < 0) break
                    remaining -= count
                }
            }
            return input
        } catch (error: Throwable) {
            asset.close()
            throw error
        }
    }
}

