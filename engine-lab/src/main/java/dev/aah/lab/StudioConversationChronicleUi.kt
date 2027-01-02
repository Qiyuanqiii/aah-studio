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
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.launch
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

internal data class StudioArchiveLoad<T>(val page: T? = null, val unavailable: Boolean = false)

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
    val cursors = reader.cursors
    val cursor = cursors.lastOrNull()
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
    val unread = remember(reader, page, cursor) {
        page?.let {
            reader.initial?.firstUnread(it.turns.map { turn -> turn.changeId }, reader.latest, olderPage = cursor != null)
        }
    }
    SideEffect {
        reader.historyReady = page != null
        reader.unreadTurn = unread
    }
    if (request.unavailable) {
        Text(stringResource(R.string.studio_public_work_history_unavailable), style = MaterialTheme.typography.bodySmall)
    }
    if (cursors.isEmpty() && page?.turns.orEmpty().isEmpty()) return

    Column(
        Modifier.fillMaxWidth().testTag("studio-conversation-chronicle"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StudioChroniclePager(
            onEarlier = page?.before?.takeIf { it != cursor }?.let { older -> {
                onReadingArchive()
                reader.cursors = cursors + older
            } },
            onLater = if (cursors.isNotEmpty()) { { reader.cursors = cursors.dropLast(1) } } else null,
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
    source: StudioWorkDisplaySource,
): StudioWorkDisplayHead {
    val newestPreview by rememberUpdatedState(preview)
    val request by key(changeId, actualAttempt, source) {
        produceState(StudioWorkDisplayHead()) {
            snapshotFlow { newestPreview }.conflate().collect {
                value = try {
                    source.readHead()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    StudioWorkDisplayHead(unavailable = true)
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
    source: StudioWorkDisplaySource,
    actualAttempt: Int?,
    head: StudioWorkDisplayHead,
) = key(changeId, source, actualAttempt) {
    val scope = rememberCoroutineScope()
    var paging by remember { mutableStateOf(StudioWorkPaging()) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(head.page)
    val page = paging.visible(head.page)
    val live = paging.followsLive
    // A newer read of the complete same row window may refresh its titles/status without
    // appending rows. A stale read or merely overlapping window must not replace a pinned tip.
    if (paging.canRelease(head.page, head.sequence)) {
        val observed = paging
        SideEffect { if (paging === observed) paging = StudioWorkPaging() }
    }

    fun move(earlier: Boolean, retry: Boolean = false) {
        if (loading || page == null) return
        loading = true
        failed = false
        scope.launch {
            try {
                paging = source.navigate { readPage ->
                    when {
                        retry -> paging.retry({ latest }, readPage)
                        earlier -> paging.earlier(page, readPage)
                        else -> paging.later({ latest }, readPage)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                loading = false
            }
        }
    }

    val work = if (live) reconcileWorkHead(page, preview.currentWorkAttempt(actualAttempt))
        else page?.attempts.orEmpty()
    if (paging.incomplete) {
        Text(stringResource(R.string.studio_public_work_partial_page), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { move(earlier = false, retry = true) }, enabled = !loading) {
            Text(stringResource(R.string.studio_public_work_retry_page))
        }
    }
    if (failed || (live && page == null && head.unavailable)) {
        Text(stringResource(R.string.studio_public_work_work_unavailable), style = MaterialTheme.typography.bodySmall)
    } else if (loading || (page == null && work.isEmpty())) {
        Text(stringResource(R.string.studio_public_work_loading), style = MaterialTheme.typography.bodySmall)
    }
    StudioChroniclePager(
        onEarlier = if (page?.before != null) { { move(earlier = true) } } else null,
        onLater = if (paging.hasNewer(head.page)) { { move(earlier = false) } } else null,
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
