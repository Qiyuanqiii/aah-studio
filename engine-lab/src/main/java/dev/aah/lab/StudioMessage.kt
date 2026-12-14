package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioPrompt(text: String) {
    val colors = MaterialTheme.colorScheme
    var reading by rememberSaveable(text) { mutableStateOf(false) }
    var clipped by remember(text) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Surface(
            modifier = Modifier.padding(start = 26.dp).widthIn(max = 520.dp),
            shape = MaterialTheme.shapes.large,
            color = colors.primaryContainer, contentColor = colors.onPrimaryContainer,
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 11.dp)) {
                SelectionContainer {
                    Text(text, style = MaterialTheme.typography.bodyLarge,
                        maxLines = 5, overflow = TextOverflow.Ellipsis,
                        onTextLayout = { clipped = it.hasVisualOverflow })
                }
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
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(vertical = 16.dp)) {
            SelectionContainer {
                Text(text, style = if (symbol == StudioSymbol.Terminal)
                    MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                    else MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

internal data class ReplyBlock(val content: String, val code: Boolean)

// Keep fenced code as literal text. No model-provided markup is run as HTML.
internal fun replyBlocks(text: String): List<ReplyBlock> = buildList {
    val lines = mutableListOf<String>()
    var code = false
    fun flush() {
        if (lines.isNotEmpty()) {
            val content = lines.joinToString("\n")
            if (code || content.isNotBlank()) add(ReplyBlock(if (code) content else content.trim('\n'), code))
            lines.clear()
        }
    }
    for (line in text.lineSequence()) {
        if (line.trimStart().startsWith("```")) {
            flush()
            code = !code
        } else lines += line
    }
    flush()
}

private val inline = Regex("`[^`\\n]+`|\\*\\*[^*\\n]+\\*\\*|(?<![\\w./-])(?:[\\w.-]++/)+[\\w.-]+\\.[a-zA-Z0-9]+")
private val listStart = Regex("^(\\s*)[-*] ")

@Composable
internal fun StudioReply(text: String) {
    val colors = MaterialTheme.colorScheme
    val literal = SpanStyle(fontFamily = FontFamily.Monospace, color = colors.onPrimaryContainer,
        background = colors.primaryContainer.copy(alpha = .62f))
    SelectionContainer {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (block in remember(text) { replyBlocks(text) }) {
                if (block.code) {
                    Box(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(colors.surfaceContainerLow)) {
                        Text(block.content, Modifier.horizontalScroll(rememberScrollState()).padding(14.dp),
                            style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                    }
                } else {
                    val body = remember(block.content, literal) {
                        buildAnnotatedString {
                            block.content.lines().forEachIndexed { index, raw ->
                                if (index != 0) append('\n')
                                val line = raw.replaceFirst(listStart, "$1•  ")
                                var offset = 0
                                for (match in inline.findAll(line)) {
                                    append(line.substring(offset, match.range.first))
                                    val value = match.value
                                    if (value.startsWith("**")) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                        append(value.removeSurrounding("**"))
                                    } else withStyle(literal) { append(value.removeSurrounding("`")) }
                                    offset = match.range.last + 1
                                }
                                append(line.substring(offset))
                            }
                        }
                    }
                    Text(body, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
