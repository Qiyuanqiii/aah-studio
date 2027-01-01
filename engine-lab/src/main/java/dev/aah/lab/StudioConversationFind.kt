package dev.aah.lab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val FIND_PAGE_SIZE = 8

internal data class StudioFindRequest(
    val session: String,
    val initialTerm: String,
    val changeId: String,
    val question: String,
    val liveText: String?,
) {
    fun matches(record: StudioTaskRecord?) =
        record != null && record.sessionId == session && record.changeId == changeId
}

// Keep counts rather than a copy of every message or an object per occurrence.
internal data class StudioFindGroup(val changeId: String, val fromUser: Boolean, val count: Int)
internal data class StudioFindIndex(val groups: List<StudioFindGroup>, val incomplete: Boolean = false) {
    private val ends = IntArray(groups.size).apply {
        var total = 0
        groups.forEachIndexed { index, group ->
            total = Math.addExact(total, group.count)
            this[index] = total
        }
    }
    val total = ends.lastOrNull() ?: 0

    fun position(index: Int): Pair<StudioFindGroup, Int> {
        require(index in 0 until total)
        val group = ends.lowerBound(index + 1)
        return groups[group] to (index - ends.getOrElse(group - 1) { 0 })
    }
}

private fun IntArray.lowerBound(value: Int): Int {
    val result = binarySearch(value)
    return if (result < 0) result.inv() else result
}

// Literal, case-insensitive KMP. A long repeated prefix or a message without hits must
// also be cancellable. Reset after each full match to preserve non-overlapping results.
internal class StudioFindPattern(private val term: String) {
    // A query may only match titles or be longer than every body. Publish a complete table
    // only after a body actually needs it; a cancelled build must not poison a later scan.
    // Empty is a compiled marker for malformed UTF-16; an empty query never builds a table.
    @Volatile private var cachedPrefix: IntArray? = null

    // One budget for all comparisons, including the failure links inside a single advance.
    internal class Checkpoints(private val checkActive: () -> Unit) {
        private var remaining = 1024
        fun step() {
            if (--remaining == 0) {
                checkActive()
                remaining = 1024
            }
        }
    }

    private fun fold(point: Int) = Character.toLowerCase(Character.toUpperCase(point))

    private fun advance(prefix: IntArray, matched: Int, point: Int, checks: Checkpoints): Int {
        var length = matched
        while (true) {
            checks.step()
            val expected = term.codePointAt(length)
            if (expected == point || fold(expected) == fold(point)) return length + Character.charCount(expected)
            if (length == 0) return 0
            length = prefix[length - 1]
        }
    }

    private fun isUnpairedSurrogate(point: Int) = point in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code

    private fun buildPrefix(checks: Checkpoints): IntArray {
        val first = term.codePointAt(0)
        if (isUnpairedSurrogate(first)) return IntArray(0)
        val prefix = IntArray(term.length)
        var i = Character.charCount(first)
        while (i < term.length) {
            val point = term.codePointAt(i)
            if (isUnpairedSurrogate(point)) return IntArray(0)
            val matched = advance(prefix, prefix[i - 1], point, checks)
            i += Character.charCount(point)
            prefix[i - 1] = matched
        }
        return prefix
    }

    suspend fun firstIndexIn(text: CharSequence): Int {
        scan(text) { return it }
        return -1
    }

    suspend inline fun scan(text: CharSequence, onMatch: (Int) -> Unit = {}): Int {
        val context = currentCoroutineContext()
        return scan(text, { context.ensureActive() }, onMatch)
    }

    internal inline fun scan(text: CharSequence, noinline checkActive: () -> Unit, onMatch: (Int) -> Unit): Int {
        checkActive()
        if (term.isEmpty() || term.length > text.length) return 0
        val checks = Checkpoints(checkActive)
        var count = 0
        val prefix = cachedPrefix ?: buildPrefix(checks).also { cachedPrefix = it }
        if (prefix.isEmpty()) return scanUtf16Windows(text, 0, checkActive, onMatch)

        var matched = 0
        var i = 0
        var nextStart = 0
        while (i < text.length) {
            val point = Character.codePointAt(text, i)
            if (isUnpairedSurrogate(point)) {
                // No pre-scan: a first hit can still return before reaching malformed text.
                // Earlier windows ending before this malformed unit were already searched.
                // Reconsider only windows which can include it, after the last emitted hit.
                val start = maxOf(nextStart, i - term.length + 1)
                return count + scanUtf16Windows(text, start, checkActive, onMatch)
            }
            i += Character.charCount(point)
            matched = advance(prefix, matched, point, checks)
            if (matched == term.length) {
                onMatch(i - matched)
                count++
                nextStart = i
                matched = 0
            }
        }
        return count
    }

    // A malformed UTF-16 unit can match a window boundary. Use the runtime's same
    // region comparison as String.indexOf(ignoreCase=true), including its case-pair
    // handling. Cancellation is checked around each window, no longer once per body.
    private inline fun scanUtf16Windows(
        text: CharSequence, start: Int, checkActive: () -> Unit, onMatch: (Int) -> Unit,
    ): Int {
        var count = 0
        var i = start
        while (i <= text.length - term.length) {
            checkActive()
            val found = text.regionMatches(i, term, 0, term.length, ignoreCase = true)
            checkActive()
            if (found) {
                onMatch(i)
                count++
                i += term.length
            } else i++
        }
        return count
    }
}

private fun StudioFindRequest.display(turn: StudioConversationTurn): StudioConversationTurn {
    // Empty is a snapshot of a running turn before its first token. Only null means read the ledger.
    val answer = if (turn.changeId == changeId) liveText ?: turn.reply else turn.reply
    return turn.copy(task = redactTaskText(turn.task), reply = answer?.let { redactTaskText(it) })
}

internal suspend fun StudioTaskStore.findInConversation(
    scope: StudioTaskScope, request: StudioFindRequest, term: String,
): StudioFindIndex {
    val context = currentCoroutineContext()
    context.ensureActive()
    if (term.isBlank()) return StudioFindIndex(emptyList())
    val pattern = StudioFindPattern(term)
    val groups = mutableListOf<StudioFindGroup>()
    val seen = hashSetOf<String>()
    var cursor: String? = null
    var singleReadsLeft = 0
    var complete = false
    search@ while (true) {
        context.ensureActive()
        val limit = if (singleReadsLeft > 0) 1 else FIND_PAGE_SIZE
        val page = try {
            conversationPage(scope, request.session, before = cursor, limit = limit)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            // An unreadable older turn can hide newer hits in this batch. Recover only up to the gap.
            if (limit == 1) break
            singleReadsLeft = limit
            continue
        }
        if (singleReadsLeft > 0) singleReadsLeft--
        for (raw in page.turns.asReversed()) {
            context.ensureActive()
            if (!seen.add(raw.changeId)) break@search
            val turn = request.display(raw)
            suspend fun add(text: String?, user: Boolean) {
                val count = text?.let { pattern.scan(it) } ?: 0
                if (count > 0) groups += StudioFindGroup(turn.changeId, user, count)
            }
            // Same order as the conversation history snippet: newest turn, question before answer.
            add(turn.task, true)
            add(turn.reply, false)
        }
        if (page.incomplete || page.turns.isEmpty()) break
        cursor = page.before
        if (cursor == null) {
            complete = request.changeId in seen
            break
        }
        if (cursor in seen) break
    }
    context.ensureActive()
    return StudioFindIndex(groups, incomplete = !complete)
}

internal fun StudioTaskStore.readFindTurn(
    scope: StudioTaskScope, request: StudioFindRequest, group: StudioFindGroup,
): StudioConversationTurn? {
    // The ledger cursor is inclusive. Check the identity again after any concurrent history edits.
    val turn = conversationPage(scope, request.session, before = group.changeId, limit = 1)
        .turns.singleOrNull()?.takeIf { it.changeId == group.changeId } ?: return null
    return request.display(turn)
}

// Keep one compact offset array for the displayed message, shared across next/previous.
internal class StudioFindMessage(val question: String, val text: String, val offsets: IntArray) {
    fun window(occurrence: Int, length: Int): StudioFindWindow {
        // Bound layout work even for alternating hits that cannot share a highlight span.
        val start = offsets.getOrNull(occurrence - 64) ?: 0
        val end = offsets.getOrNull(occurrence + 129) ?: text.length
        return studioFindWindow(text, offsets[occurrence], length, start, end)
    }
}

internal suspend fun StudioTaskStore.readFindMessage(
    scope: StudioTaskScope, request: StudioFindRequest, group: StudioFindGroup, term: String,
): StudioFindMessage? {
    currentCoroutineContext().ensureActive()
    val turn = readFindTurn(scope, request, group) ?: return null
    val text = if (group.fromUser) turn.task else turn.reply ?: return null
    val offsets = IntArray(group.count)
    var next = 0
    val count = StudioFindPattern(term).scan(text) {
        if (next < offsets.size) offsets[next++] = it
    }
    if (count != group.count) return null
    return StudioFindMessage(turn.task.take(160), text, offsets)
}

internal data class StudioFindWindow(val text: String, val start: Int, val selected: Int)

// The previous hits may be hundreds of thousands of characters away. Seek straight to
// the window, then merge adjacent equal highlights so dense results stay cheap to lay out.
internal fun StudioFindWindow.forEachHighlight(
    offsets: IntArray, length: Int, highlight: (start: Int, end: Int, selected: Boolean) -> Unit,
) {
    var i = offsets.lowerBound(start)
    val last = text.length - length
    while (i < offsets.size) {
        val from = offsets[i++] - start
        if (from > last) break
        var end = from + length
        if (from != selected) {
            while (i < offsets.size && end <= last && end != selected && offsets[i] - start == end) {
                end += length
                i++
            }
        }
        highlight(from, end, from == selected)
    }
}

// Keep the entire match together, even across archive page boundaries or a long unbroken line.
internal fun studioFindWindow(
    text: String, offset: Int, length: Int, lower: Int = 0, upper: Int = text.length,
): StudioFindWindow {
    var start = (offset - 2048).coerceAtLeast(lower)
    var end = (offset + length + 4096).coerceAtMost(upper)
    if (start > 0 && text[start].isLowSurrogate()) start--
    if (end < text.length && text[end].isLowSurrogate()) end++
    return StudioFindWindow(text.substring(start, end), start, offset - start)
}
