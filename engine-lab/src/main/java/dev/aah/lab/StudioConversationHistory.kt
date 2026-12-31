package dev.aah.lab

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class ConversationPeriod(@androidx.annotation.StringRes val label: Int) {
    PINNED(R.string.studio_home_period_pinned),
    TODAY(R.string.studio_home_period_today),
    YESTERDAY(R.string.studio_home_period_yesterday),
    WEEK(R.string.studio_home_period_week),
    OLDER(R.string.studio_home_period_older),
}

internal fun conversationGroups(
    records: List<StudioTaskSummary>, today: LocalDate, zone: ZoneId,
): Map<ConversationPeriod, List<StudioTaskSummary>> = records
    .sortedWith(compareByDescending<StudioTaskSummary> { it.pinned }.thenByDescending { it.updatedAtMillis })
    .groupBy {
        val date = Instant.ofEpochMilli(it.updatedAtMillis).atZone(zone).toLocalDate()
        when {
            it.pinned -> ConversationPeriod.PINNED
            date >= today -> ConversationPeriod.TODAY
            date == today.minusDays(1) -> ConversationPeriod.YESTERDAY
            ChronoUnit.DAYS.between(date, today) < 7 -> ConversationPeriod.WEEK
            else -> ConversationPeriod.OLDER
        }
    }

// Search only the user-visible transcript. Never index model context, tool arguments or receipts.
internal suspend fun StudioTaskStore.searchConversations(
    scope: StudioTaskScope, sessions: List<StudioTaskSummary>, query: String,
): List<StudioTaskSummary> {
    currentCoroutineContext().ensureActive()
    if (sessions.isEmpty()) return sessions
    val term = query.trim()
    if (term.isEmpty()) return sessions
    var pattern: StudioFindPattern? = null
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
                    if (text.length < term.length) continue
                    val matcher = pattern ?: StudioFindPattern(term).also { pattern = it }
                    val index = matcher.firstIndexIn(text)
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
