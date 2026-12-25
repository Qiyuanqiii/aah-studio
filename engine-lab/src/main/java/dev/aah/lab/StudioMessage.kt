package dev.aah.lab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioPrompt(text: String, onActions: () -> Unit) {
    val visual = LocalStudioVisuals.current
    val shape = when (visual.mode) {
        StudioThemeMode.NATIVE -> MaterialTheme.shapes.large
        StudioThemeMode.SKETCHBOOK -> RoundedCornerShape(12.dp, 9.dp, 2.dp, 10.dp)
        else -> RoundedCornerShape(18.dp)
    }
    var reading by rememberSaveable(text) { mutableStateOf(false) }
    var clipped by remember(text) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Surface(
            modifier = Modifier.padding(start = 26.dp).widthIn(max = 520.dp).studioInkFrame(shape),
            shape = shape,
            color = visual.bubble,
            contentColor = if (visual.mode == StudioThemeMode.NATIVE) visual.onSelection else visual.colors.onSurface,
            border = if (visual.bubbleBorder.alpha > 0f) BorderStroke(1.dp, visual.bubbleBorder) else null,
        ) {
            Column(Modifier.messageMenu(onActions).padding(horizontal = 16.dp, vertical = 11.dp)) {
                Text(text, style = MaterialTheme.typography.bodyLarge,
                    maxLines = 5, overflow = TextOverflow.Ellipsis,
                    onTextLayout = { clipped = it.hasVisualOverflow })
                if (clipped) TextButton(
                    onClick = { reading = true }, modifier = Modifier.align(Alignment.End),
                ) { Text("查看完整指令") }
            }
        }
    }
    if (reading) StudioTextDialog("任务指令", StudioSymbol.Chat, text) { reading = false }
}

@Composable
internal fun StudioTextDialog(
    title: String,
    symbol: StudioSymbol,
    text: String,
    follow: Boolean = false,
    onClose: () -> Unit,
) {
    val scroll = rememberScrollState()
    var lastEnd by remember { mutableIntStateOf(0) }
    LaunchedEffect(scroll.maxValue, follow) {
        val end = scroll.maxValue
        if (end == Int.MAX_VALUE) return@LaunchedEffect
        if (follow && scroll.value >= lastEnd && !scroll.isScrollInProgress) scroll.scrollTo(end)
        lastEnd = end
    }
    ToolDialogFrame(title, symbol, onClose) {
        val visual = LocalStudioVisuals.current
        val terminal = symbol == StudioSymbol.Terminal
        Column(Modifier.fillMaxSize().then(if (terminal) Modifier.background(visual.terminal) else Modifier)
            .verticalScroll(scroll).padding(vertical = 16.dp)) {
            SelectionContainer {
                Text(text, style = if (terminal)
                    MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, color = visual.onTerminal)
                    else MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

internal data class ReplyBlock(val content: String, val code: Boolean, val language: String = "")

// Keep fenced code as literal text. No model-provided markup is run as HTML.
internal fun replyBlocks(text: String): List<ReplyBlock> = buildList {
    // Match lineSequence()'s CR/LF normalization, but only slice the final blocks.
    val body = if ('\r' in text) text.replace("\r\n", "\n").replace('\r', '\n') else text
    var openingFenceLength = 0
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
        while (fenceEnd < lineEnd && body[fenceEnd] == '`') fenceEnd++
        val fenceLength = fenceEnd - first
        // Only a fence at least as long as the opener, with no trailing text, closes code.
        if (openingFenceLength > 0 && fenceLength >= openingFenceLength) {
            while (fenceEnd < lineEnd && body[fenceEnd].isWhitespace()) fenceEnd++
        }
        if (fenceLength >= 3 && (openingFenceLength == 0 ||
                (fenceLength >= openingFenceLength && fenceEnd == lineEnd))) {
            flush()
            openingFenceLength = if (openingFenceLength == 0) fenceLength else 0
            language = if (openingFenceLength == 0) "" else
                body.substring(fenceEnd, minOf(lineEnd, fenceEnd + 64)).trimStart().takeWhile { !it.isWhitespace() }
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

private val inline = Regex("`[^`\\n]+`|\\*\\*[^*\\n]+\\*\\*|(?<![\\w./-])(?:[\\w.-]++/)+[\\w.-]+\\.[a-zA-Z0-9]+").toPattern()
private val listStart = Regex("^(\\s*)[-*] ").toPattern()
private val boldReply = SpanStyle(fontWeight = FontWeight.Bold)

/** [text] is a prose block from [replyBlocks] with LF line endings. */
internal fun replyStyles(text: String, literal: SpanStyle): AnnotatedString {
    val canHaveInline = '/' in text || '`' in text || '*' in text
    if (!canHaveInline && '-' !in text) return AnnotatedString(text)

    val styles = AnnotatedString.Builder(text.length)
    val markers = listStart.matcher(text)
    val matches = if (canHaveInline) inline.matcher(text) else null
    var lineStart = 0
    while (true) {
        val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
        var start = lineStart
        if (markers.region(lineStart, lineEnd).lookingAt()) {
            styles.append(text, lineStart, markers.end(1))
            styles.append("•  ")
            // The old replacement only changed the marker and its trailing space.
            // It cannot start an inline span; a path after it still begins after whitespace.
            start = markers.end()
        }
        if (matches != null) {
            matches.region(start, lineEnd)
            while (matches.find()) {
                val from = matches.start()
                val to = matches.end()
                styles.append(text, start, from)
                val spanStart = styles.length
                val delimiter = when (text[from]) {
                    '*' -> 2
                    '`' -> 1
                    else -> 0
                }
                styles.append(text, from + delimiter, to - delimiter)
                styles.addStyle(if (delimiter == 2) boldReply else literal, spanStart, styles.length)
                start = to
            }
        }
        styles.append(text, start, lineEnd)
        if (lineEnd == text.length) break
        styles.append('\n')
        lineStart = lineEnd + 1
    }
    return styles.toAnnotatedString()
}

// Parse before paging: cutting a fence would turn the next page into prose and copy only a fragment.
internal fun replyPages(text: String, limit: Int = 8192): List<List<ReplyBlock>> {
    val pages = mutableListOf<List<ReplyBlock>>()
    var page = mutableListOf<ReplyBlock>()
    var used = 0
    fun append(block: ReplyBlock) {
        if (page.isNotEmpty() && used + block.content.length > limit) {
            pages += page
            page = mutableListOf()
            used = 0
        }
        page += block
        used += block.content.length + 1
    }
    for (block in replyBlocks(text)) {
        if (block.code || block.content.length <= limit) append(block)
        else studioArchivedMessageBreaks(block.content, limit).zipWithNext { start, end ->
            append(ReplyBlock(block.content.substring(start, end), false))
        }
    }
    pages += page
    return pages
}

@Composable
internal fun StudioArchivedReply(text: String, onActions: () -> Unit) {
    val pages = remember(text) { replyPages(text) }
    StudioMessagePages(text, pages.size) { section -> StudioReplyBody(pages[section], onActions) }
}

@Composable
internal fun StudioReply(text: String, onActions: (() -> Unit)? = null) {
    StudioReplyBody(remember(text) { replyBlocks(text) }, onActions)
}

@Composable
private fun StudioReplyBody(blocks: List<ReplyBlock>, onActions: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    val literal = SpanStyle(fontFamily = FontFamily.Monospace, color = colors.onPrimaryContainer,
        background = colors.primaryContainer.copy(alpha = .62f))
    val content: @Composable () -> Unit = {
        val modifier = if (onActions == null) Modifier else Modifier.messageMenu(onActions)
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (block in blocks) {
                if (block.code) {
                    StudioReplyCode(block)
                } else {
                    val body = remember(block.content, literal) { replyStyles(block.content, literal) }
                    Text(body, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
    if (onActions == null) SelectionContainer { content() } else content()
}
