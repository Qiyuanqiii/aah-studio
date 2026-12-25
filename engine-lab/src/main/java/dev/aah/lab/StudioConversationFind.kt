package dev.aah.lab

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class StudioFindRequest(
    val session: String,
    val initialTerm: String,
    val changeId: String,
    val question: String,
    val liveText: String?,
)

// Keep counts rather than a copy of every message or an object per occurrence.
internal data class StudioFindGroup(val changeId: String, val fromUser: Boolean, val count: Int)
internal data class StudioFindIndex(val groups: List<StudioFindGroup>) {
    val total = groups.sumOf { it.count }

    fun position(index: Int): Pair<StudioFindGroup, Int> {
        require(index in 0 until total)
        var remaining = index
        for (group in groups) {
            if (remaining < group.count) return group to remaining
            remaining -= group.count
        }
        error("搜索结果已更改")
    }
}

internal fun studioFindOffsets(text: String, term: String): Sequence<Int> = sequence {
    if (term.isEmpty()) return@sequence
    var offset = text.indexOf(term, ignoreCase = true)
    while (offset >= 0) {
        yield(offset)
        offset = text.indexOf(term, offset + term.length, ignoreCase = true)
    }
}

private fun StudioFindRequest.display(turn: StudioConversationTurn): StudioConversationTurn {
    val answer = if (turn.changeId == changeId) liveText?.takeIf { it.isNotBlank() } ?: turn.reply else turn.reply
    return turn.copy(task = redactTaskText(turn.task), reply = answer?.let { redactTaskText(it) })
}

internal suspend fun StudioTaskStore.findInConversation(
    scope: StudioTaskScope, request: StudioFindRequest, term: String,
): StudioFindIndex {
    if (term.isBlank()) return StudioFindIndex(emptyList())
    val groups = mutableListOf<StudioFindGroup>()
    val seen = hashSetOf<String>()
    var cursor: String? = null
    do {
        currentCoroutineContext().ensureActive()
        val page = conversationPage(scope, request.session, before = cursor)
        for (raw in page.turns.asReversed()) {
            currentCoroutineContext().ensureActive()
            if (!seen.add(raw.changeId)) continue
            val turn = request.display(raw)
            fun add(text: String?, user: Boolean) {
                val count = text?.let { studioFindOffsets(it, term).count() } ?: 0
                if (count > 0) groups += StudioFindGroup(turn.changeId, user, count)
            }
            // Same order as the conversation history snippet: newest turn, question before answer.
            add(turn.task, true)
            add(turn.reply, false)
        }
        cursor = page.before
    } while (cursor != null && cursor !in seen)
    return StudioFindIndex(groups)
}

internal fun StudioTaskStore.readFindTurn(
    scope: StudioTaskScope, request: StudioFindRequest, group: StudioFindGroup,
): StudioConversationTurn? {
    // The ledger cursor is inclusive. Check the identity again after any concurrent history edits.
    val turn = conversationPage(scope, request.session, before = group.changeId, limit = 1)
        .turns.singleOrNull()?.takeIf { it.changeId == group.changeId } ?: return null
    return request.display(turn)
}

internal data class StudioFindWindow(val text: String, val start: Int, val selected: Int)

// Keep the entire match together, even across archive page boundaries or a long unbroken line.
internal fun studioFindWindow(text: String, offset: Int, length: Int): StudioFindWindow {
    var start = (offset - 2048).coerceAtLeast(0)
    var end = (offset + length + 4096).coerceAtMost(text.length)
    if (start > 0 && text[start].isLowSurrogate()) start--
    if (end < text.length && text[end].isLowSurrogate()) end++
    return StudioFindWindow(text.substring(start, end), start, offset - start)
}
