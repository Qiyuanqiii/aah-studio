package dev.aah.lab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun Modifier.bookmarkTarget(reader: StudioConversationReader?, turn: String?, user: Boolean): Modifier {
    if (reader == null || turn == null) return this
    val mark = StudioBookmark(turn, user)
    val anchor = then(reader.trackBookmark(mark))
    if (reader.highlighted != mark) return anchor
    val tint = MaterialTheme.colorScheme.primary
    if (user) return anchor.border(2.dp, tint, MaterialTheme.shapes.medium)
    return anchor.drawBehind {
        val pad = 5.dp.toPx()
        drawRoundRect(tint.copy(alpha = .13f), Offset(-pad, -pad),
            Size(size.width + pad, size.height + 2 * pad), CornerRadius(8.dp.toPx()))
        drawRoundRect(tint, Offset(-pad, 0f), Size(2.dp.toPx(), size.height), CornerRadius(2.dp.toPx()))
    }
}

@Composable
internal fun StudioReplyAuthor(reader: StudioConversationReader?, turn: String?, actions: StudioMessageUiActions? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("AAH", style = MaterialTheme.typography.titleSmall)
        if (reader != null && turn != null && StudioBookmark(turn, false) in reader.bookmarks.items) {
            StudioMark(StudioSymbol.StarFilled, Modifier.size(16.dp), MaterialTheme.colorScheme.primary, stringResource(R.string.studio_message_marked))
        }
        if (actions != null) { Spacer(Modifier.weight(1f)); StudioMessageMore(actions) }
    }
}

@Composable
internal fun StudioBookmarkDialog(
    source: StudioConversationSource, bookmarks: StudioBookmarks, dismiss: () -> Unit,
    locate: (StudioBookmarkRow) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var rows by remember(source) { mutableStateOf<List<StudioBookmarkRow>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(source, retry) {
        failed = false
        try {
            rows = source.bookmarks(bookmarks.items)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
    }
    StudioAlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.studio_bookmarks)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    bookmarks.items.isEmpty() -> Text(stringResource(R.string.studio_message_bookmarks_empty))
                    failed -> TextButton(onClick = { retry++ }) { Text(stringResource(R.string.studio_bookmarks_retry)) }
                    rows == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    else -> {
                        Text(stringResource(R.string.studio_bookmarks_summary, bookmarks.items.size),
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(rows.orEmpty().filter { it.mark in bookmarks.items }, key = { it.mark.encode() }) { row ->
                                val author = if (row.mark.fromUser) stringResource(R.string.studio_message_author_self) else "AAH"
                                Surface(shape = MaterialTheme.shapes.medium, color = colors.surface,
                                    border = BorderStroke(1.dp, colors.outlineVariant)) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f).clickable(enabled = row.excerpt != null,
                                            onClickLabel = stringResource(R.string.studio_bookmarks_goto)) { locate(row) }.padding(14.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(author, style = MaterialTheme.typography.labelLarge, color = colors.primary)
                                            Text(row.excerpt ?: stringResource(R.string.studio_bookmarks_missing), style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 3, overflow = TextOverflow.Ellipsis)
                                        }
                                        StudioIconButton(StudioSymbol.StarFilled, stringResource(R.string.studio_bookmarks_remove, author),
                                            tint = colors.primary, onClick = { bookmarks.set(row.mark, false) })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.studio_close)) } },
    )
}
