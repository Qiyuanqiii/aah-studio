package dev.aah.lab

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun promptTemplateSummary(body: String, fields: Int) = with(MaterialTheme.colorScheme) {
    val style = SpanStyle(background = primaryContainer, color = onPrimaryContainer, fontWeight = FontWeight.Medium)
    remember(body, style) {
        buildAnnotatedString {
            if (fields == 0) append(body)
            else {
                var start = 0
                for (slot in StudioPromptTemplate(body).slots) {
                    append(body, start, slot.range.first)
                    val from = length
                    append("{{" + slot.name + "}}")
                    addStyle(style, from, length)
                    start = slot.range.last + 1
                }
                append(body, start, body.length)
            }
        }
    }
}

private enum class InsertionError { POSITION, LENGTH }

// Check the two neighbors that will remain after replacing the selection. They determine
// whether the template parser would treat the new token as literal text.
private fun promptInsertionError(body: String, selection: TextRange, token: String?): InsertionError? {
    val start = selection.min
    val end = selection.max
    fun splitsPair(at: Int) = at > 0 && at < body.length && Character.isSurrogatePair(body[at - 1], body[at])
    if (end > body.length || splitsPair(start) || splitsPair(end)) return InsertionError.POSITION
    val left = body.getOrNull(start - 1)
    if (left == '$' || left == '{' || body.getOrNull(end) == '}') return InsertionError.POSITION
    if (token != null && body.length - selection.length > EngineSession.MAX_TASK_TEXT - token.length)
        return InsertionError.LENGTH
    return null
}

internal fun insertStudioPromptToken(body: String, selection: TextRange, token: String): TextFieldValue? {
    if (promptInsertionError(body, selection, token) != null) return null
    val next = body.replaceRange(selection.min, selection.max, token)
    return TextFieldValue(next, TextRange(selection.min + token.length))
}

@Composable
internal fun StudioPromptBodyEditor(
    body: String, enabled: Boolean, onChange: (String) -> Unit, onExample: () -> Unit,
) {
    var field by remember { mutableStateOf(TextFieldValue(body, TextRange(body.length))) }
    val current = if (field.text == body) field else TextFieldValue(body, TextRange(body.length))
    // Restore just the selection while the dialog is open, without saving another copy of the body.
    var insertion by rememberSaveable { mutableStateOf<IntArray?>(null) }
    val count = remember(body) { StudioPromptTemplate(body).defaults.size }
    val limit = EngineSession.MAX_TASK_TEXT
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        StudioToolAction(StudioSymbol.Brackets, stringResource(R.string.studio_template_add_variable), enabled) {
            insertion = intArrayOf(current.selection.start, current.selection.end)
        }
        Spacer(Modifier.weight(1f))
        if (body.isEmpty()) TextButton(onClick = onExample, enabled = enabled) { Text(stringResource(R.string.studio_template_example)) }
        else if (count > 0) Text(stringResource(R.string.studio_template_variable_count, count), style = MaterialTheme.typography.labelLarge)
    }
    OutlinedTextField(current, {
        field = it
        if (it.text != body) onChange(it.text)
    }, Modifier.fillMaxWidth(), enabled = enabled, label = { Text(stringResource(R.string.studio_template_body)) },
        placeholder = { Text(stringResource(R.string.studio_template_placeholder)) },
        minLines = 4, maxLines = 10, isError = body.length > limit,
        supportingText = { Text(stringResource(R.string.studio_template_length, body.length, limit)) })
    insertion?.let { (start, end) ->
        val selection = TextRange(start, end)
        var name by rememberSaveable { mutableStateOf("") }
        var initial by rememberSaveable { mutableStateOf("") }
        val token = studioPromptToken(name, initial)
        val error = promptInsertionError(body, selection, token)
        StudioAlertDialog(
            onDismissRequest = { insertion = null },
            title = { Text(stringResource(R.string.studio_template_add_variable)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.studio_template_variable)) }, placeholder = { Text(stringResource(R.string.studio_template_variable_example)) })
                    OutlinedTextField(initial, { initial = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.studio_template_default)) }, placeholder = { Text(stringResource(R.string.studio_template_default_example)) })
                    when {
                        error == InsertionError.POSITION -> Text(stringResource(R.string.studio_template_position_error),
                            color = MaterialTheme.colorScheme.error)
                        error == InsertionError.LENGTH -> Text(stringResource(R.string.studio_template_variable_size_error, limit),
                            color = MaterialTheme.colorScheme.error)
                        name.isBlank() -> Text(stringResource(R.string.studio_template_repeat_hint))
                        studioPromptToken(name, "") == null -> Text(stringResource(R.string.studio_template_name_hint))
                        token == null -> Text(stringResource(R.string.studio_template_default_hint))
                        else -> Text(token, color = MaterialTheme.colorScheme.primary)
                    }
                }
            },
            dismissButton = { TextButton(onClick = { insertion = null }) { Text(stringResource(R.string.studio_cancel)) } },
            confirmButton = {
                TextButton(enabled = token != null && error == null, onClick = {
                    val value = token ?: return@TextButton
                    val next = insertStudioPromptToken(body, selection, value) ?: return@TextButton
                    field = next
                    onChange(next.text)
                    insertion = null
                }) { Text(stringResource(R.string.studio_template_insert_variable)) }
            },
        )
    }
}

private val fieldSaver = mapSaver(
    save = { values: androidx.compose.runtime.snapshots.SnapshotStateMap<String, String> -> values.toMap() },
    restore = { saved -> saved.mapValues { it.value as String }.toList().toMutableStateMap() },
)

@Composable
internal fun StudioPromptForm(
    prompt: StudioSavedPrompt, draft: String, onBack: () -> Unit, onDismiss: () -> Unit, onInsert: (String) -> Unit,
) {
    val template = remember(prompt.body) { StudioPromptTemplate(prompt.body) }
    val fields = remember(template) { template.defaults.keys.toList() }
    val values = rememberSaveable(prompt.id, prompt.body, saver = fieldSaver) {
        template.defaults.toList().toMutableStateMap()
    }
    val snapshot = values.toMap()
    val filled = remember(template, snapshot) { template.render(snapshot) }
    val missing = fields.count { values[it].isNullOrBlank() }
    val next = filled?.let { appendStudioPrompt(draft, it.text) }
    val original = remember(prompt.body, draft) { appendStudioPrompt(draft, prompt.body) }
    val colors = MaterialTheme.colorScheme
    ToolDialogFrame("填写模板变量", StudioSymbol.Brackets, onDismiss, onBack = onBack, onRequestDismiss = onBack) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val split = maxWidth >= 620.dp
            Row(Modifier.fillMaxSize().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        Text(prompt.title, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                            overflow = TextOverflow.Ellipsis)
                        Text("已填写 " + (fields.size - missing) + " / " + fields.size + " · 仅用于本次插入",
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    items(fields, key = { it }) { name ->
                        OutlinedTextField(values[name].orEmpty(), { values[name] = it },
                            modifier = Modifier.fillMaxWidth(), maxLines = 4,
                            label = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            placeholder = { Text("请输入" + name) },
                            trailingIcon = if (values[name].isNullOrEmpty()) null else ({
                                StudioIconButton(StudioSymbol.Close, "清空" + name, onClick = { values[name] = "" })
                            }))
                    }
                    if (!split) item { PromptPreview(filled, Modifier.fillMaxWidth().heightIn(max = 360.dp)) }
                }
                if (split) PromptPreview(filled, Modifier.weight(1f).fillMaxHeight())
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
        if (next == null || missing > 0 || draft.isNotEmpty()) {
            val hint = when {
                next == null -> "插入后超过 " + EngineSession.MAX_TASK_TEXT + " 字，请缩短内容。"
                missing > 0 -> "还有 $missing 个变量待填写"
                else -> "将追加到已有草稿末尾"
            }
            Text(hint, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall,
                color = if (next == null) colors.error else colors.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = original != null, onClick = { original?.let(onInsert) }) { Text("按原文插入") }
            Spacer(Modifier.weight(1f))
            StudioButton(enabled = missing == 0 && next != null, onClick = { next?.let(onInsert) }) {
                Text("插入草稿")
            }
        }
    }
}

@Composable
private fun PromptPreview(filled: StudioFilledPrompt?, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier, shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StudioMark(StudioSymbol.Eye, Modifier.size(20.dp), colors.primary)
                Text("实时预览", style = MaterialTheme.typography.titleSmall)
            }
            Spacer(Modifier.height(12.dp))
            if (filled == null) Text("内容过长，无法预览", color = colors.error)
            else {
                val style = SpanStyle(color = colors.onPrimaryContainer, background = colors.primaryContainer,
                    fontWeight = FontWeight.SemiBold)
                val text = remember(filled, style) {
                    buildAnnotatedString {
                        append(filled.text)
                        filled.substitutions.forEach { addStyle(style, it.first, it.last + 1) }
                    }
                }
                Text(text, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
