package dev.aah.lab

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun conversationGroups(
    records: List<StudioTaskSummary>, today: LocalDate, zone: ZoneId,
): Map<String, List<StudioTaskSummary>> = records
    .sortedWith(compareByDescending<StudioTaskSummary> { it.pinned }.thenByDescending { it.updatedAtMillis })
    .groupBy {
        val date = Instant.ofEpochMilli(it.updatedAtMillis).atZone(zone).toLocalDate()
        when {
            it.pinned -> "已置顶"
            date >= today -> "今天"
            date == today.minusDays(1) -> "昨天"
            ChronoUnit.DAYS.between(date, today) < 7 -> "近 7 天"
            else -> "更早"
        }
    }

// Search only the user-visible transcript. Never index model context, tool arguments or receipts.
internal suspend fun StudioTaskStore.searchConversations(
    scope: StudioTaskScope, sessions: List<StudioTaskSummary>, query: String,
): List<StudioTaskSummary> {
    val term = query.trim()
    if (term.isEmpty()) return sessions
    return sessions.mapNotNull { session ->
        currentCoroutineContext().ensureActive()
        if (session.task.contains(term, ignoreCase = true)) return@mapNotNull session
        if (session.originalTitle.contains(term, ignoreCase = true))
            return@mapNotNull session.copy(match = session.originalTitle)
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            currentCoroutineContext().ensureActive()
            val page = conversationPage(scope, session.sessionId, before = cursor)
            for (turn in page.turns.asReversed()) {
                for (text in listOfNotNull(turn.task, turn.reply)) {
                    val index = text.indexOf(term, ignoreCase = true)
                    if (index < 0) continue
                    return@mapNotNull session.copy(match = conversationSnippet(text, index, term.length))
                }
            }
            cursor = page.before
        } while (cursor != null && seen.add(cursor))
        null
    }
}

internal fun conversationSnippet(text: String, index: Int, length: Int): String {
    val start = (index - 18).coerceAtLeast(0)
    val end = (index + length + 54).coerceAtMost(text.length)
    val snippet = text.substring(start, end).trimStart { it.isLowSurrogate() }
        .trimEnd { it.isHighSurrogate() }.replace('\n', ' ')
    return (if (start > 0) "…" else "") + snippet + (if (end < text.length) "…" else "")
}
