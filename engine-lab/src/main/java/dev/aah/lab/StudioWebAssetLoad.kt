package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.CancellationException

internal data class StudioWebAssetLoad(
    val assets: OfflinePreviewAssets = OfflinePreviewAssets.Empty,
    val incomplete: Boolean = false,
)

private const val MAX_REFERENCE_CHARS = 512
private const val MAX_REFERENCES = 3 * MAX_OFFLINE_PREVIEW_ASSET_ENTRIES
private val encodedSeparator = Regex("(?i)%2f|%5c")
private val cssResource = Regex(
    """(?i)\burl\(\s*(?:"([^"\\\r\n\f]{1,512})"|'([^'\\\r\n\f]{1,512})'|([^()\s'"]{1,512}))\s*\)|@import\s+(?:"([^"\\\r\n\f]{1,512})"|'([^'\\\r\n\f]{1,512})')""",
)
private val htmlAttributes = Regex("""([^\s/"'<>\x60=]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>\x60]+)))?""")

// HTML attributes have already consumed these references when the browser resolves the URL.
// Match only references to U+0026 and only once; CSS files and <style> raw text use literal '&'.
// Without a semicolon, named references cannot precede an ASCII alphanumeric or '=' in an
// attribute; numeric references consume all consecutive digits in their respective base.
private val htmlAmpersand = Regex("""&(?:amp|AMP)(?:;|(?![A-Za-z0-9=]))|&#(?:0*38(?![0-9])|[xX]0*26(?![0-9A-Fa-f]));?""")

internal fun decodePreviewAttributeAmpersands(value: String): String =
    if ('&' in value) htmlAmpersand.replace(value, "&") else value

/** Both collection and rewriting must agree on which authored links are active stylesheets. */
internal fun Map<String, String>.isPreviewStylesheetLink(): Boolean {
    val rel = this["rel"] ?: return false
    // Do not interpret character references in a relation keyword or activate an alternate sheet.
    if ("disabled" in this || '&' in rel || get("media").orEmpty().length > 256) return false
    val type = this["type"].orEmpty()
    if (type.isNotEmpty() && !type.substringBefore(';').trim(' ', '\t', '\n', '\r').equals("text/css", ignoreCase = true)) return false
    val tokens = rel.split(' ', '\t', '\n', '\r', '\u000c')
    fun has(keyword: String) = tokens.any { token ->
        token.all { it.code < 128 } && token.equals(keyword, ignoreCase = true)
    }
    return has("stylesheet") && !has("alternate")
}

/** Collect only references actually present in supported HTML/CSS syntax. No directory scan. */
internal fun loadStudioWebAssets(
    path: String,
    html: String,
    read: (projectRelativePath: String, limit: Int) -> ByteArray?,
): StudioWebAssetLoad {
    if (OfflinePreviewKind.fromPath(path) != OfflinePreviewKind.HTML ||
        html.length > MAX_OFFLINE_PREVIEW_BYTES || html.toByteArray().size > MAX_OFFLINE_PREVIEW_BYTES
    ) return StudioWebAssetLoad()

    val parent = path.substringBeforeLast('/', "")
    val builder = OfflinePreviewAssets.Builder()
    val seen = mutableSetOf<String>()
    val references = ArrayDeque<String>()
    var incomplete = false
    fun add(reference: String, owner: String = "", requiredKind: OfflinePreviewAssetKind? = null) {
        val relative = localPreviewReference(reference, owner) ?: return
        val kind = OfflinePreviewAssetKind.fromPath(relative) ?: return
        if ((requiredKind != null && kind != requiredKind) || relative in seen) return
        if (seen.size >= MAX_REFERENCES) {
            incomplete = true
            return
        }
        seen.add(relative)
        references.add(relative)
    }

    htmlResources(html, stylesheet = { add(it, requiredKind = OfflinePreviewAssetKind.CSS) }) { add(it) }
    while (references.isNotEmpty()) {
        checkAssetInterrupt()
        val relative = references.removeFirst()
        val kind = OfflinePreviewAssetKind.fromPath(relative) ?: continue
        if (!builder.accepts(relative) || builder.remainingBytes == 0) {
            incomplete = true
            continue
        }
        val limit = minOf(kind.maxBytes, builder.remainingBytes)
        val projectRelative = if (parent.isEmpty()) relative else "$parent/$relative"
        if (!ProjectRepositoryContext.allowsFile(projectRelative)) {
            incomplete = true
            continue
        }
        val bytes = read(projectRelative, limit)
        if (bytes == null || !builder.add(relative, bytes)) {
            incomplete = true
            continue
        }
        if (kind.mime.substringBefore(';') == "text/css") {
            val css = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
            catch (_: CharacterCodingException) { incomplete = true; continue }
            // Only a standalone sheet has a UTF-8 signature. Keep its stored bytes intact.
            cssResources(css.removePrefix("\uFEFF")) { nested -> add(nested, relative) }
        }
    }
    return StudioWebAssetLoad(builder.build(), incomplete)
}

private fun localPreviewReference(raw: String, owner: String): String? {
    val reference = raw.trim()
    if (reference.length !in 1..MAX_REFERENCE_CHARS || reference.take(1) in setOf("/", "#") ||
        reference.any { it == '\\' || it.isISOControl() }
    ) return null
    val uri = try { URI(reference.replace(" ", "%20")) } catch (_: URISyntaxException) { return null }
    if (uri.isOpaque || uri.isAbsolute || uri.rawAuthority != null) return null
    val encoded = uri.rawPath?.takeIf { it.isNotEmpty() } ?: return null
    // Do not normalize escaped separators into a different path. The renderer uses the same
    // once-decoded keys; percent signs in decoded filenames are intentionally not supported.
    if (encodedSeparator.containsMatchIn(encoded)) return null
    val decoded = uri.path ?: return null
    if (decoded.any { it in "\\:%" || it.isISOControl() || it == '\uFFFD' }) return null
    val directory = owner.substringBeforeLast('/', "")
    val base = ArrayDeque(directory.split('/').filter { it.isNotEmpty() })
    for (part in decoded.split('/')) when (part) {
        "" -> return null
        "." -> Unit
        // CSS in a child folder can use a sibling under the opened HTML directory.
        // Nothing can move above that single preview root.
        ".." -> if (base.removeLastOrNull() == null) return null
        else -> base.addLast(part)
    }
    return base.joinToString("/").takeIf { it.isNotEmpty() }
}

private fun htmlResources(html: String, stylesheet: (String) -> Unit, consume: (String) -> Unit) {
    fun assetAttribute(raw: String?, emit: (String) -> Unit = consume) {
        if (raw != null) emit(decodePreviewAttributeAmpersands(raw))
    }
    var cursor = 0
    while (cursor < html.length) {
        checkAssetInterrupt()
        val start = html.indexOf('<', cursor)
        if (start == -1) return
        if (html.startsWith("<!--", start)) {
            val end = html.indexOf("-->", start + 4)
            if (end == -1) return
            cursor = end + 3
            continue
        }
        var nameEnd = start + 1
        while (nameEnd < html.length && (html[nameEnd].isLetterOrDigit() || html[nameEnd] in "-:")) nameEnd++
        if (nameEnd == start + 1) {
            cursor = start + 1
            continue
        }
        val tag = html.substring(start + 1, nameEnd).lowercase()
        val end = htmlTagEnd(html, nameEnd)
        if (end == -1) return
        if (end == nameEnd || html[nameEnd] in " \t\r\n\u000c/") {
            val attrs = if (end - nameEnd <= 8192) buildMap {
                htmlAttributes.findAll(html.substring(nameEnd, end)).forEach {
                    // The HTML parser keeps the first duplicate attribute.
                    val key = it.groupValues[1].lowercase()
                    if (key !in this) put(key, it.groups[2]?.value ?: it.groups[3]?.value ?: it.groups[4]?.value.orEmpty())
                }
            } else emptyMap()
            when (tag) {
                "link" -> if (attrs.isPreviewStylesheetLink()) assetAttribute(attrs["href"], stylesheet)
                "img" -> assetAttribute(attrs["src"])
                "image" -> assetAttribute(attrs["href"] ?: attrs["xlink:href"])
            }
            attrs["style"]?.let { cssResources(decodeStyleAttribute(it), consume) }
            if (tag in setOf("style", "script", "template", "textarea", "xmp", "title")) {
                val stop = html.indexOf("</$tag", end + 1, ignoreCase = true)
                if (stop == -1) return
                if (tag == "style") cssResources(html.substring(end + 1, stop), consume)
                cursor = stop + 2
                continue
            }
        }
        cursor = end + 1
    }
}

// In a style attribute HTML resolves references before CSS tokenization. Match supported
// ampersands and CSS string delimiters together: "&amp;quot;" must remain literal "&quot;".
private val inlineStyleReferences = Regex(
    """(&(?:quot|QUOT)(?:;|(?![A-Za-z0-9=]))|&#(?:0*34(?![0-9])|[xX]0*22(?![0-9A-Fa-f]));?)""" +
        """|(&apos;|&#(?:0*39(?![0-9])|[xX]0*27(?![0-9A-Fa-f]));?)|""" + htmlAmpersand.pattern,
)

private fun decodeStyleAttribute(value: String): String = if ('&' !in value) value else
    inlineStyleReferences.replace(value) { match ->
        when {
            match.groups[1] != null -> "\""
            match.groups[2] != null -> "'"
            else -> "&"
        }
    }

private fun htmlTagEnd(text: String, start: Int): Int {
    var quote = '\u0000'
    for (i in start until text.length) {
        val char = text[i]
        if (quote != '\u0000') {
            if (char == quote) quote = '\u0000'
        } else if (char == '"' || char == '\'') quote = char
        else if (char == '>') return i
    }
    return -1
}

private fun cssResources(css: String, consume: (String) -> Unit) {
    // A comment opener and a resource function are ordinary characters inside CSS strings
    // (for example generated content). Only inspect references at normal token boundaries.
    var cursor = 0
    while (cursor < css.length) {
        checkAssetInterrupt()
        val c = css[cursor]
        if (c == '/' && css.getOrNull(cursor + 1) == '*') {
            val end = css.indexOf("*/", cursor + 2)
            if (end < 0) return
            cursor = end + 2
        } else if (c == '"' || c == '\'') {
            cursor = skipCssString(css, cursor)
        } else {
            val match = if ((c == 'u' || c == 'U' || c == '@') &&
                (cursor == 0 || !isCssNameChar(css[cursor - 1]) && css[cursor - 1] !in "#@")
            ) cssResource.matchAt(css, cursor) else null
            if (match != null) {
                match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }?.let(consume)
                cursor = match.range.last + 1
            } else {
                cursor += if (c == '\\' && cursor + 1 < css.length) 2 else 1
            }
        }
    }
}

private fun isCssNameChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
    c == '-' || c == '_' || c.code >= 0x80

private fun skipCssString(css: String, start: Int): Int {
    val quote = css[start]
    var cursor = start + 1
    while (cursor < css.length) {
        when (css[cursor++]) {
            quote, '\n', '\r', '\u000c' -> return cursor
            '\\' -> if (cursor < css.length) {
                val escaped = css[cursor++]
                if (escaped == '\r' && css.getOrNull(cursor) == '\n') cursor++
            }
        }
    }
    return cursor
}

internal fun InputStream.readStudioWebAsset(limit: Int): ByteArray? {
    require(limit in 1..MAX_OFFLINE_PREVIEW_ASSET_BYTES)
    val bytes = ByteArrayOutputStream(minOf(limit, DEFAULT_BUFFER_SIZE))
    val buffer = ByteArray(minOf(limit + 1, DEFAULT_BUFFER_SIZE))
    while (true) {
        checkAssetInterrupt()
        val count = read(buffer, 0, minOf(buffer.size, limit + 1 - bytes.size()))
        if (count == -1) return bytes.toByteArray()
        if (bytes.size() + count > limit) return null
        if (count == 0) {
            val next = read()
            if (next == -1) return bytes.toByteArray()
            if (bytes.size() == limit) return null
            bytes.write(next)
        } else bytes.write(buffer, 0, count)
    }
}

private fun checkAssetInterrupt() {
    if (Thread.currentThread().isInterrupted) throw CancellationException("已关闭网页预览")
}
