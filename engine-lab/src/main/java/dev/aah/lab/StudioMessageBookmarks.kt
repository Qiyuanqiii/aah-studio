package dev.aah.lab

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Collections
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class StudioBookmark(val turn: String, val fromUser: Boolean) {
    fun encode() = (if (fromUser) "q:" else "a:") + turn

    companion object {
        fun decode(value: String): StudioBookmark? {
            if (value.length <= 2 || !(value.startsWith("q:") || value.startsWith("a:"))) return null
            return StudioBookmark(value.drop(2), value.startsWith("q:"))
        }
    }
}

// Store references only. Previews are read from this conversation's public display ledger.
internal class StudioBookmarks(private val prefs: SharedPreferences, private val session: String) {
    var items by mutableStateOf(prefs.getStringSet(session, null).orEmpty()
        .mapNotNull(StudioBookmark::decode).toSet())
        private set

    fun set(mark: StudioBookmark, saved: Boolean) {
        items = if (saved) items + mark else items - mark
        val editor = prefs.edit()
        if (items.isEmpty()) editor.remove(session)
        else editor.putStringSet(session, items.mapTo(mutableSetOf()) { it.encode() })
        editor.apply()
    }
}

internal data class StudioBookmarkRow(
    val mark: StudioBookmark, val excerpt: String?, val cursors: List<String>,
)

// The current turn is rendered outside the history pager. Use the same boundaries as
// the pager so earlier/later navigation still works after jumping to an older message.
internal suspend fun StudioTaskStore.bookmarkRows(
    scope: StudioTaskScope, session: String, latest: String, bookmarks: Set<StudioBookmark>,
): List<StudioBookmarkRow> {
    class Hit(val mark: StudioBookmark, val excerpt: String?, val depth: Int)

    val context = currentCoroutineContext()
    context.ensureActive()
    val remaining = bookmarks.toMutableSet()
    val hits = mutableListOf<Hit>()
    val path = mutableListOf<String>()
    fun collect(turn: StudioConversationTurn) {
        for (user in listOf(true, false)) {
            val mark = StudioBookmark(turn.changeId, user)
            if (!remaining.remove(mark)) continue
            val text = if (user) turn.task else turn.reply
            val excerpt = text?.let { redactTaskText(it).trim().take(200).trimEnd(Char::isHighSurrogate) }
            hits += Hit(mark, excerpt, path.size)
        }
    }
    if (remaining.any { it.turn == latest }) {
        conversationPage(scope, session, before = latest, limit = 1).turns.singleOrNull()
            ?.takeIf { it.changeId == latest }?.let(::collect)
    }
    val visited = mutableSetOf<String>()
    while (remaining.isNotEmpty()) {
        context.ensureActive()
        val page = conversationPage(scope, session, excludeChangeId = latest, before = path.lastOrNull())
        page.turns.asReversed().forEach(::collect)
        if (remaining.isEmpty()) break
        val before = page.before ?: break
        if (!visited.add(before)) break
        path.add(before)
    }
    context.ensureActive()
    // Hits arrive in page order. Freeze only up to the last hit, even if stale bookmarks
    // made us scan much farther, and share one read-only prefix per matching page.
    val cursors = Collections.unmodifiableList(path.take(hits.lastOrNull()?.depth ?: 0))
    return buildList(bookmarks.size) {
        var prefix = emptyList<String>()
        for (hit in hits) {
            if (prefix.size != hit.depth) prefix = cursors.subList(0, hit.depth)
            add(StudioBookmarkRow(hit.mark, hit.excerpt, prefix))
        }
        remaining.forEach { add(StudioBookmarkRow(it, null, emptyList())) }
    }
}
