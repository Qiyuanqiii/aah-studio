package dev.aah.lab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import kotlin.math.roundToInt

/** The vertical offset is relative to one turn. No message, title or model text is stored. */
internal data class StudioReadingPosition(
    val turn: String,
    val offset: Int,
    val height: Int,
    val width: Int,
    val atEnd: Boolean,
    val seen: String,
    val pendingReply: Boolean,
    val cursors: List<String> = emptyList(),
    val section: Int = 0,
) {
    fun target(turnTop: Int, turnHeight: Int, newWidth: Int, end: Int, latest: String): Int {
        if (atEnd && latest == seen && !pendingReply) return end
        // A growing answer should not move the reader. Only scale when the text reflows.
        val delta = if (newWidth == width) offset else (offset.toDouble() * turnHeight / height).roundToInt()
        return (turnTop.toLong() + delta.coerceIn(0, turnHeight)).coerceIn(0, end.toLong()).toInt()
    }

    fun firstUnread(history: List<String>, latest: String, olderPage: Boolean = false): String? {
        if (seen == latest) return null
        val index = history.indexOf(seen)
        // A manually selected older page can predate the entire unread range.
        if (index < 0 && olderPage) return latest
        return history.getOrNull(index + 1) ?: latest
    }

    fun encode() = buildJsonObject {
        put("turn", turn)
        put("offset", offset)
        put("height", height)
        put("width", width)
        put("atEnd", atEnd)
        put("seen", seen)
        put("pendingReply", pendingReply)
        put("cursors", JsonArray(cursors.map { JsonPrimitive(it) }))
        put("section", section)
    }.toString()

    companion object {
        fun decode(raw: String?): StudioReadingPosition? {
            if (raw == null) return null
            return runCatching {
                val data = Json.parseToJsonElement(raw).jsonObject
                fun field(key: String) = data.getValue(key).jsonPrimitive
                StudioReadingPosition(
                    field("turn").content, field("offset").int, field("height").int, field("width").int,
                    field("atEnd").boolean, field("seen").content, field("pendingReply").boolean,
                    data.getValue("cursors").jsonArray.map { it.jsonPrimitive.content }, field("section").int,
                ).takeIf { it.turn.isNotBlank() && it.seen.isNotBlank() && it.height > 0 &&
                    it.width > 0 && it.offset in 0..it.height && it.section >= 0 }
            }.getOrNull()
        }
    }
}

internal data class StudioHistoryPage(
    val cursors: List<String>,
    val page: StudioConversationPage,
    // A readable suffix can contain the anchor without confirming all rows on its page.
    val needsRetry: Boolean = page.incomplete,
) {
    fun restoredPosition(mark: StudioReadingPosition, latest: String): StudioReadingPosition? = when {
        needsRetry -> mark // The visible fallback is not a new reading position.
        mark.turn == latest || page.turns.any { it.changeId == mark.turn } -> mark.copy(cursors = cursors)
        else -> null
    }
}

// An explicit page (even the empty path) takes precedence over restoring the saved anchor.
internal suspend fun loadStudioHistoryPage(
    requested: List<String>?, mark: StudioReadingPosition?, latest: String,
    read: suspend (String?) -> StudioConversationPage,
): StudioHistoryPage {
    if (requested == null && mark != null) return mark.restoreCursors(latest, read)
    val path = requested.orEmpty()
    return StudioHistoryPage(path, read(path.lastOrNull()))
}

// Appending a turn shifts every page boundary, including the one before the first saved cursor.
// Follow the current history from its head and reuse the page that contains the saved turn.
internal suspend fun StudioReadingPosition.restoreCursors(
    latest: String, read: suspend (String?) -> StudioConversationPage,
): StudioHistoryPage {
    // The active turn is rendered outside the pager and is present beside *every* archive page.
    // If it owns the scroll anchor, the last saved inclusive cursor identifies the selected page.
    val anchor = if (turn == latest) cursors.lastOrNull() else turn
    val path = mutableListOf<String>()
    val visited = mutableSetOf<String>()
    currentCoroutineContext().ensureActive()
    val first = read(null)
    var page = first
    while (true) {
        currentCoroutineContext().ensureActive()
        if (anchor == null || page.turns.any { it.changeId == anchor }) return StudioHistoryPage(path, page)
        if (page.incomplete) return StudioHistoryPage(emptyList(), first, needsRetry = true)
        // A gap newer than the first readable page does not invalidate a positive hit above.
        // However, exhausting this older chain cannot prove that the saved turn was removed.
        val before = page.before ?: return StudioHistoryPage(emptyList(), first, needsRetry = first.usedOlderHead)
        if (!visited.add(before)) return StudioHistoryPage(emptyList(), first, needsRetry = true)
        path.add(before)
        page = try {
            read(before)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A failed older link must not hide the readable first page.
            currentCoroutineContext().ensureActive()
            return StudioHistoryPage(emptyList(), first, needsRetry = true)
        }
    }
}

internal data class ReadingSample(
    val y: Int, val end: Int, val scrolling: Boolean, val running: Boolean,
    val sections: Map<String, Int>,
) {
    // Resizing can clamp the position to the new end, even to zero. Preserve the
    // original anchor until the reader actually moves in the new viewport.
    fun movedSince(previous: ReadingSample?) = previous != null && end > 0 &&
        y != previous.y && (scrolling || previous.scrolling || end == previous.end)
}
