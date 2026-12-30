package dev.aah.lab

private const val ARCHIVED_SECTION_CHARS = 8192
// StudioReply's Column renders every block in the current section eagerly. Character
// count alone does not bound layout work for short prose alternating with code fences.
private const val ARCHIVED_SECTION_BLOCKS = 96

internal data class ReplyBlock(
    val content: String, val code: Boolean, val language: String = "",
    // Split pages share the original fence for copying, full screen and line numbering.
    val codeText: String = content, val offset: Int = 0,
)

// Keep fenced code as literal text. No model-provided markup is run as HTML.
internal fun replyBlocks(text: String): List<ReplyBlock> = buildList {
    // Match lineSequence()'s CR/LF normalization, but only slice the final blocks.
    val body = if ('\r' in text) text.replace("\r\n", "\n").replace('\r', '\n') else text
    var openingFenceLength = 0
    var openingMarker: Char? = null
    var language = ""
    var blockStart = -1
    var blockEnd = 0
    var nonblank = false
    fun flush() {
        val code = openingFenceLength > 0
        if (blockStart >= 0 && (code || nonblank)) {
            var start = blockStart
            var end = blockEnd
            if (!code) {
                while (start < end && body[start] == '\n') start++
                while (end > start && body[end - 1] == '\n') end--
            }
            add(ReplyBlock(body.substring(start, end), code, language))
        }
        blockStart = -1
        nonblank = false
    }
    var lineStart = 0
    while (true) {
        val lineEnd = body.indexOf('\n', lineStart).let { if (it < 0) body.length else it }
        var first = lineStart
        while (first < lineEnd && body[first].isWhitespace()) first++
        var fenceEnd = first
        // Tilde fences allow up to three leading spaces; any tab advances past that limit.
        // Keep the legacy backtick format's broader whitespace handling for existing replies.
        val marker = body.getOrNull(first)?.takeIf { candidate ->
            candidate == '`' || (candidate == '~' && first - lineStart <= 3 &&
                (lineStart until first).all { body[it] == ' ' })
        }
        if (marker != null) while (fenceEnd < lineEnd && body[fenceEnd] == marker) fenceEnd++
        val fenceLength = fenceEnd - first
        // A backtick fence's info string cannot contain backticks: a same-line code span
        // is prose, not an opening fence. Bound this scan to the current line.
        val opens = openingFenceLength == 0 && fenceLength >= 3 &&
            (marker == '~' || (fenceEnd until lineEnd).none { body[it] == '`' })
        val closes = openingFenceLength > 0 && marker == openingMarker && fenceLength >= openingFenceLength &&
            (fenceEnd until lineEnd).all {
                val ch = body[it]
                if (marker == '~') ch == ' ' || ch == '\t' else ch.isWhitespace()
            }
        if (opens || closes) {
            flush()
            openingFenceLength = if (opens) fenceLength else 0
            openingMarker = if (opens) marker else null
            language = if (opens) body.substring(fenceEnd, fenceEnd + minOf(64, lineEnd - fenceEnd))
                .trimStart().takeWhile { !it.isWhitespace() } else ""
        } else {
            if (blockStart < 0) blockStart = lineStart
            blockEnd = lineEnd
            nonblank = nonblank || first < lineEnd
        }
        if (lineEnd == body.length) break
        lineStart = lineEnd + 1
    }
    flush()
}

private fun studioArchivedMessageEnd(text: String, from: Int, segmentChars: Int): Int {
    val max = from + minOf(text.length - from, segmentChars)
    if (max == text.length) return max
    // Only a newline in the latter half of this section is a usable break.
    val midpoint = from + segmentChars / 2
    var line = max
    while (line > midpoint && text[line - 1] != '\n') line--
    return when {
        line > midpoint -> line
        text[max - 1].isHighSurrogate() && text[max].isLowSurrogate() -> max - 1
        else -> max
    }
}

internal fun studioArchivedMessageBreaks(
    text: String, segmentChars: Int = ARCHIVED_SECTION_CHARS, maxLines: Int = Int.MAX_VALUE,
): List<Int> {
    require(segmentChars >= 4 && maxLines > 0)
    val result = arrayListOf(0)
    var from = 0
    while (from < text.length) {
        val end = studioArchivedMessageEnd(text, from, segmentChars)
        if (end - from > maxLines) {
            var remaining = maxLines
            for (i in from until end - 1) {
                if (text[i] == '\n' && --remaining == 0) {
                    result.add(i + 1)
                    remaining = maxLines
                }
            }
        }
        from = end
        result.add(from)
    }
    if (result.size == 1) result.add(0)
    return result
}

/** Resolve fences once, before splitting: a continuation page must not reinterpret code as Markdown. */
internal fun studioArchivedReplyPages(text: String, segmentChars: Int = ARCHIVED_SECTION_CHARS): List<List<ReplyBlock>> {
    require(segmentChars >= 4)
    val pages = mutableListOf<List<ReplyBlock>>()
    var page = mutableListOf<ReplyBlock>()
    var available = segmentChars
    fun nextPage() {
        pages.add(page)
        page = mutableListOf()
        available = segmentChars
    }
    for (block in replyBlocks(text)) {
        val body = block.content
        val size = body.length.coerceAtLeast(1)
        // Don't split a block that would fit on a new page; for genuinely long blocks,
        // use a substantial remainder of the current page rather than strand a tiny introduction.
        if (page.size == ARCHIVED_SECTION_BLOCKS ||
            (size > available && (size <= segmentChars || available < 4 || available < segmentChars / 2))
        ) nextPage()
        if (size <= available) {
            page.add(block)
            available -= size
        } else {
            var from = 0
            while (from < body.length) {
                val end = studioArchivedMessageEnd(body, from, available)
                val part = body.substring(from, end)
                page.add(if (block.code) block.copy(content = part, offset = from) else ReplyBlock(part, false))
                available -= end - from
                from = end
                if (from < body.length) nextPage()
            }
        }
    }
    pages.add(page) // Even an empty reply has a safe, empty first section.
    return pages
}
