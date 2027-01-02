package dev.aah.lab

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Paint
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

private const val FOLD_AFTER = 16
private const val PREVIEW_LINES = 7
private const val PREVIEW_CHARS = 1024
private const val CODE_PAGE_CHARS = 2048

/** Cap the input before looking for lines: a single source line may occupy the whole reply. */
internal fun studioCodePreview(text: String): String? {
    if (text.length <= PREVIEW_CHARS && text.count { it == '\n' } < FOLD_AFTER) return null
    return text.take(PREVIEW_CHARS).trimEnd { it.isHighSurrogate() }
        .lineSequence().take(PREVIEW_LINES).joinToString("\n")
}

internal fun studioCodeBreaks(text: String) = studioArchivedMessageBreaks(text, CODE_PAGE_CHARS, maxLines = 256)

internal fun studioCodePageAt(breaks: List<Int>, offset: Int): Int {
    val found = breaks.binarySearch(offset)
    return (if (found >= 0) found else -found - 2).coerceIn(0, breaks.size - 2)
}

@Composable
internal fun StudioReplyCode(block: ReplyBlock, allowCopy: Boolean, allowSave: Boolean) {
    val language = remember(block) { block.codeLanguage() }
    val lines = remember(block.codeText) { StudioCodeLines(block.codeText) }
    val preview = remember(block.content) { studioCodePreview(block.content) }
    val count = lines.lineBreaks + 1
    // Keep the user's choices as streaming text grows. Never put the source in saved state.
    var wrap by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var inlineOffset by remember(block.offset) { mutableIntStateOf(block.offset) }
    val folded = !(expanded ?: (preview == null))
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val base = colors.surfaceContainerLow.copy(alpha = 1f)
    val border = colors.outlineVariant.copy(alpha = .55f)

    @Composable
    fun header(full: Boolean) {
        CodeHeader(language, count, block.codeText.takeIf { allowCopy }, wrap, { wrap = !wrap },
            folded, if (full) null else ({ expanded = folded }), full, { fullscreen = !full },
            saveBlock = block.takeIf { allowSave && allowCopy })
    }
    Column(Modifier.fillMaxWidth().clip(shape).background(base).border(1.dp, border, shape)) {
        header(false)
        if (!folded || preview != null) {
            HorizontalDivider(color = border)
            if (folded && preview != null) {
                val position = lines.cursorAt(block.offset)
                CodeLines(preview, language, wrap, position.lineBreaks + 1, continues = position.column > 1)
            } else CodePages(block, lines, language, wrap, full = false) { inlineOffset = it }
        }
        if (preview != null) {
            HorizontalDivider(color = border)
            DisableSelection {
                TextButton(onClick = { expanded = folded }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (folded) R.string.studio_reply_code_expand
                        else R.string.studio_reply_code_collapse))
                }
            }
        }
    }
    if (fullscreen) Dialog(onDismissRequest = { fullscreen = false },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(base).safeDrawingPadding()) {
            header(true)
            HorizontalDivider(color = border)
            CodePages(block, lines, language, wrap, full = true, anchor = if (folded) block.offset else inlineOffset)
        }
    }
}

@Composable
private fun CodeHeader(
    language: String, count: Int, text: String?, wrap: Boolean, toggleWrap: () -> Unit,
    folded: Boolean, toggleFold: (() -> Unit)?, full: Boolean, toggleScreen: () -> Unit,
    saveBlock: ReplyBlock?,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val label = when (language) {
        "代码" -> stringResource(R.string.studio_reply_code_generic)
        "纯文本" -> stringResource(R.string.studio_reply_code_plain_text)
        else -> language
    }
    val foldLabel = stringResource(if (folded) R.string.studio_reply_code_expand else R.string.studio_reply_code_fold)
    val copyFailure = stringResource(if (saveBlock != null) R.string.studio_reply_code_copy_failed_save
        else R.string.studio_reply_code_copy_failed)
    var copied by remember(text) { mutableStateOf(false) }
    if (copied) LaunchedEffect(Unit) { delay(1800); copied = false }
    val copy = {
        try {
            check(text != null && text.length <= 100_000)
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText(label, text))
            copied = true
        } catch (_: RuntimeException) {
            Toast.makeText(context, copyFailure, Toast.LENGTH_SHORT).show()
        }
    }
    DisableSelection {
        BoxWithConstraints(Modifier.fillMaxWidth().background(colors.surfaceContainerHigh)) {
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val savingAvailable = full && saveBlock != null
            val wide = maxWidth >= (if (savingAvailable) 530.dp else 430.dp) * scale
            val compact = maxWidth < 290.dp
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (toggleFold != null && !compact) {
                    StudioIconButton(if (folded) StudioSymbol.Chevron else StudioSymbol.Down,
                        foldLabel, onClick = toggleFold)
                } else if (full) Spacer(Modifier.width(14.dp))
                if (wide) {
                    StudioMark(StudioSymbol.Code, Modifier.size(20.dp), colors.primary)
                    Spacer(Modifier.width(8.dp))
                }
                val title = if (compact && toggleFold != null)
                    Modifier.studioControl(MaterialTheme.shapes.small, onClick = toggleFold) else Modifier
                Row(Modifier.weight(1f).then(title).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (compact && toggleFold != null) StudioMark(
                        if (folded) StudioSymbol.Chevron else StudioSymbol.Down, Modifier.size(18.dp),
                        description = foldLabel)
                    Text(label, style = MaterialTheme.typography.titleSmall, color = colors.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (wide) Text(pluralStringResource(R.plurals.studio_reply_code_lines, count, count),
                        Modifier.padding(start = 12.dp),
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                val tint = if (wrap) colors.primary else colors.onSurfaceVariant
                val wrapLabel = stringResource(when {
                    wide && wrap -> R.string.studio_reply_code_unwrap_short
                    wide -> R.string.studio_reply_code_wrap_short
                    wrap -> R.string.studio_reply_code_unwrap
                    else -> R.string.studio_reply_code_wrap
                })
                if (wide) TextButton(onClick = toggleWrap, modifier = Modifier.widthIn(min = 112.dp * scale)) {
                    StudioMark(StudioSymbol.Wrap, Modifier.size(18.dp), tint)
                    Spacer(Modifier.width(6.dp))
                    Text(wrapLabel, color = tint)
                } else StudioIconButton(StudioSymbol.Wrap, wrapLabel,
                    tint = tint, fill = if (wrap) colors.primaryContainer else Color.Transparent, onClick = toggleWrap)
                val symbol = if (copied) StudioSymbol.Check else StudioSymbol.Copy
                val copyLabel = stringResource(when {
                    copied -> R.string.studio_reply_code_copied
                    wide -> R.string.studio_reply_code_copy_short
                    else -> R.string.studio_reply_code_copy
                })
                if (text != null && wide) TextButton(onClick = copy, modifier = Modifier.widthIn(min = 96.dp * scale)) {
                    StudioMark(symbol, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(copyLabel)
                } else if (text != null) StudioIconButton(symbol, copyLabel, onClick = copy)
                if (full && saveBlock != null) StudioCodeSaveAction(saveBlock, wide)
                if (!compact) VerticalDivider(Modifier.height(18.dp).padding(horizontal = 4.dp))
                StudioIconButton(if (full) StudioSymbol.Close else StudioSymbol.Fullscreen,
                    stringResource(if (full) R.string.studio_reply_code_exit_fullscreen
                        else R.string.studio_reply_code_fullscreen),
                    onClick = toggleScreen)
            }
        }
    }
}

@Composable
private fun ColumnScope.CodePages(
    block: ReplyBlock, lines: StudioCodeLines, language: String, wrap: Boolean, full: Boolean,
    anchor: Int = 0, onVisible: ((Int) -> Unit)? = null,
) {
    val text = if (full) block.codeText else block.content
    val breaks = remember(text) { studioCodeBreaks(text) }
    val initial = if (full) studioCodePageAt(breaks, anchor) else 0
    StudioMessageSections(text, breaks.lastIndex, initialPage = initial, code = true) { page ->
        val start = (if (full) 0 else block.offset) + breaks[page]
        if (onVisible != null) SideEffect { onVisible(start) }
        val position = lines.cursorAt(start)
        val section = text.substring(breaks[page], breaks[page + 1])
        // Keep the newline selectable. A trailing empty visual row belongs to the next page.
        val trailingRow = start + section.length < lines.text.length && section.endsWith('\n')
        @Composable fun pageText() {
            CodeLines(section, language, wrap, position.lineBreaks + 1,
                continues = position.column > 1, hideLastNumber = trailingRow)
        }
        if (full) {
            SelectionContainer(Modifier.fillMaxWidth().weight(1f)) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    pageText()
                }
            }
        } else pageText()
    }
}

@Composable
private fun CodeLines(
    text: String, language: String, wrap: Boolean, first: Int,
    continues: Boolean = false, hideLastNumber: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < .45f
    val code = remember(text, language, dark) {
        if (dark) replyCodeText(text, language, Color(0xFFC7ADFF), Color(0xFF89DFBF), Color(0xFF9AA9BC))
        else replyCodeText(text, language, Color(0xFF6834AF), Color(0xFF00694E), Color(0xFF576679))
    }
    val density = LocalDensity.current
    val paint = remember(density, colors) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = with(density) { 12.sp.toPx() }
            textAlign = Paint.Align.RIGHT
            color = colors.onSurfaceVariant.copy(alpha = .78f).toArgb()
        }
    }
    val index = remember(text) { StudioCodeLines(text) }
    val width = with(density) { paint.measureText((first + index.lineBreaks).toString()).toDp() + 22.dp }
    var layout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        val scroll = rememberScrollState()
        Text(code, Modifier.fillMaxWidth().padding(start = width + 12.dp, end = 12.dp)
            .then(if (wrap) Modifier else Modifier.horizontalScroll(scroll)),
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace,
                textDirection = TextDirection.Ltr, lineHeight = 22.sp, letterSpacing = 0.sp),
            color = colors.onSurface, softWrap = wrap, onTextLayout = { layout = it })
        Canvas(Modifier.matchParentSize()) {
            val result = layout ?: return@Canvas
            val x = width.toPx()
            drawLine(colors.outlineVariant.copy(alpha = .65f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
            forEachStudioGutterLabel(index, result.lineCount, first, 0f, size.height,
                result::getLineBaseline, result::getLineStart) { line, y ->
                if ((!continues || line != first) && (!hideLastNumber || line != first + index.lineBreaks)) {
                    drawContext.canvas.nativeCanvas.drawText(line.toString(), x - 10.dp.toPx(), y, paint)
                }
            }
        }
    }
}
