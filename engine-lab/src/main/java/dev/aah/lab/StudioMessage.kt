package dev.aah.lab

import androidx.compose.ui.res.stringResource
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun StudioPrompt(
    text: String, actions: StudioMessageUiActions?, reader: StudioConversationReader?, turn: String?,
) {
    val visual = LocalStudioVisuals.current
    val shape = if (visual.mode == StudioThemeMode.SKETCHBOOK) RoundedCornerShape(12.dp, 9.dp, 2.dp, 10.dp)
        else RoundedCornerShape(19.dp, 19.dp, 5.dp, 19.dp)
    val visible = remember(text) { AnnotatedString(redactTaskText(text)) }
    var reading by rememberSaveable(text) { mutableStateOf(false) }
    var clipped by remember(text) { mutableStateOf(false) }
    var hiddenQuote by remember(text, actions?.message?.sourceTurn) { mutableStateOf(false) }
    val marked = reader != null && turn != null && StudioBookmark(turn, true) in reader.bookmarks.items
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        if (marked) {
            StudioMark(StudioSymbol.StarFilled, Modifier.size(16.dp), MaterialTheme.colorScheme.primary, stringResource(R.string.studio_message_marked))
        }
        if (actions != null) StudioMessageMore(actions)
        Surface(
            modifier = Modifier.weight(1f, fill = false).padding(start = if (actions != null || marked) 0.dp else 32.dp)
                .widthIn(max = 640.dp).bookmarkTarget(reader, turn, true).studioInkFrame(shape)
                .studioGlass(StudioGlassRole.Bubble, shape, clip = false),
            shape = shape,
            color = Color.Transparent,
            contentColor = visual.colors.onSurface,
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 11.dp)) {
                StudioSelectableMessageText(visible, MaterialTheme.typography.bodyLarge, maxLines = 5,
                    onClipped = { clipped = it },
                    onClippedSelection = { hiddenQuote = true }, onSelection = actions?.selectionHandler())
                if (clipped) TextButton(
                    onClick = { reading = true }, modifier = Modifier.align(Alignment.End),
                ) { Text(if (actions == null) stringResource(R.string.studio_message_prompt_preview) else stringResource(R.string.studio_message_prompt_full)) }
            }
        }
    }
    if (hiddenQuote) StudioAlertDialog(
        onDismissRequest = { hiddenQuote = false },
        title = { Text(stringResource(R.string.studio_message_selection_clipped_title)) },
        text = { Text(stringResource(R.string.studio_message_selection_clipped_hint)) },
        dismissButton = { TextButton(onClick = { hiddenQuote = false }) { Text(stringResource(R.string.studio_cancel)) } },
        confirmButton = { TextButton(onClick = { hiddenQuote = false; reading = true }) {
            Text(stringResource(R.string.studio_message_prompt_full))
        } },
    )
    if (reading) StudioTextDialog(stringResource(R.string.studio_message_prompt_title), StudioSymbol.Chat,
        actions?.message?.text ?: visible.text, onSelection = actions?.selectionHandler { reading = false }) { reading = false }
}

/** Keep author, actions and selection geometry identical across live and archived replies. */
@Composable
internal fun StudioReplyFrame(
    reader: StudioConversationReader?, turn: String?, actions: StudioMessageUiActions?, content: @Composable () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(start = 4.dp).bookmarkTarget(reader, turn, false).studioPhotoBacking(12.dp, 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            DeskBrandMark(22.dp)
            StudioReplyAuthor(reader, turn, actions)
        }
        content()
    }
}

@Composable
internal fun StudioTextDialog(
    title: String,
    symbol: StudioSymbol,
    text: String,
    follow: Boolean = false,
    onSelection: ((String) -> Unit)? = null,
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
    ToolDialogFrame(title, symbol, onClose, dismissLabel = stringResource(R.string.studio_close)) {
        val visual = LocalStudioVisuals.current
        val terminal = symbol == StudioSymbol.Terminal
        if (terminal) Column(Modifier.fillMaxSize().background(visual.terminal)
            .verticalScroll(scroll).padding(vertical = 16.dp)) {
            SelectionContainer {
                Text(text, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace,
                    color = visual.onTerminal))
            }
        } else Column(Modifier.fillMaxSize().padding(vertical = 16.dp)) {
            StudioArchivedMessageText(text) { part ->
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
                    StudioSelectableMessageText(remember(part) { AnnotatedString(part) }, MaterialTheme.typography.bodyLarge,
                        Modifier.fillMaxWidth(), onSelection = onSelection)
                }
            }
        }
    }
}

private val inline = Regex("`++|\\*\\*[^*\\n]+\\*\\*|(?<![\\w./-])(?:[\\w.-]++/)+[\\w.-]+\\.[a-zA-Z0-9]+").toPattern()
private val listStart = Regex("^(\\s*)[-*] ").toPattern()
private val boldReply = SpanStyle(fontWeight = FontWeight.Bold)

// Pair whole backtick runs of equal length. Index a line once, rather than
// rescanning its suffix for every unmatched delimiter.
private fun nextBacktickRuns(text: String, start: Int, end: Int): Map<Int, Int> {
    val nextByLength = mutableMapOf<Int, Int>()
    val pairs = mutableMapOf<Int, Int>()
    var i = end
    while (i > start) {
        val runEnd = i
        if (text[--i] != '`') continue
        while (i > start && text[i - 1] == '`') i--
        nextByLength.put(runEnd - i, i)?.let { pairs[i] = it }
    }
    return pairs
}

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
            var backtickRuns: Map<Int, Int>? = null
            matches.region(start, lineEnd)
            while (matches.find()) {
                val from = matches.start()
                var to = matches.end()
                var bodyStart = from
                var bodyEnd = to
                val style = when (text[from]) {
                    '`' -> {
                        val runs = backtickRuns ?: nextBacktickRuns(text, from, lineEnd).also { backtickRuns = it }
                        val close = runs[from] ?: continue // keep unmatched delimiters as literal text
                        bodyStart = to
                        bodyEnd = close
                        to = close + (to - from)
                        matches.region(to, lineEnd)
                        if (text[bodyStart] == ' ' && text[bodyEnd - 1] == ' ' &&
                            (bodyStart until bodyEnd).any { text[it] != ' ' }) {
                            bodyStart++
                            bodyEnd--
                        }
                        literal
                    }
                    '*' -> { bodyStart += 2; bodyEnd -= 2; boldReply }
                    else -> literal
                }
                styles.append(text, start, from)
                val spanStart = styles.length
                styles.append(text, bodyStart, bodyEnd)
                styles.addStyle(style, spanStart, styles.length)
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

@Composable
internal fun StudioReply(text: String) {
    val pages = remember(text) { studioArchivedReplyPages(text) }
    StudioMessageSections(text, pages.size, live = true) { section -> StudioReply(pages[section]) }
}

@Composable
internal fun StudioReply(
    blocks: List<ReplyBlock>, actions: StudioMessageUiActions? = null, allowCodeCopy: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val prose = MaterialTheme.typography.bodyLarge.copy(lineHeight = 27.sp)
    val literal = SpanStyle(fontFamily = FontFamily.Monospace, color = colors.onPrimaryContainer,
        background = colors.primaryContainer.copy(alpha = .62f))
    val content: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (block in blocks) {
                if (block.code) {
                    if (actions == null) StudioReplyCode(block, allowCodeCopy, allowSave = false)
                    else SelectionContainer { StudioReplyCode(block, allowCodeCopy, allowSave = true) }
                } else {
                    val body = remember(block.content, literal) { replyStyles(block.content, literal) }
                    if (actions == null) Text(body, style = prose)
                    else StudioSelectableMessageText(body, prose, Modifier.fillMaxWidth(),
                        onSelection = actions.selectionHandler())
                }
            }
        }
    }
    // Keep selection across prose/code on live, read-only responses; they cannot stage a draft quote.
    if (actions == null) SelectionContainer { content() } else content()
}
