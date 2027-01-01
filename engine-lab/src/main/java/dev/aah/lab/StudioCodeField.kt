package dev.aah.lab

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val CODE_WORD = """</?[\w:-]+|\b(?:class|object|interface|fun|val|var|private|public|internal|protected|static|final|override|import|package|return|if|else|when|for|while|try|catch|new|void|int|true|false|null|suspend|data|typealias|enum|const|is|as|by|in|this|throw|[0-9]+)\b"""

private val codeToken = Regex("""//[^\n]*|"(?:\\.|[^"\\\n])*+"|'[^'\n]*'|$CODE_WORD""")
private val sourceToken = Regex("""//|/\*|["']|$CODE_WORD""")

private val kotlinSourceToken = Regex("`|" + sourceToken.pattern)

private val markupToken = Regex("""<!--[\s\S]*?-->|"(?:[^"]*)"|'[^']*'|</?[\w:-]+""")

private const val HIGHLIGHT_LIMIT = 65_536

internal fun editorHighlightForExtension(
    extension: String, keyword: Color, string: Color, comment: Color,
): VisualTransformation = when (extension) {
    "kt", "kts" -> sourceTransformation(keyword, string, comment, markup = false, source = EditorSourceLanguage.KOTLIN)
    "java" -> sourceTransformation(keyword, string, comment, markup = false, source = EditorSourceLanguage.JAVA)
    "xml", "svg" -> studioCodeTransformation(keyword, string, comment, markup = true)
    "json", "gradle" -> studioCodeTransformation(keyword, string, comment, markup = false)
    else -> VisualTransformation.None
}

internal fun highlightedCode(
    content: String, keyword: Color, string: Color, comment: Color, markup: Boolean = false,
    source: EditorSourceLanguage? = null, tokens: Regex? = null,
): AnnotatedString {
    // Keep large, minified documents editable without creating thousands of spans per keystroke.
    if (content.length > HIGHLIGHT_LIMIT) return AnnotatedString(content)
    val pattern = tokens ?: when {
        markup -> markupToken
        source == EditorSourceLanguage.KOTLIN -> kotlinSourceToken
        source != null -> sourceToken
        else -> codeToken
    }
    val matcher = pattern.toPattern().matcher(content)
    if (!matcher.find()) return AnnotatedString(content)
    val keywordStyle = SpanStyle(color = keyword)
    val stringStyle = SpanStyle(color = string)
    val commentStyle = SpanStyle(color = comment)
    val spans = ArrayList<AnnotatedString.Range<SpanStyle>>()
    var more = true
    while (more) {
        val start = matcher.start()
        if (source == EditorSourceLanguage.KOTLIN && content[start] == '`') {
            val end = source.backtickEnd(content, start)
            more = end < content.length && matcher.find(end)
            continue
        }
        val end = if (source == null || markup) matcher.end() else when (content[start]) {
            '/' -> if (content[start + 1] == '*') source.blockEnd(content, start) else source.lineEnd(content, start)
            '"', '\'' -> source.literalEnd(content, start)
            else -> matcher.end()
        }
        val style = when (content[start]) {
            '/', '#', '-' -> commentStyle
            '"', '\'', '`' -> stringStyle
            '<' -> if (content.startsWith("<!--", start)) commentStyle else keywordStyle
            else -> keywordStyle
        }
        spans += AnnotatedString.Range(style, start, end)
        more = if (end == matcher.end()) matcher.find() else end < content.length && matcher.find(end)
    }
    return AnnotatedString(content, spanStyles = spans)
}

internal fun studioCodeTransformation(keyword: Color, string: Color, comment: Color, markup: Boolean) =
    sourceTransformation(keyword, string, comment, markup, source = null)

private fun sourceTransformation(
    keyword: Color, string: Color, comment: Color, markup: Boolean, source: EditorSourceLanguage?,
): VisualTransformation {
    // BasicTextField may transform again for a selection change. Reuse only its current text.
    var last: TransformedText? = null
    return VisualTransformation { value ->
        val cached = last
        if (cached != null && cached.text.text === value.text) cached
        else TransformedText(highlightedCode(value.text, keyword, string, comment, markup, source), OffsetMapping.Identity)
            .also { last = it.takeIf { value.length <= HIGHLIGHT_LIMIT } }
    }
}

private fun String.editorLayoutText(): String {
    var at = indexOf('\r')
    var display: CharArray? = null
    while (at >= 0) {
        if (at == lastIndex || this[at + 1] != '\n') {
            if (display == null) display = toCharArray()
            display[at] = '\n'
        }
        at = indexOf('\r', at + 1)
    }
    return display?.concatToString() ?: this
}

internal data class StudioCodePosition(val lineBreaks: Int, val column: Int)

/** Two integers per 512 UTF-16 units, rather than one entry per line or wrapped row. */
internal class StudioCodeLines(source: String) {
    // A lone CR occupies the same UTF-16 slot as LF. Only the layout/index view changes;
    // TextFieldValue, selections, clipboard edits and the bytes passed to save stay in source coordinates.
    val text = source.editorLayoutText()
    fun forDisplay(source: String, highlight: VisualTransformation): VisualTransformation {
        if (text === source) return highlight
        return VisualTransformation { input ->
            val display = if (input.text == source) text else input.text.editorLayoutText()
            highlight.filter(if (display === input.text) input else AnnotatedString(display, input.spanStyles, input.paragraphStyles))
        }
    }

    private val firstBreak = text.indexOf('\n')
    private val checkpoints = if (firstBreak < 0 || text.length < STRIDE) EMPTY else IntArray(text.length / STRIDE * 2)

    val lineBreaks = if (firstBreak < 0) 0 else if (checkpoints.isEmpty()) text.count { it == '\n' } else {
        var count = 0
        var lineStart = 0
        var offset = 0
        var nextBreak = firstBreak
        for (slot in 0..checkpoints.size step 2) {
            val end = offset + minOf(STRIDE, text.length - offset)
            if (nextBreak >= 0 && nextBreak < end) {
                // Jump to the first break in this block, then count densely without storing each one.
                for (i in nextBreak until end) {
                    if (text[i] == '\n') count++
                }
                lineStart = text.lastIndexOf('\n', end - 1) + 1
                nextBreak = text.indexOf('\n', end)
            }
            if (slot < checkpoints.size) {
                checkpoints[slot] = count
                checkpoints[slot + 1] = lineStart
            }
            offset = end
        }
        count
    }

    fun cursorAt(offset: Int): StudioCodePosition {
        if (lineBreaks == 0) return StudioCodePosition(0, offset + 1)
        val block = offset / STRIDE
        val slot = (block - 1) * 2
        var count = if (block == 0) 0 else checkpoints[slot]
        var lineStart = if (block == 0) 0 else checkpoints[slot + 1]
        for (i in block * STRIDE until offset) {
            if (text[i] == '\n') {
                count++
                lineStart = i + 1
            }
        }
        return StudioCodePosition(count, offset - lineStart + 1)
    }

    private companion object {
        const val STRIDE = 512
        val EMPTY = IntArray(0)
    }
}

private data class StudioCodeLayout(val result: TextLayoutResult, val index: StudioCodeLines)

internal inline fun forEachStudioGutterLabel(
    index: StudioCodeLines, visualLines: Int, firstLine: Int, top: Float, bottom: Float,
    baselineAt: (Int) -> Float, startAt: (Int) -> Int, draw: (Int, Float) -> Unit,
) {
    if (visualLines == 0) return
    var start = 0
    if (visualLines > 64 && baselineAt(0) < top) {
        start = 1
        var end = visualLines
        while (start < end) {
            val mid = start + (end - start) / 2
            if (baselineAt(mid) < top) start = mid + 1 else end = mid
        }
    }
    var logical = firstLine
    var numbered = start == 0
    for (i in start until visualLines) {
        val y = baselineAt(i)
        if (y > bottom) break
        val offset = startAt(i)
        if (offset > 0 && index.text[offset - 1] != '\n') continue
        if (!numbered) {
            logical += index.cursorAt(offset).lineBreaks
            numbered = true
        }
        if (y >= top) draw(logical, y)
        logical++
    }
}

internal fun indentCode(
    value: TextFieldValue, remove: Boolean, layoutText: String = value.text.editorLayoutText(),
): TextFieldValue {
    val text = value.text
    val first = layoutText.lastIndexOf('\n', value.selection.min - 1) + 1
    // A nonempty selection ending at column one excludes that next line.
    val last = if (value.selection.collapsed) first else value.selection.max - 1
    var delta = 0
    var firstDelta = 0
    var lastLineStart = first
    val result = buildString {
        var line = first
        var copied = 0
        while (true) {
            append(text, copied, line)
            lastLineStart = length
            var skip = 0
            if (remove) {
                if (text.getOrNull(line) == '\t') skip = 1
                else while (skip < 4 && text.getOrNull(line + skip) == ' ') skip++
                delta -= skip
            } else {
                append("    ")
                delta += 4
            }
            copied = line + skip
            if (line == first) firstDelta = delta
            if (skip > 0 && text.getOrNull(line - 1) == '\r' && text.getOrNull(copied) == '\n') {
                // Keep the previous CR separate by giving this empty line a CRLF of its own.
                // A caret in the removed indent stays before the new CR, never inside CRLF.
                append('\r')
                if (value.selection.max > copied) delta++
            }
            if (line >= last) break
            val nextBreak = layoutText.indexOf('\n', line)
            if (nextBreak < 0 || nextBreak >= last) break
            line = nextBreak + 1
        }
        append(text, copied, text.length)
    }
    val from = maxOf(first, value.selection.min + firstDelta)
    val to = maxOf(from, lastLineStart, value.selection.max + delta)
    return TextFieldValue(result, if (value.selection.reversed) TextRange(to, from) else TextRange(from, to))
}

private fun TextFieldValue.hasPlainCaret() = selection.collapsed && composition == null

// Only compare the rest of the document after finding a candidate at the caret.
private fun TextFieldValue.unchangedOutside(start: Int, end: Int, next: TextFieldValue) =
    text.regionMatches(0, next.text, 0, start) &&
        text.regionMatches(end, next.text, next.selection.start, text.length - end)

// A half-open UTF-16 replacement. Store coordinates, not a copy of the document.
private data class CodeEditSpan(val start: Int, val end: Int, val insertedLength: Int) {
    val insertedEnd: Int get() = start + insertedLength
}

private data class CodeEditReplay(val value: TextFieldValue, val rawEdit: CodeEditSpan, val acceptedEdit: CodeEditSpan)

internal fun preserveCodeLineBreaks(previous: TextFieldValue, next: TextFieldValue): TextFieldValue =
    lineBreakCorrection(previous, next)?.value ?: next

private fun lineBreakCorrection(previous: TextFieldValue, next: TextFieldValue): CodeEditReplay? {
    if (!previous.hasPlainCaret() || !next.hasPlainCaret()) return null
    val source = previous.text
    val before = previous.selection.start
    val after = next.selection.start
    val removed = source.length - next.text.length

    if (removed == -1) {
        // Enter after a lone CR needs a separate break, not just the LF of a CRLF.
        if (after != before + 1 || next.text[before] != '\n' ||
            source.getOrNull(before - 1) != '\r' || source.getOrNull(before) == '\n' ||
            !previous.unchangedOutside(before, before, next)) return null
        return CodeEditReplay(TextFieldValue(source.replaceRange(before, before, "\r\n"), TextRange(after + 1)),
            CodeEditSpan(before, before, 1), CodeEditSpan(before, before, 2))
    }

    if (removed <= 0 || (before != after && before != after + removed)) return null
    // Delete before a CRLF or Backspace after it can remove just one UTF-16 unit.
    val pairStart = if (before == after) after else after - 1
    val partial = removed == 1 && source.startsWith("\r\n", pairStart)
    val start = if (partial) pairStart else after
    val end = if (partial) pairStart + 2 else after + removed
    val joinsBreaks = source.getOrNull(start - 1) == '\r' && source.getOrNull(end) == '\n'
    if (!partial) {
        // Clearing a line (one grapheme or a word) and deleting a whole CRLF can both join breaks.
        if (!joinsBreaks) return null
        val wholePair = removed == 2 && source.startsWith("\r\n", start)
        if (!wholePair && (start until end).any { source[it] == '\r' || source[it] == '\n' }) return null
    }
    if (!previous.unchangedOutside(after, after + removed, next)) return null

    // As in indentCode, keep the caret before the protected CRLF on the empty line.
    val inserted = if (joinsBreaks) "\r" else ""
    return CodeEditReplay(TextFieldValue(source.replaceRange(start, end, inserted), TextRange(start)),
        CodeEditSpan(after, after + removed, 0), CodeEditSpan(start, end, inserted.length))
}

/** BasicTextField can deliver another edit before it receives our corrected value. */
internal class StudioCodeEdits(initial: TextFieldValue) {
    private var raw = initial
    var accepted = initial
        private set

    private data class OffsetStep(val raw: CodeEditSpan, val accepted: CodeEditSpan)

    // A correction may be followed by more corrections before BasicTextField receives
    // our value. Each step describes only the two observed/verified replacements.
    // Walk back through raw edits, then forward through accepted edits. This retains
    // earlier corrections without aligning repeated text or scanning the whole document.
    private val offsets = ArrayList<OffsetStep>()

    fun apply(next: TextFieldValue): TextFieldValue {
        val stale = raw != accepted
        if (stale && raw.text == next.text) {
            if (raw != next) accepted = selectionAfterCorrection(next)
        } else {
            val replay = if (stale) replacementAfterCorrection(next) ?: deletionAfterCorrection(next) else null
            val input = if (stale) replay?.value else next
            val correction = input?.let { lineBreakCorrection(accepted, it) }
            accepted = correction?.value ?: input ?: next
            val rawEdit = replay?.rawEdit ?: correction?.rawEdit
            val acceptedEdit = correction?.acceptedEdit ?: replay?.acceptedEdit
            if (rawEdit != null && acceptedEdit != null) offsets.add(OffsetStep(rawEdit, acceptedEdit))
            else offsets.clear() // No verified edit or the editor is already synchronized.
        }
        raw = next
        if (raw == accepted) {
            accepted = raw // Keep the editor's snapshot when both sides have fully synchronized.
            offsets.clear()
        }
        return accepted
    }

    private fun String.splitsPair(at: Int) =
        at in 1 until length && Character.isSurrogatePair(this[at - 1], this[at])

    private fun mapOffset(offset: Int): Int {
        var at = offset
        // Side of each replacement matters at a zero-width insertion boundary.
        val right = BooleanArray(offsets.size)
        var i = offsets.lastIndex
        while (i >= 0) {
            val step = offsets[i]
            if (at >= step.raw.start && at <= step.raw.insertedEnd) {
                // The inserted content is paired by the observed edit, not by a
                // text search. A deletion's collapsed boundary stays at edit start.
                at = if (step.raw.insertedLength != 0 && at == step.raw.insertedEnd)
                    step.accepted.insertedEnd
                else step.accepted.start + minOf(at - step.raw.start, step.accepted.insertedLength)
                break
            }
            right[i] = at > step.raw.insertedEnd
            if (right[i]) at += step.raw.end - step.raw.insertedEnd
            i--
        }
        while (++i < offsets.size) {
            val edit = offsets[i].accepted
            at = when {
                at < edit.start -> at
                at > edit.end -> at + (edit.insertedEnd - edit.end)
                at == edit.end && (edit.start != edit.end || right[i]) -> edit.insertedEnd
                else -> edit.start
            }
        }
        return at.coerceIn(0, accepted.text.length)
    }

    private fun position(offset: Int): Int {
        val text = accepted.text
        val at = mapOffset(offset)
        return if (text.splitsPair(at) || text.startsWith("\r\n", at - 1)) at - 1 else at
    }

    private fun selectionAfterCorrection(next: TextFieldValue): TextFieldValue {
        fun mapped(range: TextRange): TextRange? {
            val mapped = TextRange(position(range.start), position(range.end))
            // If relative-cursor edits happened at different document positions, an
            // absolute range need not have corresponding ordered endpoints. Do not
            // invent a reversed selection in that case.
            return mapped.takeIf { it.collapsed || it.reversed == range.reversed }
        }
        return accepted.copy(
            selection = if (raw.selection == next.selection) accepted.selection
                else mapped(next.selection) ?: accepted.selection,
            composition = if (raw.composition == next.composition) accepted.composition
                else next.composition?.let(::mapped)?.takeUnless { it.collapsed },
        )
    }

    // SetComposingText and CommitText replace the active composition or the prior
    // selection. A nonempty selected span is eligible only when both snapshots
    // already contain that exact corresponding selection, not after a guessed batch.
    private fun replacementAfterCorrection(next: TextFieldValue): CodeEditReplay? {
        if (!next.selection.collapsed) return null
        if ((raw.composition == null) != (accepted.composition == null)) return null
        val explicit = raw.composition == null && !raw.selection.collapsed
        if (explicit) {
            // Use the very same mapping as the separately delivered selection. A UTF-16
            // endpoint inside a CRLF or a supplementary character snaps to its start.
            if (position(raw.selection.start) != accepted.selection.start ||
                position(raw.selection.end) != accepted.selection.end ||
                !accepted.selection.collapsed && raw.selection.reversed != accepted.selection.reversed) return null
        } else if (raw.composition == null &&
            (!accepted.selection.collapsed || next.text.length <= raw.text.length)) {
            // Without a composition or verified selection, only an insertion can replay here.
            return null
        }
        // While composing, CommitText/SetComposingText replace the composing region,
        // not the selection inside (or outside) it. Verify that region and the surrounding
        // unchanged text below; finishing the composition re-enables selected replacement.
        val oldSpan = raw.composition ?: raw.selection
        val target = accepted.composition ?: accepted.selection

        val start = oldSpan.min
        val suffix = raw.text.length - oldSpan.max
        val end = next.text.length - suffix
        val composing = next.composition
        if (end < start || !next.text.regionMatches(0, raw.text, 0, start) ||
            !next.text.regionMatches(end, raw.text, oldSpan.max, suffix) ||
            composing != null && (composing.min != start || composing.max != end)) return null
        // A separately delivered selection identified the displayed range by both endpoints.
        // Its text need not be verbatim: it can span a corrected break or map only to a caret.
        // Apply the observed replacement to that visible range, leaving all other corrections
        // intact. An IME composing region has no such explicit selection evidence.
        if (!explicit && (oldSpan.length != target.length ||
                !raw.text.regionMatches(start, accepted.text, target.min, oldSpan.length))) return null
        // A single CommitText/SetComposingText places its cursor at/before the start
        // or at/after the end. A strictly internal cursor proves another operation
        // (for example, a batched SetSelection). Do not replay such a snapshot.
        if (next.selection.start > start && next.selection.start < end) return null

        val text = accepted.text.replaceRange(target.min, target.max, next.text.substring(start, end))
        // The IME cursor position is relative to its replacement, not
        // an absolute position in the stale document. Count the UTF-16 displacement
        // from the verified start even when the cursor passes over the old CR or LF.
        // If the stale IME clipped at its document edge, the command's original distance
        // is not recoverable; carry only the observed displacement, then clamp again.
        val cursor = (target.min.toLong() + next.selection.start - start).coerceIn(0L, text.length.toLong()).toInt()
        val targetEnd = target.min + (end - start)
        return CodeEditReplay(TextFieldValue(text, TextRange(cursor),
            composing?.let { TextRange(target.min, targetEnd) }),
            CodeEditSpan(start, oldSpan.max, end - start),
            CodeEditSpan(target.min, target.max, end - start))
    }

    // Only replay a verified change at the old caret.
    private fun deletionAfterCorrection(next: TextFieldValue): CodeEditReplay? {
        if (!raw.hasPlainCaret() || !accepted.hasPlainCaret() || !next.hasPlainCaret()) return null
        val count = next.text.length - raw.text.length
        val start = raw.selection.start
        val end = next.selection.start
        val text = accepted.text
        if (count >= 0 || start != end && start + count != end) return null
        val until = end - count
        if (!raw.unchangedOutside(end, until, next)) return null
        val rawEdit = CodeEditSpan(end, until, 0)
        // Verify the source range in literal UTF-16 coordinates. Snapping an endpoint
        // inside a CRLF would hide the half-deletion from lineBreakCorrection.
        val from = mapOffset(end)
        val to = mapOffset(until)
        fun keepAccepted() = CodeEditReplay(accepted, rawEdit, CodeEditSpan(from, from, 0))
        // A second key press and clearing the residual CR or LF can be indistinguishable.
        // If that raw range is already absent (or no longer matches an exact visible
        // range), absorb the observed raw deletion without reviving old corrections.
        if (raw.text.splitsPair(end) || raw.text.splitsPair(until) ||
            to - from != until - end || !text.regionMatches(from, raw.text, end, to - from))
            return keepAccepted()

        val caret = accepted.selection.start
        val backward = start != end
        val first = if (backward) (caret + count).coerceAtLeast(0) else caret
        val last = if (backward) caret else (caret.toLong() - count).coerceAtMost(text.length.toLong()).toInt()
        if (first == last) return keepAccepted()
        if (first != from || last != to) {
            // The previous verified relative IME cursor may not be a corresponding
            // document offset. Replay the observed direction/width at the displayed
            // caret, but never infer a wider keypress from a clipped callback.
            // An absolute cursor snapped out of a CRLF/surrogate is not such a cursor.
            if (caret == position(start) || text.splitsPair(first) || text.splitsPair(last))
                return keepAccepted()
            // Code-point and UTF-16 deletion commands can yield the same raw callback.
            // When the target differs, do not guess across a surrogate pair.
            val sameUnits = last - first == until - end &&
                text.regionMatches(first, raw.text, end, until - end)
            if (!sameUnits && ((end until until).any { Character.isSurrogate(raw.text[it]) } ||
                    (first until last).any { Character.isSurrogate(text[it]) })) return keepAccepted()
        }
        return CodeEditReplay(TextFieldValue(text.removeRange(first, last), TextRange(first)),
            rawEdit, CodeEditSpan(first, last, 0))
    }
}

@Composable
internal fun StudioCodeField(
    path: String,
    content: String,
    onChange: (String) -> Unit,
    editable: Boolean,
    modifier: Modifier,
    firstLine: Int = 1,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val dark = LocalStudioVisuals.current.isDark
    val highlight = remember(colors, path, dark) {
        val extension = path.substringAfterLast('.').lowercase()
        editorHighlightForExtension(extension, colors.primary,
            Color(if (dark) 0xFFFFBF9B else 0xFF994220), colors.onSurfaceVariant)
    }
    var value by remember(path, firstLine) { mutableStateOf(TextFieldValue(content)) }
    val field = if (value.text == content) value else TextFieldValue(content)
    val edits = remember(path, firstLine, field, enabled, editable) { StudioCodeEdits(field) }
    fun update(next: TextFieldValue, previous: String = content) {
        value = next
        if (enabled && editable && next.text != previous) onChange(next.text)
    }
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    val index = remember(content) { StudioCodeLines(content) }
    val transform = remember(index, highlight) { index.forDisplay(content, highlight) }
    var layout by remember { mutableStateOf<StudioCodeLayout?>(null) }
    val linePaint = remember(colors, density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = with(density) { 11.sp.toPx() }
            textAlign = Paint.Align.RIGHT
            color = colors.onSurfaceVariant.toArgb()
        }
    }
    val lastLine = firstLine + index.lineBreaks
    val gutter = remember(lastLine, linePaint, density) {
        with(density) { (linePaint.measureText(lastLine.toString()).toDp() + 22.dp).coerceAtLeast(38.dp) }
    }
    Column(modifier.clip(MaterialTheme.shapes.medium).background(colors.surfaceContainerLow)) {
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(vertical = 12.dp)) {
            BasicTextField(
                value = field, enabled = enabled, readOnly = !editable,
                onValueChange = { next ->
                    val previous = edits.accepted.text
                    update(if (enabled && editable) edits.apply(next) else next, previous)
                },
                modifier = Modifier.fillMaxWidth().padding(start = gutter, end = 10.dp)
                    .semantics { contentDescription = "文件内容" },
                cursorBrush = SolidColor(colors.primary), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, color = colors.onSurface),
                visualTransformation = transform, onTextLayout = { result ->
                    val text = result.layoutInput.text.text
                    layout = StudioCodeLayout(result, if (text == index.text) index else StudioCodeLines(text))
                },
            )
            // Draw in the same scroll container as the field, skipping wrapped continuations.
            Canvas(Modifier.matchParentSize()) {
                val drawn = layout ?: return@Canvas
                val lines = drawn.result
                val x = gutter.toPx() - 12.dp.toPx()
                forEachStudioGutterLabel(drawn.index, lines.lineCount, firstLine,
                    scroll.value - 14.sp.toPx(), (scroll.value + scroll.viewportSize).toFloat(),
                    lines::getLineBaseline, lines::getLineStart) { logical, y ->
                    drawContext.canvas.nativeCanvas.drawText(logical.toString(), x, y, linePaint)
                }
            }
        }
        if (editable) Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(enabled = enabled, onClick = { update(indentCode(field, false, index.text)) }) { Text("缩进") }
            TextButton(enabled = enabled, onClick = { update(indentCode(field, true, index.text)) }) { Text("减少缩进") }
            val cursor = index.cursorAt(field.selection.start)
            Text("第 ${firstLine + cursor.lineBreaks} 行，第 ${cursor.column} 列",
                Modifier.padding(end = 8.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}
