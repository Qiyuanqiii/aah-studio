package dev.aah.lab

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioMessage.displayAuthor(): String = if (fromUser) stringResource(R.string.studio_message_author_self) else "AAH"

internal data class StudioMessageUiActions(
    val message: StudioMessage, val hasDraft: Boolean, val bookmarked: Boolean,
    val onBookmark: ((Boolean) -> Unit)?, val onOpen: () -> Unit,
    val onQuote: ((StudioMessage) -> Unit)?, val onEdit: ((String) -> Unit)?,
) {
    fun selectionHandler(afterQuote: () -> Unit = {}): ((String) -> Unit)? =
        onQuote?.let { quote -> { selection ->
            message.selectedQuote(selection)?.let { fragment -> afterQuote(); quote(fragment) }
        } }
}

private enum class MessagePanel { MENU, SOURCE, SAVE_TO, TEMPLATE, REPLACE }

/** Whole-message actions are siblings of selectable text, never its long-press gesture. */
@Composable
internal fun StudioMessageMore(actions: StudioMessageUiActions) {
    val message = actions.message
    var panel by remember(message) { mutableStateOf<MessagePanel?>(null) }
    val context = LocalContext.current
    val author = message.displayAuthor()
    // Resolve labels in the active composition, not via the real device-context resources.
    val copied = stringResource(R.string.studio_message_copied)
    val copyError = stringResource(R.string.studio_message_copy_error)
    val shareError = stringResource(R.string.studio_message_share_error)
    val shareTitle = stringResource(R.string.studio_message_share_title)
    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    // Code blocks render line numbers, collapse/wrap and paging separately. The source reader offers
    // precise selection of their source (and selections spanning adjacent prose/code in the same page).
    val offerSource = remember(message) { !message.fromUser && ("```" in message.text || "~~~" in message.text) }
    val hasTransfer = message.transferText != null
    Box {
        StudioIconButton(StudioSymbol.More, stringResource(if (message.fromUser) R.string.studio_message_more_self
            else R.string.studio_message_more_reply), onClick = { actions.onOpen(); panel = MessagePanel.MENU })
        DropdownMenu(expanded = panel == MessagePanel.MENU, onDismissRequest = { panel = null }) {
            WholeMessageItem(StudioSymbol.Copy, R.string.studio_message_copy, hasTransfer) {
                try {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(author, checkNotNull(message.transferText)))
                    if (Build.VERSION.SDK_INT < 33) toast(copied)
                    panel = null
                } catch (_: RuntimeException) { toast(copyError) }
            }
            WholeMessageItem(StudioSymbol.Quote, R.string.studio_message_quote, actions.onQuote != null) {
                panel = null; actions.onQuote?.invoke(message.asQuote())
            }
            if (offerSource) WholeMessageItem(StudioSymbol.File, R.string.studio_message_source) { panel = MessagePanel.SOURCE }
            if (message.fromUser) WholeMessageItem(StudioSymbol.Edit, R.string.studio_message_edit, actions.onEdit != null) {
                if (actions.hasDraft) panel = MessagePanel.REPLACE
                else { panel = null; actions.onEdit?.invoke(message.text) }
            }
            WholeMessageItem(StudioSymbol.Bookmark, R.string.studio_message_save) {
                panel = if (actions.onBookmark == null) MessagePanel.TEMPLATE else MessagePanel.SAVE_TO
            }
            WholeMessageItem(StudioSymbol.Share, R.string.studio_message_share, hasTransfer) {
                try {
                    val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, checkNotNull(message.transferText))
                    context.startActivity(Intent.createChooser(intent, shareTitle))
                    panel = null
                } catch (_: RuntimeException) { toast(shareError) }
            }
        }
    }
    when (panel) {
        MessagePanel.SOURCE -> StudioTextDialog(stringResource(R.string.studio_message_source), StudioSymbol.File,
            message.text, onSelection = actions.selectionHandler { panel = null }) { panel = null }
        MessagePanel.SAVE_TO -> MessageSaveDestinations(actions.bookmarked,
            onBookmark = actions.onBookmark?.let { set -> { desired -> panel = null; set(desired) } },
            onTemplate = { panel = MessagePanel.TEMPLATE }, onBack = { panel = MessagePanel.MENU })
        MessagePanel.TEMPLATE -> StudioPromptLibraryDialog("", onDismiss = { panel = null }, sourceMessage = message,
            onSourceBack = { panel = if (actions.onBookmark == null) MessagePanel.MENU else MessagePanel.SAVE_TO },
            onInsert = {})
        MessagePanel.REPLACE -> AlertDialog(
            onDismissRequest = { panel = null }, title = { Text(stringResource(R.string.studio_message_replace_title)) },
            text = { Text(stringResource(R.string.studio_message_replace_hint)) },
            dismissButton = { TextButton(onClick = { panel = null }) { Text(stringResource(R.string.studio_cancel)) } },
            confirmButton = { TextButton(onClick = { panel = null; actions.onEdit?.invoke(message.text) }, enabled = actions.onEdit != null) {
                Text(stringResource(R.string.studio_message_replace_edit))
            } },
        )
        else -> Unit
    }
}

@Composable
private fun WholeMessageItem(symbol: StudioSymbol, @androidx.annotation.StringRes label: Int,
    enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(label)) }, leadingIcon = { StudioMark(symbol) },
        enabled = enabled, onClick = onClick)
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
                Text(stringResource(when { quote.isSelection -> R.string.studio_quote_header_selection
                    quote.isExcerpt -> R.string.studio_quote_header_excerpt; else -> R.string.studio_quote_header }, quote.displayAuthor()),
                    style = MaterialTheme.typography.labelMedium, color = colors.primary)
                Text(quote.text, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        StudioIconButton(StudioSymbol.Close, stringResource(R.string.studio_quote_remove), onClick = onClear)
    }
    if (reading) StudioTextDialog(stringResource(R.string.studio_quote_details), StudioSymbol.Quote, quote.text) { reading = false }
}
