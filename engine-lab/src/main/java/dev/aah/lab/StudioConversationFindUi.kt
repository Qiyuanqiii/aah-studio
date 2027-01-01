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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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

private fun String.findQuestionPreview(): String {
    val preview = take(160)
    return if (preview.lastOrNull()?.isHighSurrogate() == true) preview.dropLast(1) else preview
}

@Composable
internal fun StudioFindDialog(
    scope: StudioTaskScope, store: StudioTaskStore, request: StudioFindRequest, close: () -> Unit,
) = key(scope, request) {
    var query by rememberSaveable { mutableStateOf(request.initialTerm) }
    var retry by remember { mutableIntStateOf(0) }
    val term = query.trim()
    var failure by remember(term, retry) { mutableIntStateOf(0) }
    val index by key(term, retry) {
        produceState<StudioFindIndex?>(null) {
            if (term.isEmpty()) return@produceState
            delay(180)
            try {
                value = withContext(Dispatchers.IO) { store.findInConversation(scope, request, term) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failure = R.string.studio_find_read_failed }
        }
    }
    var current by rememberSaveable(term, retry) { mutableIntStateOf(0) }
    val total = if (failure == 0) index?.total ?: 0 else 0
    val position = current.coerceIn(0, (total - 1).coerceAtLeast(0))
    val busy = term.isNotEmpty() && index == null && failure == 0
    ToolDialogFrame(stringResource(R.string.studio_home_search_chat), StudioSymbol.Search, close, busy = busy,
        dismissLabel = stringResource(R.string.studio_close)) {
        val focus = LocalFocusManager.current
        val field = remember { FocusRequester() }
        val colors = MaterialTheme.colorScheme
        val partialNotice = if (index?.incomplete == true) stringResource(R.string.studio_find_incomplete) else null
        fun step(delta: Int) {
            focus.clearFocus()
            if (total > 0) current = Math.floorMod(position + delta, total)
        }
        val controls: @Composable (Modifier, Modifier) -> Unit = { input, navigation ->
            LaunchedEffect(Unit) { if (query.isBlank()) field.requestFocus() }
            val hint = stringResource(R.string.studio_find_input)
            OutlinedTextField(query, { query = it }, input.focusRequester(field).semantics { contentDescription = hint },
                singleLine = true, placeholder = { Text(hint, maxLines = 1) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                trailingIcon = if (query.isEmpty()) null else ({
                    StudioIconButton(StudioSymbol.Close, stringResource(R.string.studio_find_clear),
                        onClick = { query = ""; field.requestFocus() })
                }))
            if (total > 0) Row(navigation, verticalAlignment = Alignment.CenterVertically) {
                val count = stringResource(R.string.studio_find_match_count, position + 1, total)
                val label = stringResource(R.string.studio_find_count, position + 1, total)
                if (partialNotice != null) {
                    // Keep retry in the count slot so short windows still have room for the match.
                    TextButton(onClick = { retry++ }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                        Text("$label\n${stringResource(R.string.studio_find_partial_retry)}",
                            Modifier.semantics { contentDescription = "$count\n$partialNotice" },
                            style = MaterialTheme.typography.labelMedium)
                    }
                } else Text(label, Modifier.weight(1f).semantics { contentDescription = count },
                    color = colors.primary, style = MaterialTheme.typography.labelLarge)
                IconButton(onClick = { step(-1) }, enabled = total > 1) {
                    StudioMark(StudioSymbol.Down, Modifier.rotate(180f), description = stringResource(R.string.studio_find_previous))
                }
                IconButton(onClick = { step(1) }, enabled = total > 1) {
                    StudioMark(StudioSymbol.Down, description = stringResource(R.string.studio_find_next))
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val bar = Modifier.fillMaxWidth().padding(vertical = if (maxHeight < 240.dp) 2.dp else 8.dp)
            if (maxWidth >= 560.dp) Row(bar, verticalAlignment = Alignment.CenterVertically) {
                controls(Modifier.weight(1f), Modifier.width(220.dp).padding(start = 12.dp))
            } else Column(bar) {
                controls(Modifier.fillMaxWidth(), Modifier.fillMaxWidth())
            }
        }
        when {
            failure != 0 -> TextButton(onClick = { retry++ }) { Text(stringResource(failure)) }
            term.isEmpty() -> {
                Text(stringResource(R.string.studio_find_empty), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
                Text(redactTaskText(request.question.findQuestionPreview()), Modifier.padding(top = 12.dp),
                    maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            }
            busy -> Unit
            total == 0 && partialNotice != null -> TextButton(onClick = { retry++ }) { Text(partialNotice) }
            total == 0 -> Text(stringResource(R.string.studio_find_no_results), color = colors.onSurfaceVariant)
            else -> {
                val (group, occurrence) = checkNotNull(index).position(position)
                key(term, retry, group) {
                    val match by produceState<StudioFindMessage?>(null) {
                        try {
                            value = withContext(Dispatchers.IO) { store.readFindMessage(scope, request, group, term) }
                            if (value == null) failure = R.string.studio_find_updated
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failure = R.string.studio_find_read_failed }
                    }
                    match?.let { FindMessage(it, group.fromUser, term.length, occurrence) }
                }
            }
        }
    }
}

@Composable
private fun FindMessage(message: StudioFindMessage, user: Boolean, termLength: Int, occurrence: Int) {
    val colors = MaterialTheme.colorScheme
    val window = remember(message, occurrence) { message.window(occurrence, termLength) }
    val highlight = colors.primary.copy(alpha = .22f)
    val body = remember(window, highlight) {
        buildAnnotatedString {
            append(window.text)
            val normal = SpanStyle(background = highlight, fontWeight = FontWeight.Bold)
            val selected = SpanStyle(background = Color(0xFFFFD477), color = Color(0xFF271C05), fontWeight = FontWeight.Bold)
            window.forEachHighlight(message.offsets, termLength) { start, end, active ->
                addStyle(if (active) selected else normal, start, end)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(if (user) R.string.studio_find_question else R.string.studio_find_reply),
            color = colors.primary, style = MaterialTheme.typography.titleSmall)
        if (!user) Text(message.question.findQuestionPreview(), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (window.text.length < message.text.length) Text(stringResource(R.string.studio_find_excerpt), color = colors.onSurfaceVariant,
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
