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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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

    fun workReader(id: String): StudioWorkPageReader = { before ->
        withContext(Dispatchers.IO) { store.publicWorkPage(scope, sessionId, id, before = before) }
    }
}

internal typealias StudioWorkPageReader = suspend (StudioPublicWorkCursor?) -> StudioPublicWorkPage

private data class StudioArchiveLoad<T>(val page: T? = null, val unavailable: Boolean = false)

@Composable
internal fun StudioHistoricalConversation(source: StudioConversationSource, onReadingArchive: () -> Unit) {
    var cursors by remember(source) { mutableStateOf(listOf<String?>(null)) }
    val cursor = cursors.last()
    val request by produceState(StudioArchiveLoad<StudioConversationPage>(), source, cursor) {
        value = StudioArchiveLoad()
        value = try {
            StudioArchiveLoad(page = source.turns(cursor))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            StudioArchiveLoad(unavailable = true)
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
                StudioPrompt(redactTaskText(turn.task))
                if (turn.hasWork) {
                    var open by remember { mutableStateOf(false) }
                    val readWork = remember(source) { source.workReader(turn.changeId) }
                    StudioPublicWorkRecordCard(turn.changeId, emptyList(), open, { open = it; if (it) onReadingArchive() },
                        readPage = readWork, knownSavedWork = true)
                }
                turn.reply?.let {
                    Text(redactTaskText(it), Modifier.fillMaxWidth().padding(start = 34.dp, end = 6.dp),
                        style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
internal fun StudioInlineWorkHistory(
    changeId: String,
    preview: List<StudioPublicWorkAttempt>,
    readPage: StudioWorkPageReader,
) {
    var cursors by remember(changeId, readPage) { mutableStateOf(listOf<StudioPublicWorkCursor?>(null)) }
    val cursor = cursors.last()
    val request by produceState(StudioArchiveLoad<StudioPublicWorkPage>(), changeId, readPage, cursor) {
        value = StudioArchiveLoad()
        value = try {
            StudioArchiveLoad(page = readPage(cursor))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            StudioArchiveLoad(unavailable = true)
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
