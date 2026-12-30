package dev.aah.lab

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun Modifier.messageMenu(open: () -> Unit): Modifier {
    val current by rememberUpdatedState(open)
    val haptics = LocalHapticFeedback.current
    val actionLabel = stringResource(R.string.studio_message_actions)
    return semantics(mergeDescendants = true) {
        onLongClick(actionLabel) { current(); true }
    }.pointerInput(Unit) {
        detectTapGestures(onLongPress = {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            current()
        })
    }
}

@Composable
internal fun StudioMessage.displayAuthor(): String = if (fromUser) stringResource(R.string.studio_message_author_self) else "AAH"

private enum class MessagePanel { MENU, SELECT, SAVE_TO, TEMPLATE, REPLACE }

@Composable
internal fun StudioMessageActions(
    message: StudioMessage, hasDraft: Boolean, enabled: Boolean, dismiss: () -> Unit,
    bookmarked: Boolean, onBookmark: ((Boolean) -> Unit)?,
    onQuote: (StudioMessage) -> Unit, onEdit: (String) -> Unit,
) {
    var panel by remember(message) { mutableStateOf(MessagePanel.MENU) }
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val author = message.displayAuthor()
    // UI resources can differ from the real Activity used for clipboard and sharesheet operations.
    // Resolve labels in the active composition, not via the device-context resources.
    val copied = stringResource(R.string.studio_message_copied)
    val copyError = stringResource(R.string.studio_message_copy_error)
    val shareError = stringResource(R.string.studio_message_share_error)
    val shareTitle = stringResource(R.string.studio_message_share_title)
    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    when (panel) {
        MessagePanel.SELECT -> StudioTextDialog(stringResource(R.string.studio_message_select), StudioSymbol.File, message.text, onClose = dismiss)
        MessagePanel.SAVE_TO -> MessageSaveDestinations(bookmarked, onBookmark,
            onTemplate = { panel = MessagePanel.TEMPLATE }, onBack = { panel = MessagePanel.MENU })
        MessagePanel.TEMPLATE -> StudioPromptLibraryDialog("", onDismiss = dismiss, sourceMessage = message,
            onSourceBack = { panel = if (onBookmark == null) MessagePanel.MENU else MessagePanel.SAVE_TO },
            onInsert = {})
        MessagePanel.REPLACE -> AlertDialog(
            onDismissRequest = dismiss, title = { Text(stringResource(R.string.studio_message_replace_title)) },
            text = { Text(stringResource(R.string.studio_message_replace_hint)) },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.studio_cancel)) } },
            confirmButton = { TextButton(onClick = { onEdit(message.text) }, enabled = enabled) { Text(stringResource(R.string.studio_message_replace_edit)) } },
        )
        MessagePanel.MENU -> Dialog(onDismissRequest = dismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false)) {
            val shape = MaterialTheme.shapes.extraLarge
            Surface(Modifier.padding(16.dp).widthIn(max = 420.dp).fillMaxWidth().studioInkFrame(shape),
                shape = shape, color = colors.surface, tonalElevation = 2.dp) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(author, color = colors.primary, style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f).padding(start = 8.dp))
                        StudioIconButton(StudioSymbol.Close, stringResource(R.string.studio_message_actions_close), onClick = dismiss)
                    }
                    Text(message.text.take(256), Modifier.padding(start = 8.dp, end = 8.dp, bottom = 16.dp),
                        maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium)
                    HorizontalDivider(color = colors.outlineVariant)
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth()) {
                        MessageButton(StudioSymbol.Copy, stringResource(R.string.studio_message_copy)) {
                            try {
                                val text = checkNotNull(message.transferText)
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText(author, text))
                                if (Build.VERSION.SDK_INT < 33) toast(copied)
                                dismiss()
                            } catch (_: RuntimeException) { toast(copyError) }
                        }
                        MessageButton(StudioSymbol.Quote, stringResource(R.string.studio_message_quote), enabled) { onQuote(message.asQuote()) }
                        MessageButton(StudioSymbol.File, stringResource(R.string.studio_message_select)) { panel = MessagePanel.SELECT }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        if (!message.fromUser) Spacer(Modifier.weight(.5f))
                        if (message.fromUser) MessageButton(StudioSymbol.Edit, stringResource(R.string.studio_message_edit), enabled) {
                            if (hasDraft) panel = MessagePanel.REPLACE else onEdit(message.text)
                        }
                        MessageButton(StudioSymbol.Bookmark, stringResource(R.string.studio_message_save)) {
                            // Some messages have no addressable turn. Keep template saving available.
                            panel = if (onBookmark == null) MessagePanel.TEMPLATE else MessagePanel.SAVE_TO
                        }
                        MessageButton(StudioSymbol.Share, stringResource(R.string.studio_message_share)) {
                            try {
                                val text = checkNotNull(message.transferText)
                                val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, text)
                                context.startActivity(Intent.createChooser(intent, shareTitle))
                                dismiss()
                            } catch (_: RuntimeException) { toast(shareError) }
                        }
                        if (!message.fromUser) Spacer(Modifier.weight(.5f))
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageSaveDestinations(
    bookmarked: Boolean, onBookmark: ((Boolean) -> Unit)?, onTemplate: () -> Unit, onBack: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onBack,
        title = { Text(stringResource(R.string.studio_message_save_to)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (onBookmark != null) {
                    ToolRow(
                        stringResource(if (bookmarked) R.string.studio_message_unmark else R.string.studio_message_mark),
                        if (bookmarked) StudioSymbol.StarFilled else StudioSymbol.Star,
                        onClick = { onBookmark(!bookmarked) },
                        supporting = stringResource(if (bookmarked) R.string.studio_message_unmark_hint
                            else R.string.studio_message_mark_hint),
                    )
                    HorizontalDivider()
                }
                ToolRow(stringResource(R.string.studio_message_as_template), StudioSymbol.Bookmark,
                    onClick = onTemplate, supporting = stringResource(R.string.studio_message_template_hint))
            }
        },
        confirmButton = { TextButton(onClick = onBack) { Text(stringResource(R.string.studio_message_save_back)) } },
    )
}

@Composable
private fun RowScope.MessageButton(symbol: StudioSymbol, label: String, enabled: Boolean = true, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tint = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = .38f)
    Column(Modifier.weight(1f).studioControl(MaterialTheme.shapes.medium, enabled = enabled, onClick = action)
        .padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StudioMark(symbol, Modifier.size(23.dp), if (symbol == StudioSymbol.Quote && enabled) colors.primary else tint)
        Text(label, style = MaterialTheme.typography.labelLarge, color = tint)
    }
}

@Composable
internal fun QuotePreview(quote: StudioMessage, onClear: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var reading by remember(quote) { mutableStateOf(false) }
    val shape = MaterialTheme.shapes.medium
    Row(Modifier.fillMaxWidth().padding(4.dp).background(colors.surfaceContainerHigh, shape),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).studioControl(shape, onClickLabel = stringResource(R.string.studio_quote_read)) { reading = true }
            .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Spacer(Modifier.width(3.dp).height(34.dp).background(colors.primary, shape))
            Column {
                Text(stringResource(if (quote.isExcerpt) R.string.studio_quote_header_excerpt
                    else R.string.studio_quote_header, quote.displayAuthor()),
                    style = MaterialTheme.typography.labelMedium, color = colors.primary)
                Text(quote.text, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        StudioIconButton(StudioSymbol.Close, stringResource(R.string.studio_quote_remove), onClick = onClear)
    }
    if (reading) StudioTextDialog(stringResource(R.string.studio_quote_details), StudioSymbol.Quote, quote.text) { reading = false }
}
