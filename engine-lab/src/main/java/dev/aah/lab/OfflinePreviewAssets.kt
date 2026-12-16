package dev.aah.lab

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.UUID

internal const val MAX_OFFLINE_PREVIEW_ASSET_ENTRIES = 24
internal const val MAX_OFFLINE_PREVIEW_ASSET_BYTES = 8 * 1024 * 1024
private const val MAX_PREVIEW_ASSET_PATH_BYTES = 1024
private const val MAX_RASTER_BYTES = 3 * 1024 * 1024

internal enum class OfflinePreviewAssetKind(val mime: String, val maxBytes: Int, val encoding: String? = null) {
    CSS("text/css", 256 * 1024, "UTF-8"),
    PNG("image/png", MAX_RASTER_BYTES),
    JPEG("image/jpeg", MAX_RASTER_BYTES),
    GIF("image/gif", MAX_RASTER_BYTES),
    WEBP("image/webp", MAX_RASTER_BYTES),
    SVG("image/svg+xml", MAX_OFFLINE_PREVIEW_BYTES, "UTF-8");

    /** Pin the rendered type to the approved extension and an appropriate byte format. */
    fun accepts(bytes: ByteArray): Boolean {
        if (bytes.size !in 1..maxBytes) return false
        return when (this) {
            CSS -> utf8(bytes)?.none { it.isISOControl() && it !in "\t\n\r\u000c" } == true
            PNG -> bytes.hasPrefix(0, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
            JPEG -> bytes.hasPrefix(0, 0xff, 0xd8, 0xff)
            GIF -> bytes.hasAscii(0, "GIF87a") || bytes.hasAscii(0, "GIF89a")
            WEBP -> bytes.hasAscii(0, "RIFF") && bytes.hasAscii(8, "WEBP")
            SVG -> utf8(bytes)?.let { source ->
                try { checkSvgDocument(source); true } catch (_: Exception) { false }
            } == true
        }
    }

    companion object {
        fun fromPath(path: String): OfflinePreviewAssetKind? = when (path.substringAfterLast('.', "").lowercase()) {
            "css" -> CSS
            "png" -> PNG
            "jpg", "jpeg" -> JPEG
            "gif" -> GIF
            "webp" -> WEBP
            "svg" -> SVG
            else -> null
        }
    }
}

internal class OfflinePreviewAsset(
    val kind: OfflinePreviewAssetKind,
    private val bytes: ByteArray,
) {
    val size: Int get() = bytes.size
    fun open(): InputStream = ByteArrayInputStream(bytes)
}

/** A read-only set of approved bytes. Its resolver cannot open a path, network connection or ZIP. */
internal class OfflinePreviewAssets private constructor(private val files: Map<String, OfflinePreviewAsset>) {
    val count: Int get() = files.size
    internal fun asset(path: String): OfflinePreviewAsset? = files[path]

    internal class Builder {
        private val files = linkedMapOf<String, OfflinePreviewAsset>()
        private var totalBytes = 0
        val count: Int get() = files.size
        val remainingBytes: Int get() = MAX_OFFLINE_PREVIEW_ASSET_BYTES - totalBytes

        fun accepts(relativePath: String, declaredSize: Long? = null): Boolean {
            if (!validPreviewAssetPath(relativePath) || relativePath in files || count >= MAX_OFFLINE_PREVIEW_ASSET_ENTRIES ||
                remainingBytes == 0) return false
            val kind = OfflinePreviewAssetKind.fromPath(relativePath) ?: return false
            val max = minOf(kind.maxBytes, remainingBytes).toLong()
            return declaredSize == null || declaredSize in 1L..max
        }

        fun add(relativePath: String, bytes: ByteArray): Boolean {
            if (!accepts(relativePath, bytes.size.toLong())) return false
            val kind = requireNotNull(OfflinePreviewAssetKind.fromPath(relativePath))
            // Preserve the exact validated bytes, independent of later edits or caller mutations.
            val frozen = bytes.copyOf()
            if (!kind.accepts(frozen)) return false
            files[relativePath] = OfflinePreviewAsset(kind, frozen)
            totalBytes += frozen.size
            return true
        }

        fun build(): OfflinePreviewAssets = if (files.isEmpty()) Empty else OfflinePreviewAssets(files.toMap())
    }

    companion object {
        val Empty = OfflinePreviewAssets(emptyMap())
    }
}

/** One origin per view. URL lookup returns an exact immutable entry, never a filesystem path. */
internal class OfflinePreviewOrigin(private val assets: OfflinePreviewAssets) {
    private val host = "${UUID.randomUUID()}.aah-preview.invalid"
    val origin = "https://$host"
    val documentUrl = "$origin${PREVIEW_MOUNT}index.html"
    val servesAssets: Boolean get() = assets.count > 0

    fun approvedStylesheet(value: String?): String? {
        val href = value?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_PREVIEW_ASSET_URL_LENGTH &&
            !it.startsWith('/') && it.none { ch -> ch.isISOControl() } } ?: return null
        val relative = parseAssetUri(href.replace(" ", "%20")) ?: return null
        if (relative.isAbsolute || relative.rawAuthority != null || relative.rawPath.isNullOrEmpty()) return null
        val target = URI.create(documentUrl).resolve(relative).normalize().toASCIIString()
        return target.takeIf { open(it, "GET", false)?.kind == OfflinePreviewAssetKind.CSS }
    }

    fun open(url: String, method: String, mainFrame: Boolean): OfflinePreviewAsset? {
        if (mainFrame || method != "GET" || !servesAssets || url.length > MAX_PREVIEW_ASSET_URL_LENGTH) return null
        val uri = parseAssetUri(url) ?: return null
        if (uri.scheme != "https" || uri.rawAuthority != host || uri.rawFragment != null) return null
        val rawPath = uri.rawPath?.takeIf { it.startsWith(PREVIEW_MOUNT) }?.removePrefix(PREVIEW_MOUNT) ?: return null
        // Resolve each URL segment once. In particular, an escaped delimiter cannot install a
        // different hierarchy after the map key has been verified. Cache-busting queries may
        // accompany a known frozen asset, but do not participate in its identity.
        val parts = rawPath.split('/').map { decodeAssetSegment(it) ?: return null }
        val relative = parts.joinToString("/")
        return if (validPreviewAssetPath(relative)) assets.asset(relative) else null
    }

    companion object {
        private const val PREVIEW_MOUNT = "/_preview/"
        private const val MAX_PREVIEW_ASSET_URL_LENGTH = 4 * MAX_PREVIEW_ASSET_PATH_BYTES + 512
    }
}

private fun validAssetSegment(value: String): Boolean =
    value.length in 1..255 && value != "." && value != ".." &&
        value.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

private fun validPreviewAssetPath(path: String): Boolean =
    path.length in 1..MAX_PREVIEW_ASSET_PATH_BYTES && path.split('/').all(::validAssetSegment) &&
        path.toByteArray(Charsets.UTF_8).size <= MAX_PREVIEW_ASSET_PATH_BYTES &&
        ProjectRepositoryContext.allowsFile(path)

private fun decodeAssetSegment(raw: String): String? {
    val bytes = raw.toByteArray(Charsets.UTF_8)
    val decoded = ByteArray(bytes.size)
    var i = 0
    var n = 0
    while (i < bytes.size) {
        val first = bytes[i++]
        decoded[n++] = when {
            first != '%'.code.toByte() -> first
            i + 1 >= bytes.size -> return null
            else -> {
                val hi = bytes[i++].toInt().toChar().digitToIntOrNull(16) ?: return null
                val lo = bytes[i++].toInt().toChar().digitToIntOrNull(16) ?: return null
                (hi * 16 + lo).toByte()
            }
        }
    }
    return utf8(decoded, n)?.takeIf(::validAssetSegment)
}

private fun utf8(bytes: ByteArray, length: Int = bytes.size): String? = try {
    Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, length)).toString()
} catch (_: CharacterCodingException) {
    null
}

private fun ByteArray.hasPrefix(offset: Int, vararg expected: Int): Boolean =
    size >= offset + expected.size && expected.indices.all { this[offset + it] == expected[it].toByte() }

private fun ByteArray.hasAscii(offset: Int, expected: String): Boolean =
    size >= offset + expected.length && expected.indices.all { this[offset + it] == expected[it].code.toByte() }

private fun parseAssetUri(value: String): URI? = try {
    URI.create(value)
} catch (_: IllegalArgumentException) {
    null
}
