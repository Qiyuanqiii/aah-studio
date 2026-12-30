package dev.aah.lab

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayInputStream
import java.io.Closeable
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
        this(contentAssets(resolver, uri), report)

    internal constructor(openAsset: () -> DocumentAsset, report: (String) -> Unit) :
        this(ContentDocument(openAsset).reader, report)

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
                layout = { DocumentLayout(bytes.size.toLong()) },
            ), report)
        }

        // Preserve the old stable fallback for non-UI consumers. Presentation can ask
        // whether the provider actually supplied a name instead of guessing from its text.
        fun displayName(resolver: ContentResolver, uri: Uri): String =
            displayNameOrNull(resolver, uri) ?: "已选文件"

        fun displayNameOrNull(resolver: ContentResolver, uri: Uri): String? =
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }?.takeIf { it.isNotBlank() }
    }
}

/** A single SAF asset. Closing its stream releases the descriptor. */
internal interface DocumentAsset : Closeable {
    val layout: DocumentLayout
    fun openStream(): InputStream
}

private fun contentAssets(resolver: ContentResolver, uri: Uri): () -> DocumentAsset {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    return {
        val asset = resolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("无法打开所选文件")
        object : DocumentAsset {
            // Use the declared asset length, not the enclosing file's size (SAF may return a slice).
            override val layout get() = DocumentLayout(asset.length.takeIf { it >= 0 },
                seekable = asset.parcelFileDescriptor.statSize >= 0)
            override fun openStream(): InputStream = asset.createInputStream()
            override fun close() = asset.close()
        }
    }
}

private class ContentDocument(private val openAsset: () -> DocumentAsset) {
    val reader = DocumentTextReader(
        openAt = ::openAt,
        layout = { openAsset().use { it.layout } },
    )

    private fun openAt(offset: Long): InputStream {
        val asset = openAsset()
        val input = try {
            // The provider may change descriptors between the layout query and opening the body.
            // Never silently turn a random-access probe into a full sequential transfer.
            if (offset > 0 && !asset.layout.seekable) {
                throw DocumentReadException("文件提供方的读取方式已变化，请重新读取")
            }
            asset.openStream()
        } catch (error: Throwable) {
            asset.close()
            throw error
        }
        try {
            // Use the range-aware asset stream rather than seeking the underlying enclosing file.
            var remaining = offset
            var fallback: ByteArray? = null
            while (remaining > 0) {
                if (Thread.currentThread().isInterrupted) throw CancellationException("文档读取已取消")
                val skipped = input.skip(remaining)
                if (skipped > 0) {
                    remaining -= skipped
                } else if (remaining <= 16 * 1024) {
                    // A short/zero skip is legal. Preserve small reads without allocating on the
                    // normal seek path; all linear fallback together costs at most 16 KiB.
                    val buffer = fallback ?: ByteArray(remaining.toInt()).also { fallback = it }
                    val count = input.read(buffer, 0, remaining.toInt())
                    if (count < 0) break
                    if (count > 0) remaining -= count else {
                        if (input.read() < 0) break
                        remaining--
                    }
                } else {
                    if (input.read() < 0) break // EOF, not a seek failure.
                    throw DocumentReadException("文件提供方无法定位到指定位置，请重新读取")
                }
            }
            return input
        } catch (error: Throwable) {
            input.close()
            throw error
        }
    }
}
