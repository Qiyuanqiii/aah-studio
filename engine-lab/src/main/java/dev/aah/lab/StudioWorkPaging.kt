package dev.aah.lab

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A null page follows the live head. Keep only the visible archive page and the cursors back to it. */
internal class StudioWorkPaging private constructor(
    val page: StudioPublicWorkPage?,
    private val newer: Link?,
    val recoveredHead: StudioPublicWorkPage? = null,
) {
    constructor() : this(null, null)

    private class Link(val cursor: StudioPublicWorkCursor, val next: Link?)

    suspend fun earlier(head: StudioPublicWorkPage, readPage: StudioWorkPageReader): StudioWorkPaging {
        currentCoroutineContext().ensureActive()
        val visible = page ?: head
        val cursor = visible.before ?: return this
        val older = readPage.checked(cursor)
        check(older.last < visible.first)
        return StudioWorkPaging(older, page?.let { Link(it.last, newer) })
    }

    suspend fun later(head: StudioPublicWorkPage, readPage: StudioWorkPageReader) = later({ head }, readPage)

    suspend fun later(latest: () -> StudioPublicWorkPage?, readPage: StudioWorkPageReader): StudioWorkPaging {
        currentCoroutineContext().ensureActive()
        val boundary = page?.last ?: return this
        if (newer != null) {
            val next = readPage.checked(newer.cursor)
            return StudioWorkPaging(next.after(boundary), newer.next)
        }

        val head = latest() ?: readPage(null)
        currentCoroutineContext().ensureActive()
        val result = adjacent(head, boundary, readPage)
        if (result.page != null) return result
        // A cross-attempt read may have suspended. Recheck once before switching back to live.
        val current = latest() ?: return StudioWorkPaging(null, null, recoveredHead = head)
        return if (current.before == head.before) result else adjacent(current, boundary, readPage)
    }

    private suspend fun adjacent(
        head: StudioPublicWorkPage, boundary: StudioPublicWorkCursor, readPage: StudioWorkPageReader,
    ): StudioWorkPaging {
        // The head may have advanced by several pages. Walk its actual predecessor chain once,
        // retaining just the return cursors. A null row ID denotes the last row of another attempt.
        var candidate = head
        var path: Link? = null
        while (candidate.before != boundary) {
            val previous = readPage.checked(checkNotNull(candidate.before))
            if (previous.last == boundary) break
            check(previous.last < candidate.first && previous.last > boundary)
            if (candidate !== head) path = Link(candidate.last, path)
            candidate = previous
            if (candidate.first <= boundary) return StudioWorkPaging(candidate.after(boundary), path)
        }
        return if (candidate === head) StudioWorkPaging() else StudioWorkPaging(candidate, path)
    }
}

private suspend fun StudioWorkPageReader.checked(cursor: StudioPublicWorkCursor): StudioPublicWorkPage {
    currentCoroutineContext().ensureActive()
    val page = this(cursor)
    currentCoroutineContext().ensureActive()
    check(page.last.attempt == cursor.attempt && (cursor.rowId == null || cursor.rowId == page.last.rowId))
    return page
}

private val StudioPublicWorkPage.first: StudioPublicWorkCursor
    get() = attempts.first().let { StudioPublicWorkCursor(it.number, it.steps.firstOrNull()?.id) }

private val StudioPublicWorkPage.last: StudioPublicWorkCursor
    get() = attempts.last().let { StudioPublicWorkCursor(it.number, it.steps.lastOrNull()?.id) }

private operator fun StudioPublicWorkCursor.compareTo(other: StudioPublicWorkCursor): Int =
    compareValuesBy(this, other, { it.attempt }, { it.rowId })

/** Trim overlap only at an actual recorded step, keeping the old page reachable on a reverse tap. */
private fun StudioPublicWorkPage.after(boundary: StudioPublicWorkCursor): StudioPublicWorkPage {
    if (first > boundary) return this
    val attempt = attempts.first { it.number == boundary.attempt }
    val index = attempt.steps.indexOfFirst { it.id == boundary.rowId }
    check(index >= 0 || (boundary.rowId == null && attempt.steps.isEmpty()))
    val suffix = attempt.steps.drop(index + 1)
    val visible = buildList {
        if (suffix.isNotEmpty()) add(attempt.copy(steps = suffix))
        addAll(attempts.filter { it.number > boundary.attempt })
    }
    check(visible.isNotEmpty())
    return copy(attempts = visible, before = boundary)
}
