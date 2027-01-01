package dev.aah.lab

import android.content.ContentResolver
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PromptTransferIssue.messageRes: Int
    get() = when (this) {
        PromptTransferIssue.TITLE -> R.string.studio_transfer_invalid_title
        PromptTransferIssue.CATEGORY -> R.string.studio_transfer_invalid_category
        PromptTransferIssue.BODY -> R.string.studio_transfer_invalid_body
        PromptTransferIssue.ENCODING -> R.string.studio_transfer_invalid_encoding
        PromptTransferIssue.COUNT -> R.string.studio_transfer_count_limit
        PromptTransferIssue.SIZE -> R.string.studio_transfer_size_limit
        PromptTransferIssue.FORMAT -> R.string.studio_transfer_format_error
    }

@Composable
private fun transferMessage(res: Int): String = when (res) {
    R.string.studio_transfer_invalid_title -> stringResource(res, MAX_PROMPT_TRANSFER_TITLE)
    R.string.studio_transfer_invalid_category -> stringResource(res, MAX_PROMPT_TRANSFER_CATEGORY)
    R.string.studio_transfer_invalid_body -> stringResource(res, EngineSession.MAX_TASK_TEXT)
    R.string.studio_transfer_count_limit -> stringResource(res, MAX_PROMPT_TRANSFER_ENTRIES)
    else -> stringResource(res)
}

@Composable
internal fun StudioPromptTransferDialog(
    current: List<StudioSavedPrompt>, saving: Boolean, saveError: String,
    onBack: () -> Unit, onImport: (List<StudioSavedPrompt>) -> Unit,
) {
    val context = LocalContext.current
    val resources by rememberUpdatedState(LocalResources.current)
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<PromptImport?>(null) }
    var pending by remember { mutableStateOf<ByteArray?>(null) }
    var working by remember { mutableStateOf(false) }
    var errorRes by remember { mutableIntStateOf(0) }
    val busy = working || saving
    val incoming = preview
    val rows = incoming?.additions ?: current
    val eligibility = remember(rows) { promptExportEligibility(rows) }
    val available = eligibility.availableIds
    var selected by remember(rows) { mutableStateOf(emptySet<String>()) }
    val tooMany = selected.size > MAX_PROMPT_TRANSFER_ENTRIES

    fun select(ids: Set<String>) {
        selected = ids
        errorRes = 0
    }

    fun runTransfer(failure: Int, action: suspend () -> Unit) {
        working = true
        errorRes = 0
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: PromptFileError) { errorRes = e.issue.messageRes }
            catch (_: Exception) { errorRes = failure }
            finally { working = false }
        }
    }

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        preview = null
        runTransfer(R.string.studio_transfer_read_error) {
            preview = withContext(Dispatchers.IO) {
                require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                checkNotNull(resolver.openInputStream(uri)).use { importPrompts(it, current) }
            }
        }
    }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        val bytes = pending
        pending = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (bytes == null) {
            errorRes = R.string.studio_transfer_interrupted
            return@rememberLauncherForActivityResult
        }
        runTransfer(R.string.studio_transfer_save_error) {
            withContext(Dispatchers.IO) {
                require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
            }
            val done = resources.getQuantityString(R.plurals.studio_transfer_exported, selected.size, selected.size)
            Toast.makeText(context, done, Toast.LENGTH_SHORT).show()
            onBack()
        }
    }

    ToolDialogFrame(
        stringResource(if (incoming == null) R.string.studio_transfer_title else R.string.studio_transfer_preview),
        StudioSymbol.Files, onDismiss = onBack, onBack = onBack, busy = busy,
        navigationBackLabel = stringResource(R.string.studio_message_save_back),
        dismissLabel = stringResource(R.string.studio_close),
        dismissEnabled = !busy, backEnabled = !busy, onRequestDismiss = { if (!busy) onBack() },
    ) {
        val colors = MaterialTheme.colorScheme
        key(incoming) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 6.dp)) {
                item {
                    val summary = if (incoming == null) stringResource(R.string.studio_transfer_hint)
                    else stringResource(R.string.studio_transfer_summary, rows.size,
                        pluralStringResource(R.plurals.studio_transfer_skipped, incoming.skipped, incoming.skipped))
                    Text(summary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    StudioToolAction(StudioSymbol.FolderOpen, stringResource(
                        if (incoming == null) R.string.studio_transfer_open else R.string.studio_transfer_reopen), !busy) {
                        runTransfer(R.string.studio_transfer_picker_error) {
                            open.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                        }
                    }
                    if (rows.isEmpty()) {
                        Text(stringResource(if (incoming == null) R.string.studio_transfer_empty else R.string.studio_transfer_duplicates))
                    } else {
                        Text(stringResource(if (incoming == null) R.string.studio_transfer_plaintext else R.string.studio_transfer_review),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
                val blocked = eligibility.issues.size
                if (blocked > 0) item {
                    Text(pluralStringResource(R.plurals.studio_transfer_blocked, blocked, blocked),
                        style = MaterialTheme.typography.bodyMedium, color = colors.error)
                }
                items(rows, key = { it.id }) { item ->
                    val issue = eligibility.issues[item.id]
                    PromptTransferRow(item, issue, item.id in selected, !busy && issue == null) {
                        select(if (it) selected + item.id else selected - item.id)
                    }
                }
            }
        }
        val message = when {
            errorRes != 0 -> transferMessage(errorRes)
            tooMany -> transferMessage(R.string.studio_transfer_count_limit)
            else -> saveError
        }
        if (message.isNotEmpty()) Text(message, color = colors.error, style = MaterialTheme.typography.bodySmall)
        if (rows.isNotEmpty()) {
            HorizontalDivider(color = colors.outlineVariant)
            FlowRow(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                val all = available.isNotEmpty() && selected.size == available.size
                TextButton(enabled = !busy && available.isNotEmpty(),
                    onClick = { select(if (all) emptySet() else available) }) {
                    Text(stringResource(when {
                        all -> R.string.studio_transfer_deselect
                        incoming == null -> R.string.studio_transfer_select_exportable
                        else -> R.string.studio_message_selection_select_all
                    }))
                }
                Text(stringResource(R.string.studio_transfer_selected, selected.size, available.size),
                    Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelLarge)
                StudioButton(enabled = !busy && selected.isNotEmpty() && !tooMany, onClick = {
                    val chosen = rows.filter { it.id in selected }
                    if (incoming != null) onImport(chosen)
                    else runTransfer(R.string.studio_transfer_export_error) {
                        pending = withContext(Dispatchers.IO) { exportPrompts(chosen) }
                        create.launch("AAH-prompts.json")
                    }
                }) { Text(stringResource(if (incoming == null) R.string.studio_transfer_export else R.string.studio_transfer_import)) }
            }
        }
    }
}

@Composable
private fun PromptTransferRow(
    item: StudioSavedPrompt, issue: PromptTransferIssue?, checked: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.large,
        color = if (checked) colors.secondaryContainer else colors.surfaceContainerLow,
        border = BorderStroke(1.dp, if (checked) colors.primary else colors.outlineVariant)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).toggleable(checked, enabled, Role.Checkbox, onValueChange = onToggle)
                .padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Checkbox(checked, onCheckedChange = null, enabled = enabled)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (item.starred) StudioMark(StudioSymbol.StarFilled, Modifier.size(16.dp), colors.primary,
                            stringResource(R.string.studio_transfer_starred))
                        Text(item.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                            maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                        if (!expanded && item.category.isNotEmpty()) Text(item.category, Modifier.widthIn(max = 90.dp),
                            color = colors.primary, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (expanded && item.category.isNotEmpty()) Text(item.category,
                        color = colors.primary, style = MaterialTheme.typography.labelMedium)
                    if (issue != null) Text(transferMessage(issue.messageRes), color = colors.error,
                        style = MaterialTheme.typography.bodySmall)
                    Text(item.body, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                }
            }
            StudioIconButton(if (expanded) StudioSymbol.Close else StudioSymbol.Eye,
                stringResource(if (expanded) R.string.studio_transfer_collapse else R.string.studio_transfer_expand, item.title),
                onClick = { expanded = !expanded })
        }
    }
}
