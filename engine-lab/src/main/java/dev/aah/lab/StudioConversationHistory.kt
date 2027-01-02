package dev.aah.lab

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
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

internal data class StudioConversationSearchResult(
    val rows: List<StudioTaskSummary>, val incomplete: Boolean = false,
)

// A failed row action and a partial search can coexist. Show one retry without hiding either.
internal fun conversationHistoryNotice(actionError: String, result: StudioConversationSearchResult?, partial: String): String? =
    when {
        result?.incomplete != true -> actionError.takeIf { it.isNotBlank() }
        actionError.isBlank() -> partial
        else -> "$partial\n$actionError"
    }

private const val SEARCH_PAGE_SIZE = 8

// Search only the user-visible transcript. Never index model context, tool arguments or receipts.
internal suspend fun StudioTaskStore.searchConversations(
    scope: StudioTaskScope, sessions: List<StudioTaskSummary>, query: String,
): StudioConversationSearchResult {
    val context = currentCoroutineContext()
    context.ensureActive()
    if (sessions.isEmpty()) return StudioConversationSearchResult(sessions)
    val term = query.trim()
    if (term.isEmpty()) return StudioConversationSearchResult(sessions)
    var pattern: StudioFindPattern? = null
    var incomplete = false
    val rows = sessions.mapNotNull { session ->
        context.ensureActive()
        if (session.task.contains(term, ignoreCase = true)) return@mapNotNull session
        if (session.originalTitle.contains(term, ignoreCase = true))
            return@mapNotNull session.copy(match = session.originalTitle)
        val pageStarts = hashSetOf<String>()
        var cursor: String? = null
        var singleReadsLeft = 0
        while (true) {
            context.ensureActive()
            val limit = if (singleReadsLeft > 0) 1 else SEARCH_PAGE_SIZE
            val page = try {
                conversationPage(scope, session.sessionId, before = cursor, limit = limit, preserveSearchHead = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                // A malformed older turn can hide newer matches. Retry only this page one turn at a time.
                if (limit > 1) {
                    singleReadsLeft = limit
                    continue
                }
                incomplete = true
                break
            }
            if (singleReadsLeft > 0) singleReadsLeft--
            for (turn in page.turns.asReversed()) {
                // A cycle can revisit an earlier page's start in the middle of this page.
                if (turn.changeId in pageStarts) {
                    incomplete = true
                    return@mapNotNull null
                }
                for (text in listOfNotNull(turn.task, turn.reply)) {
                    if (text.length < term.length) continue
                    val matcher = pattern ?: StudioFindPattern(term).also { pattern = it }
                    val index = matcher.firstIndexIn(text)
                    if (index < 0) continue
                    return@mapNotNull session.copy(match = conversationSnippet(text, index, term.length))
                }
            }
            // A match in the readable suffix is enough. Only an unresolved search needs older turns.
            page.turns.lastOrNull()?.let { pageStarts += it.changeId }
            cursor = page.before
            if (page.incomplete || page.turns.isEmpty() || (cursor != null && cursor in pageStarts)) {
                incomplete = true
                break
            }
            if (cursor == null) break
        }
        null
    }
    context.ensureActive()
    return StudioConversationSearchResult(rows, incomplete)
}

internal fun conversationSnippet(text: String, index: Int, length: Int): String {
    val start = (index - 18).coerceAtLeast(0)
    val end = (index + length + 54).coerceAtMost(text.length)
    val snippet = text.substring(start, end).trimStart { it.isLowSurrogate() }
        .trimEnd { it.isHighSurrogate() }.replace('\n', ' ')
    return (if (start > 0) "…" else "") + snippet + (if (end < text.length) "…" else "")
}
