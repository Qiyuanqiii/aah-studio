package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun StudioFindDialog(
    scope: StudioTaskScope, store: StudioTaskStore, request: StudioFindRequest, close: () -> Unit,
) = key(request) {
    var query by rememberSaveable { mutableStateOf(request.initialTerm) }
    var retry by remember { mutableIntStateOf(0) }
    val term = query.trim()
    var failure by remember(term, retry) { mutableStateOf(false) }
    val index by key(term, retry) {
        produceState<StudioFindIndex?>(null) {
            if (term.isEmpty()) return@produceState
            delay(180)
            try {
                value = withContext(Dispatchers.IO) { store.findInConversation(scope, request, term) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failure = true }
        }
    }
    var current by rememberSaveable(term, retry) { mutableIntStateOf(0) }
    val total = index?.total ?: 0
    val position = current.coerceIn(0, (total - 1).coerceAtLeast(0))
    val busy = term.isNotEmpty() && index == null && !failure
    ToolDialogFrame("搜索当前对话", StudioSymbol.Search, close, busy = busy) {
        val focus = LocalFocusManager.current
        val field = remember { FocusRequester() }
        val colors = MaterialTheme.colorScheme
        LaunchedEffect(Unit) { if (query.isBlank()) field.requestFocus() }
        fun step(delta: Int) {
            focus.clearFocus()
            if (total > 0) current = (position + delta + total) % total
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, { query = it }, Modifier.weight(1f).focusRequester(field),
                singleLine = true, placeholder = { Text("输入关键词", maxLines = 1) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                trailingIcon = if (query.isEmpty()) null else ({
                    StudioIconButton(StudioSymbol.Close, "清空搜索", onClick = { query = ""; field.requestFocus() })
                }))
            if (total > 0) {
                Text("" + (position + 1) + " / " + total, Modifier.padding(start = 12.dp, end = 4.dp),
                    color = colors.primary, style = MaterialTheme.typography.labelLarge)
                IconButton(onClick = { step(-1) }, enabled = total > 1) {
                    StudioMark(StudioSymbol.Down, Modifier.rotate(180f), description = "上一处")
                }
                IconButton(onClick = { step(1) }, enabled = total > 1) {
                    StudioMark(StudioSymbol.Down, description = "下一处")
                }
            }
        }
        when {
            failure -> TextButton(onClick = { retry++ }) { Text("读取失败，点此重试") }
            term.isEmpty() -> {
                Text("搜索这段对话中的提问和 AAH 回复", color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
                Text(redactTaskText(request.question).take(160), Modifier.padding(top = 12.dp),
                    maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            }
            busy -> Unit
            total == 0 -> Text("当前对话中没有匹配的内容", color = colors.onSurfaceVariant)
            else -> {
                val (group, occurrence) = checkNotNull(index).position(position)
                key(term, retry, group) {
                    val match by produceState<StudioConversationTurn?>(null) {
                        try {
                            value = withContext(Dispatchers.IO) { store.readFindTurn(scope, request, group) }
                            if (value == null) failure = true
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failure = true }
                    }
                    match?.let { turn ->
                        val text = if (group.fromUser) turn.task else turn.reply.orEmpty()
                        val offsets = remember(text, term) { studioFindOffsets(text, term).toList() }
                        if (offsets.size != group.count) {
                            TextButton(onClick = { retry++ }) { Text("消息已更新，重新搜索") }
                        } else {
                            FindMessage(turn, group.fromUser, text, term, offsets, occurrence)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FindMessage(
    turn: StudioConversationTurn, user: Boolean, text: String, term: String, offsets: List<Int>, occurrence: Int,
) {
    val colors = MaterialTheme.colorScheme
    val window = remember(text, occurrence) { studioFindWindow(text, offsets[occurrence], term.length) }
    val highlight = colors.primary.copy(alpha = .22f)
    val body = remember(window, highlight) {
        buildAnnotatedString {
            append(window.text)
            val normal = SpanStyle(background = highlight, fontWeight = FontWeight.Bold)
            val selected = SpanStyle(background = Color(0xFFFFD477), color = Color(0xFF271C05), fontWeight = FontWeight.Bold)
            for (offset in offsets) {
                val start = offset - window.start
                if (start < 0) continue
                if (start + term.length > length) break
                addStyle(if (start == window.selected) selected else normal, start, start + term.length)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (user) "我的提问" else "AAH 回复", color = colors.primary, style = MaterialTheme.typography.titleSmall)
        if (!user) Text(turn.task, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (window.text.length < text.length) Text("节选", color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium)
    }
    Surface(Modifier.fillMaxWidth().padding(bottom = 16.dp), shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerLow, contentColor = colors.onSurface) {
        val scroll = rememberScrollState()
        var top by remember(body) { mutableIntStateOf(-1) }
        LaunchedEffect(top, scroll.viewportSize, body) {
            if (top >= 0 && scroll.viewportSize > 0) scroll.scrollTo((top - scroll.viewportSize / 3).coerceAtLeast(0))
        }
        SelectionContainer {
            Text(body, Modifier.verticalScroll(scroll).padding(16.dp), style = MaterialTheme.typography.bodyLarge,
                onTextLayout = { layout -> top = layout.getLineTop(layout.getLineForOffset(window.selected)).toInt() })
        }
    }
}
