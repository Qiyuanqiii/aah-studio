package dev.aah.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/** The history viewer can read public projections only; it cannot change the active turn or feed model context. */
internal class StudioConversationSource(
    private val store: StudioTaskStore,
    private val scope: StudioTaskScope,
    private val sessionId: String,
    val changeId: String,
) {
    suspend fun turns(before: String?): StudioConversationPage =
        withContext(Dispatchers.IO) { store.conversationPage(scope, sessionId, excludeChangeId = changeId, before = before) }

    suspend fun completedReply(): String? = withContext(Dispatchers.IO) {
        store.conversationReply(scope, sessionId, changeId)
    }

    fun workReader(id: String): StudioWorkPageReader = { before ->
        withContext(Dispatchers.IO) { store.publicWorkPage(scope, sessionId, id, before = before) }
    }
}

internal typealias StudioWorkPageReader = suspend (StudioPublicWorkCursor?) -> StudioPublicWorkPage

/** The active checkpoint reply is compacted for model use; use only the matching turn's display copy. */
@Composable
internal fun StudioSavedConversationReply(source: StudioConversationSource?, completed: Boolean): String? {
    if (source == null || !completed) return null
    val reply by key(source) {
        produceState<String?>(null) {
            value = try {
                source.completedReply()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
    return reply
}

private data class StudioArchiveLoad<T>(val page: T? = null, val unavailable: Boolean = false)

@Composable
internal fun StudioHistoricalConversation(
    source: StudioConversationSource, onMessage: (StudioMessage) -> Unit, onReadingArchive: () -> Unit,
) {
    var cursors by remember(source) { mutableStateOf(listOf<String?>(null)) }
    val cursor = cursors.last()
    // Keys inside produceState only restart its coroutine; they do not reset its remembered value.
    // Recreate the State itself on a new conversation/page before composing any archived text.
    val request by key(source, cursor) {
        produceState(StudioArchiveLoad<StudioConversationPage>()) {
            value = try {
                StudioArchiveLoad(page = source.turns(cursor))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                StudioArchiveLoad(unavailable = true)
            }
        }
    }
    val page = request.page
    if (request.unavailable) {
        Text(stringResource(R.string.studio_public_work_history_unavailable), style = MaterialTheme.typography.bodySmall)
    }
    if (cursors.size == 1 && page?.turns.orEmpty().isEmpty()) return

    Column(
        Modifier.fillMaxWidth().testTag("studio-conversation-chronicle"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StudioChroniclePager(
            onEarlier = page?.before?.takeIf { it != cursor }?.let { older -> { onReadingArchive(); cursors = cursors + older } },
            onLater = if (cursors.size > 1) { { cursors = cursors.dropLast(1) } } else null,
            earlier = stringResource(R.string.studio_public_work_earlier_turns),
            later = stringResource(R.string.studio_public_work_later_turns),
        )
        if (page == null && !request.unavailable) {
            Text(stringResource(R.string.studio_public_work_loading), style = MaterialTheme.typography.bodySmall)
        }
        for (turn in page?.turns.orEmpty()) key(turn.changeId) {
            Column(Modifier.fillMaxWidth().testTag("studio-history-turn-" + turn.changeId),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val question = remember(turn.task) { redactTaskText(turn.task) }
                StudioArchivedMessageText(question) { pageText ->
                    StudioPrompt(pageText) { onMessage(StudioMessage(question, fromUser = true)) }
                }
                if (turn.hasWork) {
                    var open by remember { mutableStateOf(false) }
                    val readWork = remember(source) { source.workReader(turn.changeId) }
                    StudioPublicWorkRecordCard(turn.changeId, emptyList(), open, { open = it; if (it) onReadingArchive() },
                        readPage = readWork, knownSavedWork = true)
                }
                turn.reply?.let { reply ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DeskBrandMark(24.dp)
                        Column(Modifier.weight(1f).studioPhotoBacking(12.dp, 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("AAH", style = MaterialTheme.typography.titleSmall)
                            val answer = remember(reply) { redactTaskText(reply) }
                            StudioArchivedReply(answer) { onMessage(StudioMessage(answer, fromUser = false)) }
                        }
                    }
                }
            }
        }
    }
}

/** Large visible messages remain readable in bounded sections, without clipping the stored answer. */
@Composable
internal fun StudioArchivedMessageText(text: String, content: @Composable (String) -> Unit) {
    val breaks = remember(text) { studioArchivedMessageBreaks(text) }
    StudioMessagePages(text, breaks.size - 1) { section ->
        content(text.substring(breaks[section], breaks[section + 1]))
    }
}

@Composable
internal fun StudioMessagePages(text: String, count: Int, content: @Composable (Int) -> Unit) {
    var section by remember(text) { mutableIntStateOf(0) }
    key(section) { content(section) }
    if (count > 1) {
        StudioChroniclePager(
            onEarlier = if (section > 0) { { section-- } } else null,
            onLater = if (section < count - 1) { { section++ } } else null,
            earlier = stringResource(R.string.studio_public_work_earlier_text),
            later = stringResource(R.string.studio_public_work_later_text),
        )
    }
}

internal fun studioArchivedMessageBreaks(text: String, segmentChars: Int = 8192): List<Int> {
    require(segmentChars >= 4)
    val result = arrayListOf(0)
    var from = 0
    while (from < text.length) {
        val remaining = text.length - from
        val max = from + minOf(remaining, segmentChars)
        if (max == text.length) {
            result.add(max)
            break
        }
        val line = text.lastIndexOf('\n', max - 1) + 1
        val end = when {
            line > from + segmentChars / 2 -> line
            text[max - 1].isHighSurrogate() && text[max].isLowSurrogate() -> max - 1
            else -> max
        }
        result.add(end)
        from = end
    }
    if (result.size == 1) result.add(0)
    return result
}

/** Rows may be durable before the activity-level recent preview checkpoint has been written. */
@Composable
internal fun StudioSavedWorkExists(id: String, readPage: StudioWorkPageReader?, hasPreview: Boolean): Boolean {
    if (hasPreview || readPage == null) return hasPreview
    val exists by key(id, readPage) {
        produceState(false) {
            value = try {
                readPage(null).attempts.isNotEmpty()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }
    return exists
}

@Composable
internal fun StudioInlineWorkHistory(
    changeId: String,
    preview: List<StudioPublicWorkAttempt>,
    readPage: StudioWorkPageReader,
) {
    var cursors by remember(changeId, readPage) { mutableStateOf(listOf<StudioPublicWorkCursor?>(null)) }
    val cursor = cursors.last()
    val newestPreview by rememberUpdatedState(preview.lastOrNull())
    val request by key(changeId, readPage, cursor) {
        produceState(StudioArchiveLoad<StudioPublicWorkPage>()) {
            suspend fun reload() {
                value = try {
                    StudioArchiveLoad(page = readPage(cursor))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    StudioArchiveLoad(unavailable = true)
                }
            }
            if (cursor == null) {
                // Only the head moves while new steps land. Read the real index after changes,
                // not just the last four ephemeral rows; older pages keep their original cursor.
                snapshotFlow { newestPreview }.conflate().collect {
                    reload()
                    delay(120)
                }
            } else reload()
        }
    }
    val page = request.page
    val archived = page?.attempts.orEmpty()
    // The durable projection renders in-flight steps as unconfirmed after process death.
    // Merge the newest bounded live preview only in the newest page of this matching turn.
    val latestPreview = preview.lastOrNull()?.takeIf { cursor == null }
    val work = if (latestPreview == null) archived else {
        val same = archived.firstOrNull { it.number == latestPreview.number }
        val steps = (same?.steps.orEmpty() + latestPreview.steps.takeLast(4))
            .associateBy(StudioPublicWorkStep::id).values.sortedBy(StudioPublicWorkStep::id)
        (archived.filterNot { it.number == latestPreview.number } +
            latestPreview.copy(steps = steps, outcome = latestPreview.outcome ?: same?.outcome)).sortedBy { it.number }
    }
    if (request.unavailable) {
        Text(stringResource(R.string.studio_public_work_work_unavailable), style = MaterialTheme.typography.bodySmall)
    } else if (page == null && work.isEmpty()) {
        Text(stringResource(R.string.studio_public_work_loading), style = MaterialTheme.typography.bodySmall)
    }
    StudioChroniclePager(
        onEarlier = page?.before?.takeIf { it != cursor }?.let { older -> { cursors = cursors + older } },
        onLater = if (cursors.size > 1) { { cursors = cursors.dropLast(1) } } else null,
        earlier = stringResource(R.string.studio_public_work_earlier_steps),
        later = stringResource(R.string.studio_public_work_later_steps),
    )
    for (attempt in work) key(attempt.number) {
        StudioWorkAttemptHeading(attempt)
        val steps = if (page == null || page.attempts.isEmpty()) attempt.steps.takeLast(4) else attempt.steps
        for (step in steps) key(step.id) { StudioPublicWorkRow(step, attempt.number) }
    }
}

@Composable
private fun StudioChroniclePager(
    onEarlier: (() -> Unit)?,
    onLater: (() -> Unit)?,
    earlier: String,
    later: String,
) {
    if (onEarlier == null && onLater == null) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        onEarlier?.let { TextButton(onClick = it, modifier = Modifier.weight(1f, fill = false)) { Text(earlier) } }
        onLater?.let { TextButton(onClick = it, modifier = Modifier.weight(1f, fill = false)) { Text(later) } }
    }
}
