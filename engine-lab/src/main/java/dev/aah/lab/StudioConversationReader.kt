package dev.aah.lab

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

internal class StudioConversationReader(
    private val prefs: SharedPreferences,
    private val session: String,
    val latest: String,
    val bookmarks: StudioBookmarks,
) {
    val initial = StudioReadingPosition.decode(prefs.getString(session, null))
    private var written = initial
    private var position = initial
    var cursors by mutableStateOf(initial?.cursors.orEmpty())
        private set
    // A null request restores the saved turn. Even a jump to the first page is an explicit choice.
    var requestedCursors by mutableStateOf<List<String>?>(null)
        private set
    var pageRequest by mutableStateOf(Any())
        private set
    private var displayedPage by mutableStateOf<StudioConversationPage?>(null)
    var historyReady by mutableStateOf(false)
    var restoring by mutableStateOf(initial != null)
    var resumeAt by mutableIntStateOf(-1)
    var restored by mutableStateOf(false)
    var unreadTurn by mutableStateOf<String?>(null)
    private var seen = initial?.seen ?: latest
    private val turns = mutableMapOf<String, LayoutCoordinates>()
    private var content: LayoutCoordinates? = null
    var width by mutableIntStateOf(0)
        private set
    val sections = mutableStateMapOf<String, Int>()
    var jump by mutableStateOf<StudioBookmark?>(null)
        private set
    var highlighted by mutableStateOf<StudioBookmark?>(null)
    private var jumpNode by mutableStateOf<LayoutCoordinates?>(null)

    fun selectPage(path: List<String>, fromBookmark: Boolean = false) {
        if (cursors == path && (historyReady || requestedCursors == path)) return
        if (!fromBookmark) {
            jump = null
            jumpNode = null
        }
        // A→B→A can be coalesced into one composition; equal paths are not equal requests.
        pageRequest = Any()
        displayedPage = null
        // Dialog rows share prefix views; neither state should retain the dialog's backing list.
        val selected = if (fromBookmark) path.toList() else path
        historyReady = false
        requestedCursors = selected
        cursors = selected
    }

    fun displayHistory(request: Any, result: StudioArchiveLoad<StudioConversationPage>) {
        // Ignore a layout from before a page change, even after navigating away and back.
        if (request !== pageRequest) return
        displayedPage = result.page
        historyReady = result.ready
    }

    fun acceptRestoredPage(history: StudioHistoryPage) {
        if (requestedCursors != null) return
        cursors = history.cursors
        position = position?.let { history.restoredPosition(it, latest) }
    }

    fun locate(row: StudioBookmarkRow) {
        jumpNode = null
        highlighted = null
        jump = row.mark
        selectPage(row.cursors, fromBookmark = true)
    }

    fun trackBookmark(mark: StudioBookmark): Modifier {
        if (mark != jump) return Modifier
        val request = pageRequest
        return Modifier.onGloballyPositioned { recordBookmarkLayout(request, mark, it) }
    }

    fun recordBookmarkLayout(request: Any, mark: StudioBookmark, node: LayoutCoordinates) {
        if (mark == jump && request === pageRequest) jumpNode = node
    }

    // A partial page may still contain the exact message. It must not enable position tracking.
    fun locatedNode(mark: StudioBookmark): LayoutCoordinates? {
        val page = displayedPage ?: return null
        if (jump != mark || (mark.turn != latest &&
                page.turns.none { it.changeId == mark.turn && (mark.fromUser || it.reply != null) })) return null
        return jumpNode?.takeIf { it.isAttached }
    }

    suspend fun finishJump(mark: StudioBookmark, scroll: ScrollState): Boolean {
        try {
            val node = withTimeoutOrNull(4000) {
                snapshotFlow { locatedNode(mark) }.first { candidate ->
                    if (candidate == null) false else {
                        withFrameNanos { }
                        candidate === locatedNode(mark)
                    }
                }
            } ?: return false
            val root = content?.takeIf { it.isAttached && node.isAttached } ?: return false
            val y = root.localPositionOf(node, Offset.Zero).y.roundToInt()
            scroll.scrollTo((y - scroll.viewportSize / 8).coerceIn(0, scroll.maxValue))
            if (jump != mark) return false
            highlighted = mark
            return true
        } finally {
            if (jump == mark) {
                jumpNode = null
                jump = null
            }
        }
    }

    fun contentModifier() = Modifier.onGloballyPositioned {
        content = it
        width = it.size.width
    }

    fun anchor(id: String) = Modifier.onGloballyPositioned { turns[id] = it }

    fun section(id: String) = sections[id] ?: initial?.takeIf { it.turn == id }?.section ?: 0

    // Geometry is measured in the scroll content's coordinate space, not screen coordinates.
    // This keeps app bars, the keyboard and the vertical scroll translation out of the mark.
    private fun bounds(): List<Pair<String, Int>> {
        val root = content?.takeIf { it.isAttached } ?: return emptyList()
        turns.entries.removeAll { !it.value.isAttached }
        return turns.map { (id, node) ->
            id to root.localPositionOf(node, Offset.Zero).y.roundToInt()
        }.sortedBy { it.second }.mapIndexed { index, row ->
            if (index == 0) row.first to 0 else row
        }
    }

    fun restoreTarget(end: Int): Int? {
        val mark = position ?: return null
        val rows = bounds()
        val index = rows.indexOfFirst { it.first == mark.turn }
        if (index < 0) return null
        val top = rows[index].second
        val bottom = rows.getOrNull(index + 1)?.second ?: content!!.size.height
        return mark.target(top, (bottom - top).coerceAtLeast(1), width, end, latest)
    }

    fun sample(current: ReadingSample, previous: ReadingSample?) {
        val (y, end, scrolling, running) = current
        // A navigation can invalidate the page before Compose cancels the old sampling effect.
        if (!historyReady || end == Int.MAX_VALUE || width <= 0) return
        val old = position
        if (old != null && old.cursors == cursors && old.section == section(old.turn) &&
            !current.movedSince(previous)) {
            if (end == 0) seen = latest
            if (old.pendingReply != running || old.seen != seen) position = old.copy(pendingReply = running, seen = seen)
            return
        }
        val rows = bounds()
        if (rows.isEmpty()) return
        val index = rows.indexOfLast { it.second <= y }.coerceAtLeast(0)
        val (id, top) = rows[index]
        val bottom = rows.getOrNull(index + 1)?.second ?: content!!.size.height
        val height = (bottom - top).coerceAtLeast(1)
        val atEnd = y == end
        if (atEnd) seen = latest
        position = StudioReadingPosition(id, (y - top).coerceIn(0, height), height, width,
            atEnd && end > 0, seen, running, cursors, section(id))
    }

    fun flush() {
        val mark = position ?: return
        if (mark != written) {
            prefs.edit().putString(session, mark.encode()).apply()
            written = mark
        }
    }
}

@Composable
internal fun rememberStudioReader(source: StudioConversationSource?, session: String): StudioConversationReader? {
    if (source == null) return null
    val context = LocalContext.current
    return remember(source, session) {
        StudioConversationReader(context.getSharedPreferences("studio-reading", Context.MODE_PRIVATE),
            session, source.changeId,
            StudioBookmarks(context.getSharedPreferences("studio-message-bookmarks", Context.MODE_PRIVATE), session))
    }
}

@Composable
internal fun StudioReadingTracking(reader: StudioConversationReader, scroll: ScrollState, update: StudioReplyUpdate) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(reader, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) reader.flush()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            reader.flush()
        }
    }
    val running by rememberUpdatedState(update.running)
    val context = LocalContext.current
    reader.jump?.let { mark ->
        LaunchedEffect(reader, mark) {
            if (!reader.finishJump(mark, scroll)) {
                android.widget.Toast.makeText(context, "未能定位书签，请重试", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    reader.highlighted?.let { mark ->
        LaunchedEffect(reader, mark) {
            delay(2200)
            reader.highlighted = null
        }
    }
    val width = reader.width
    if (!reader.historyReady || update.awaitingSavedReply || width <= 0) return
    LaunchedEffect(reader, width, scroll, reader.cursors) {
        // Wait for the archived turns and the full reply to be measured. A preview can
        // temporarily have no scroll range, which must never overwrite the saved offset.
        withFrameNanos { }
        reader.resumeAt = -1
        reader.restored = false
        if (reader.jump == null && reader.highlighted == null &&
            !scroll.isScrollInProgress && scroll.maxValue != Int.MAX_VALUE) {
            val target = reader.restoreTarget(scroll.maxValue)
            if (target != null && !(running && reader.initial?.seen != reader.latest)) {
                scroll.scrollTo(target)
                if (target in 1 until scroll.maxValue) {
                    reader.resumeAt = target
                    reader.restored = true
                }
            }
        }
        reader.restoring = false
        var previous: ReadingSample? = null
        snapshotFlow {
            ReadingSample(scroll.value, scroll.maxValue, scroll.isScrollInProgress, running, reader.sections.toMap())
        }.collectLatest { current ->
            if (reader.width != width) return@collectLatest
            reader.sample(current, previous)
            previous = current
            delay(250)
            reader.flush()
        }
    }
    LaunchedEffect(reader, reader.restored) {
        if (reader.restored) {
            delay(3000)
            reader.restored = false
        }
    }
}

@Composable
internal fun StudioUnreadDivider() {
    val color = MaterialTheme.colorScheme.primary
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        HorizontalDivider(Modifier.weight(1f), color = color.copy(alpha = .4f))
        Text("以下为新消息", color = color, style = MaterialTheme.typography.labelMedium)
        HorizontalDivider(Modifier.weight(1f), color = color.copy(alpha = .4f))
    }
}
