package dev.aah.lab

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun DraftBoxAction(count: Int, enabled: Boolean, onClick: () -> Unit) {
    val label = if (count == 0) "草稿箱" else "草稿箱 · $count"
    if (LocalConfiguration.current.screenWidthDp / LocalDensity.current.fontScale >= 520) {
        StudioToolAction(StudioSymbol.Edit, label, enabled, action = onClick)
    } else {
        StudioIconButton(StudioSymbol.Edit, label, enabled = enabled, onClick = onClick)
    }
}

@Composable
internal fun StudioDraftBoxDialog(
    drafts: StudioDrafts, namespace: String, sessions: List<StudioTaskSummary>, selected: String?,
    busy: Boolean, error: String, onBack: () -> Unit, onClose: () -> Unit, onRestore: () -> Unit,
    onContinue: (String?) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<DraftBoxEntry?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    val entries = remember(namespace, sessions, revision) { drafts.entriesFor(namespace, sessions) }
    val term = query.trim()
    val results = remember(entries, term) { entries.filter { it.matches(term) } }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    fun clear(entry: DraftBoxEntry) {
        confirm = null
        val previous = drafts[entry.key]
        drafts[entry.key] = StudioDraft()
        revision++
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val result = snackbar.showSnackbar("已清空草稿", actionLabel = "撤销", duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed && drafts.restoreIfEmpty(entry.key, previous)) {
                revision++
                // A queue refresh during the snackbar may have dropped this session from the draft list.
                onRestore()
            }
        }
    }

    ToolDialogFrame("草稿箱 · ${entries.size}", StudioSymbol.Edit, onClose, busy = busy,
        onBack = onBack, backEnabled = !busy, dismissEnabled = !busy,
        onRequestDismiss = { if (!busy) onBack() }) {
        val focus = LocalFocusManager.current
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(vertical = 10.dp),
            singleLine = true, label = { Text("搜索标题、草稿或引用") },
            leadingIcon = { StudioMark(StudioSymbol.Search, Modifier.size(20.dp)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            trailingIcon = if (query.isEmpty()) null else ({
                StudioIconButton(StudioSymbol.Close, "清空搜索", onClick = { query = "" })
            }))
        if (error.isNotBlank()) Text(error, color = colors.error)
        if (results.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(if (entries.isEmpty()) "当前工作区还没有草稿" else "没有找到匹配的草稿",
                    color = colors.onSurfaceVariant)
            }
        } else key(term) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 12.dp)) {
                items(results, key = { it.key }) { entry ->
                    DraftBoxCard(entry, term, selected == entry.sessionId, !busy,
                        onOpen = { onContinue(entry.sessionId) },
                        onClear = { focus.clearFocus(); confirm = entry })
                }
            }
        }
        SnackbarHost(snackbar, Modifier.fillMaxWidth().padding(bottom = 8.dp))
    }

    confirm?.let { entry ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("清空这条草稿？") },
            text = { Text("将移除「${entry.title}」中未发送的文字和引用，保留对话记录。") },
            confirmButton = {
                TextButton(onClick = { clear(entry) }) { Text("清空", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } })
    }
}

@Composable
private fun DraftBoxCard(
    entry: DraftBoxEntry, term: String, current: Boolean, enabled: Boolean, onOpen: () -> Unit, onClear: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    fun preview(text: String) = buildAnnotatedString {
        val index = text.indexOf(term, ignoreCase = true)
        val snippet = conversationSnippet(text, index.coerceAtLeast(0), if (index < 0) 0 else term.length)
        append(snippet)
        val hit = snippet.indexOf(term, ignoreCase = true)
        if (term.isNotEmpty() && hit >= 0) addStyle(
            SpanStyle(background = Color(0xFFFFD477), color = Color(0xFF271C05),
                fontWeight = FontWeight.Bold), hit, hit + term.length)
    }
    Surface(onClick = onOpen, enabled = enabled, shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerLow, border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 2.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StudioMark(StudioSymbol.Chat, Modifier.size(18.dp), colors.primary)
                Text(preview(entry.title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (current) Text("当前对话", style = MaterialTheme.typography.labelMedium, color = colors.primary)
            }
            entry.quote?.let { quote ->
                Surface(color = colors.surfaceContainerHigh, shape = MaterialTheme.shapes.small) {
                    Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StudioMark(StudioSymbol.Quote, Modifier.size(16.dp), colors.onSurfaceVariant)
                        Text(stringResource(R.string.studio_quote_header, quote.displayAuthor()), style = MaterialTheme.typography.labelMedium)
                        Text(preview(quote.text), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (entry.text.isNotBlank()) Text(preview(entry.text), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(enabled = enabled, onClick = onClear) { Text("清空草稿", color = colors.error) }
                Spacer(Modifier.weight(1f))
                StudioToolAction(StudioSymbol.Edit, "继续编辑", enabled, action = onOpen)
            }
        }
    }
}
