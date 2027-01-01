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
import androidx.compose.runtime.SideEffect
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

    suspend fun bookmarks(items: Set<StudioBookmark>) = withContext(Dispatchers.IO) {
        store.bookmarkRows(scope, sessionId, changeId, items)
    }

    fun workReader(id: String): StudioWorkPageReader = { before ->
        withContext(Dispatchers.IO) { store.publicWorkPage(scope, sessionId, id, before = before) }
    }
}

internal typealias StudioWorkPageReader = suspend (StudioPublicWorkCursor?) -> StudioPublicWorkPage

internal data class StudioArchiveLoad<T>(val page: T? = null, val unavailable: Boolean = false) {
    // An older-page read can fail while the first page remains readable for display.
    val ready: Boolean get() = page != null && !unavailable
}

internal fun StudioHistoryPage.archiveLoad() = StudioArchiveLoad(page, unavailable = needsRetry)

internal suspend fun loadStudioReply(source: StudioConversationSource): StudioArchiveLoad<String> = try {
    val body = source.completedReply()
    StudioArchiveLoad(page = body, unavailable = body == null)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    StudioArchiveLoad(unavailable = true)
}

/** The active checkpoint reply is compacted for model use; use only the matching turn's display copy. */
@Composable
internal fun StudioSavedConversationReply(
    source: StudioConversationSource?, completed: Boolean, retry: Int,
): StudioArchiveLoad<String>? {
    if (source == null || !completed) return null
    val reply by key(source, retry) {
        produceState(StudioArchiveLoad<String>()) { value = loadStudioReply(source) }
    }
    return reply
}

@Composable
internal fun StudioHistoricalConversation(
    source: StudioConversationSource, reader: StudioConversationReader,
    actionsFor: (String?, StudioMessage) -> StudioMessageUiActions?, onReadingArchive: () -> Unit,
) {
    val requested = reader.requestedCursors
    val cursors = reader.cursors
    val cursor = cursors.lastOrNull()
    var retry by remember(source, reader, requested) { mutableIntStateOf(0) }
    // Keys inside produceState only restart its coroutine; they do not reset its remembered value.
    // Recreate the State itself on a new conversation/page before composing any archived text.
    val request by key(source, reader, requested, retry) {
        produceState(StudioArchiveLoad<StudioConversationPage>()) {
            value = try {
                val mark = reader.initial
                if (requested == null && mark != null) {
                    val restored = mark.restoreCursors(reader.latest, source::turns)
                    reader.acceptRestoredPage(restored)
                    if (reader.requestedCursors == null && restored.cursors.isNotEmpty()) onReadingArchive()
                    restored.archiveLoad()
                } else StudioArchiveLoad(page = source.turns(requested?.lastOrNull()))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                StudioArchiveLoad(unavailable = true)
            }
        }
    }
    val page = request.page
    val unread = remember(reader, page, cursor) {
        page?.let {
            reader.initial?.firstUnread(it.turns.map { turn -> turn.changeId }, reader.latest, olderPage = cursor != null)
        }
    }
    SideEffect {
        reader.historyReady = request.ready
        reader.unreadTurn = unread
    }
    if (request.unavailable) {
        Text(stringResource(R.string.studio_public_work_history_unavailable), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { retry++ }) { Text(stringResource(R.string.studio_public_work_history_retry)) }
    }
    if (requested == null && page == null) {
        if (!request.unavailable && cursors.isNotEmpty())
            Text(stringResource(R.string.studio_public_work_loading), style = MaterialTheme.typography.bodySmall)
        return
    }
    if (cursors.isEmpty() && page?.turns.orEmpty().isEmpty()) return

    Column(
        Modifier.fillMaxWidth().testTag("studio-conversation-chronicle"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StudioChroniclePager(
            onEarlier = page?.before?.takeIf { it !in cursors }?.let { older -> {
                onReadingArchive()
                reader.selectPage(cursors + older)
            } },
            onLater = if (cursors.isNotEmpty()) { { reader.selectPage(cursors.dropLast(1)) } } else null,
            earlier = stringResource(R.string.studio_public_work_earlier_turns),
            later = stringResource(R.string.studio_public_work_later_turns),
        )
        if (page == null && !request.unavailable) {
            Text(stringResource(R.string.studio_public_work_loading), style = MaterialTheme.typography.bodySmall)
        }
        for (turn in page?.turns.orEmpty()) key(turn.changeId) {
            if (unread == turn.changeId) StudioUnreadDivider()
            Column(Modifier.fillMaxWidth().then(reader.anchor(turn.changeId)).testTag("studio-history-turn-" + turn.changeId),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val question = remember(turn.task) { redactTaskText(turn.task) }
                StudioArchivedMessageText(question) { pageText ->
                    StudioPrompt(pageText, actionsFor(turn.changeId, StudioMessage(question, fromUser = true)), reader, turn.changeId)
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
                        Column(Modifier.weight(1f).bookmarkTarget(reader, turn.changeId, false).studioPhotoBacking(12.dp, 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val answer = remember(reply) { redactTaskText(reply) }
                            val actions = actionsFor(turn.changeId, StudioMessage(answer, fromUser = false))
                            StudioReplyAuthor(reader, turn.changeId, actions)
                            StudioArchivedReply(answer, reader, turn.changeId, actions)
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
    StudioMessageSections(text, breaks.lastIndex) { section ->
        content(text.substring(breaks[section], breaks[section + 1]))
    }
}

@Composable
internal fun StudioArchivedReply(
    text: String, reader: StudioConversationReader?, turn: String?, actions: StudioMessageUiActions? = null,
) {
    val pages = remember(text) { studioArchivedReplyPages(text) }
    val initial = if (reader != null && turn != null) reader.section(turn) else 0
    StudioMessageSections(text, pages.size, initialPage = initial) { section ->
        if (reader != null && turn != null && pages.size > 1) SideEffect { reader.sections[turn] = section }
        StudioReply(pages[section], actions, allowCodeCopy = actions != null)
    }
}

@Composable
internal fun StudioMessageSections(
    text: String, count: Int, initialPage: Int = 0, live: Boolean = false, code: Boolean = false,
    content: @Composable (Int) -> Unit,
) {
    // Follow the growing tail until the reader explicitly pages back.
    var chosen by remember(if (live) null else text) { mutableIntStateOf(if (live) -1 else initialPage) }
    val section = if (chosen < 0) count - 1 else chosen.coerceAtMost(count - 1)
    key(section) { content(section) }
    if (count > 1) {
        StudioChroniclePager(
            onEarlier = if (section > 0) { { chosen = section - 1 } } else null,
            onLater = if (section + 1 < count) {
                { chosen = if (live && section + 2 == count) -1 else section + 1 }
            } else null,
            earlier = if (code) "上一段代码" else stringResource(R.string.studio_public_work_earlier_text),
            later = if (code) "下一段代码" else stringResource(R.string.studio_public_work_later_text),
        )
    }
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

/** One bounded read shared by the folded receipt and expanded latest page. */
@Composable
internal fun StudioReadWorkHead(
    changeId: String,
    actualAttempt: Int?,
    preview: StudioPublicWorkAttempt?,
    readPage: StudioWorkPageReader,
): StudioArchiveLoad<StudioPublicWorkPage> {
    val newestPreview by rememberUpdatedState(preview)
    val request by key(changeId, actualAttempt, readPage) {
        produceState(StudioArchiveLoad<StudioPublicWorkPage>()) {
            snapshotFlow { newestPreview }.conflate().collect {
                value = try {
                    StudioArchiveLoad(page = readPage(null))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    StudioArchiveLoad(unavailable = true)
                }
                delay(120)
            }
        }
    }
    return request
}

@Composable
internal fun StudioInlineWorkHistory(
    changeId: String,
    preview: List<StudioPublicWorkAttempt>,
    readPage: StudioWorkPageReader,
    actualAttempt: Int?,
    head: StudioArchiveLoad<StudioPublicWorkPage>,
) {
    var cursors by remember(changeId, readPage, actualAttempt) { mutableStateOf(listOf<StudioPublicWorkCursor?>(null)) }
    val cursor = cursors.last()
    val request = if (cursor == null) head else {
        val older by key(changeId, readPage, actualAttempt, cursor) {
            produceState(StudioArchiveLoad<StudioPublicWorkPage>()) {
                value = try {
                    StudioArchiveLoad(page = readPage(cursor))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    StudioArchiveLoad(unavailable = true)
                }
            }
        }
        older
    }
    val page = request.page
    val work = if (cursor == null) reconcileWorkHead(page, preview.currentWorkAttempt(actualAttempt))
        else page?.attempts.orEmpty()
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
