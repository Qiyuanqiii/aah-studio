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

private val codeToken = Regex(
    """//[^\n]*|"(?:\\.|[^"\\\n])*+"|'[^'\n]*'|</?[\w:-]+|\b(?:class|object|interface|fun|val|var|private|public|internal|protected|static|final|override|import|package|return|if|else|when|for|while|try|catch|new|void|int|true|false|null|suspend|data|typealias|enum|const|is|as|by|in|this|throw|[0-9]+)\b"""
)

private val markupToken = Regex("""<!--[\s\S]*?-->|"(?:[^"]*)"|'[^']*'|</?[\w:-]+""")

internal fun highlightedCode(content: String, keyword: Color, string: Color, comment: Color, markup: Boolean = false): AnnotatedString {
    val result = AnnotatedString.Builder(content)
    // Keep large, minified documents editable without creating thousands of spans per keystroke.
    if (content.length <= 65_536) {
        val pattern = if (markup) markupToken else codeToken
        for (token in pattern.findAll(content)) {
            val color = if (token.value.startsWith("<!--")) comment else when (token.value.first()) {
                '/' -> comment
                '"', '\'' -> string
                else -> keyword
            }
            result.addStyle(SpanStyle(color = color), token.range.first, token.range.last + 1)
        }
    }
    return result.toAnnotatedString()
}

internal fun indentCode(value: TextFieldValue, remove: Boolean): TextFieldValue {
    val text = value.text
    val first = text.lastIndexOf('\n', value.selection.min - 1) + 1
    val last = if (value.selection.collapsed) first else (value.selection.max - 1).coerceAtLeast(first)
    val end = text.indexOf('\n', last).let { if (it < 0) text.length else it }
    val lines = text.substring(first, end).split('\n')
    var delta = 0
    var firstDelta = 0
    val result = lines.mapIndexed { index, line ->
        val next = when {
            !remove -> "    $line"
            line.startsWith('\t') -> line.drop(1)
            else -> line.drop(line.take(4).takeWhile { it == ' ' }.length)
        }
        delta += next.length - line.length
        if (index == 0) firstDelta = delta
        next
    }.joinToString("\n")
    val from = maxOf(first, value.selection.min + firstDelta)
    val to = maxOf(from, value.selection.max + delta)
    return TextFieldValue(text.replaceRange(first, end, result),
        if (value.selection.reversed) TextRange(to, from) else TextRange(from, to))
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
    val dark = colors.surface.red < .5f
    val transform = remember(colors, path) {
        val extension = path.substringAfterLast('.').lowercase()
        if (extension in setOf("kt", "kts", "java", "xml", "svg", "json", "gradle")) {
            VisualTransformation { value ->
                TransformedText(highlightedCode(value.text, colors.primary,
                    Color(if (dark) 0xFFFFBF9B else 0xFF994220), colors.onSurfaceVariant,
                    markup = extension == "xml" || extension == "svg"), OffsetMapping.Identity)
            }
        } else VisualTransformation.None
    }
    var value by remember(path, firstLine) { mutableStateOf(TextFieldValue(content)) }
    val field = if (value.text == content) value else TextFieldValue(content)
    fun update(next: TextFieldValue) {
        value = next
        if (enabled && editable && next.text != content) onChange(next.text)
    }
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val linePaint = remember(colors, density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = with(density) { 11.sp.toPx() }
            textAlign = Paint.Align.RIGHT
            color = colors.onSurfaceVariant.toArgb()
        }
    }
    val gutter = with(density) {
        (linePaint.measureText((firstLine + content.count { it == '\n' }).toString()).toDp() + 22.dp).coerceAtLeast(38.dp)
    }
    Column(modifier.clip(MaterialTheme.shapes.medium).background(colors.surfaceContainerLow)) {
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(vertical = 12.dp)) {
            BasicTextField(
                value = field, onValueChange = ::update, enabled = enabled, readOnly = !editable,
                modifier = Modifier.fillMaxWidth().padding(start = gutter, end = 10.dp)
                    .semantics { contentDescription = "文件内容" },
                cursorBrush = SolidColor(colors.primary), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, color = colors.onSurface),
                visualTransformation = transform, onTextLayout = { layout = it },
            )
            // Draw in the same scroll container as the field, skipping wrapped continuations.
            Canvas(Modifier.matchParentSize()) {
                val lines = layout ?: return@Canvas
                val text = lines.layoutInput.text.text
                val bottom = scroll.value + scroll.viewportSize
                var logical = firstLine
                for (i in 0 until lines.lineCount) {
                    val y = lines.getLineBaseline(i)
                    if (y > bottom) break
                    val offset = lines.getLineStart(i)
                    if (offset > 0 && text[offset - 1] != '\n') continue
                    if (y >= scroll.value - 14.sp.toPx()) {
                        drawContext.canvas.nativeCanvas.drawText(logical.toString(), gutter.toPx() - 12.dp.toPx(), y, linePaint)
                    }
                    logical++
                }
            }
        }
        if (editable) Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(enabled = enabled, onClick = { update(indentCode(field, false)) }) { Text("缩进") }
            TextButton(enabled = enabled, onClick = { update(indentCode(field, true)) }) { Text("减少缩进") }
            val cursor = field.selection.start
            val line = firstLine + content.take(cursor).count { it == '\n' }
            val column = cursor - content.lastIndexOf('\n', cursor - 1)
            Text("第 $line 行，第 $column 列",
                Modifier.padding(end = 8.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}
