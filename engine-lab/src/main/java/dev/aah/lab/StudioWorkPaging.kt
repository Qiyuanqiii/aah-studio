package dev.aah.lab

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A null page normally follows the live head. Navigation holds only the visible page and return cursors. */
internal class StudioWorkPaging private constructor(
    val page: StudioPublicWorkPage?,
    private val newer: Link?,
    val recoveredHead: StudioPublicWorkPage? = null,
    private val retryFrom: Retry? = null,
) {
    constructor() : this(null, null)

    private class Link(val cursor: StudioPublicWorkCursor, val next: Link?)
    // Retry the same hop, not another page. Never retain the previous hop's own retry snapshot.
    private class Retry(val origin: StudioWorkPaging, val earlierHead: StudioPublicWorkPage?)
    val incomplete: Boolean get() = retryFrom != null
    val followsLive: Boolean get() = page == null && recoveredHead == null

    fun visible(cached: StudioPublicWorkPage?): StudioPublicWorkPage? = page ?: recoveredHead ?: cached

    fun canRelease(cached: StudioPublicWorkPage?): Boolean =
        !incomplete && recoveredHead != null && recoveredHead.sameWindow(cached)

    // A pinned tip may be only the unread suffix of the cached window. An older or overlapping
    // cache is not evidence of another page; wait until its last recorded row actually advances.
    fun hasNewer(cached: StudioPublicWorkPage?): Boolean =
        page != null || (recoveredHead != null && cached != null &&
            cached.attempts.isNotEmpty() && cached.last > recoveredHead.last)

    private fun canRetry(origin: StudioWorkPaging, earlierHead: StudioPublicWorkPage? = null): StudioWorkPaging {
        val cleanOrigin = StudioWorkPaging(origin.page, origin.newer, origin.recoveredHead)
        return StudioWorkPaging(page, newer, recoveredHead, Retry(cleanOrigin, earlierHead))
    }

    suspend fun retry(latest: () -> StudioPublicWorkPage?, readPage: StudioWorkPageReader): StudioWorkPaging {
        val retry = retryFrom ?: return this
        return retry.earlierHead?.let { retry.origin.earlier(it, readPage) } ?: retry.origin.later(latest, readPage)
    }

    suspend fun earlier(head: StudioPublicWorkPage, readPage: StudioWorkPageReader): StudioWorkPaging {
        currentCoroutineContext().ensureActive()
        val visible = page ?: recoveredHead ?: head
        val cursor = visible.before ?: return this
        val older = readPage.checked(cursor)
        check(older.last < visible.first)
        val returnPath = page?.let { Link(it.last, newer) }
        if (older.endsAt(cursor)) return StudioWorkPaging(older, returnPath)
        // The missing inclusive endpoint is still ahead of this page, even if other return
        // links already exist. Revisit that exact endpoint before stepping past the gap.
        return StudioWorkPaging(older, Link(cursor, returnPath)).canRetry(this, visible)
    }

    suspend fun later(head: StudioPublicWorkPage, readPage: StudioWorkPageReader) = later({ head }, readPage)

    suspend fun later(latest: () -> StudioPublicWorkPage?, readPage: StudioWorkPageReader): StudioWorkPaging {
        currentCoroutineContext().ensureActive()
        val boundary = (page ?: recoveredHead)?.last ?: return this
        var link = newer
        var missingLink = false
        while (link != null) {
            val next = readPage.bounded(link.cursor)
            if (next.attempts.isNotEmpty() && next.last > boundary) {
                val reached = next.endsAt(link.cursor)
                val result = StudioWorkPaging(next.after(boundary), if (reached) link.next else link)
                return if (!missingLink && reached && !next.missingOverlap(boundary)) result else result.canRetry(this)
            }
            // Every row in this saved hop may be missing. Keep walking to the next readable hop.
            missingLink = true
            link = link.next
        }

        // The Compose head is throttled. A non-null display cache can still be several pages behind.
        // Read the recorded head on the final hop, and retain that snapshot if the display cache disagrees.
        var head = readPage.checked(null)
        var walked = false
        var result = adjacent(head, boundary) { cursor -> walked = true; readPage(cursor) }
        if (result.followsLive && walked) {
            // The predecessor chain may cross a suspension while another recorded page is appended.
            val refreshed = readPage.checked(null)
            if (!refreshed.sameWindow(head)) result = adjacent(refreshed, boundary, readPage)
            head = refreshed
        }
        if (!result.followsLive) return if (missingLink) result.canRetry(this) else result
        if (missingLink) return StudioWorkPaging(null, null, recoveredHead = head).canRetry(this)
        return if (head.sameWindow(latest())) result else StudioWorkPaging(null, null, recoveredHead = head)
    }

    private suspend fun adjacent(
        head: StudioPublicWorkPage, boundary: StudioPublicWorkCursor, readPage: StudioWorkPageReader,
    ): StudioWorkPaging {
        check(head.last >= boundary)
        if (head.last == boundary) {
            // Repeating a tap cannot replace a trimmed suffix with an older, overlapping prefix.
            return if (page == null) this else StudioWorkPaging(null, null, recoveredHead = page, retryFrom = retryFrom)
        }
        var candidate = head
        var path: Link? = null
        var missing = false
        while (candidate.first > boundary) {
            val cursor = candidate.before ?: break
            if (cursor == boundary) break
            val previous = readPage.bounded(cursor)
            if (previous.attempts.isEmpty()) {
                missing = true
                break
            }
            check(previous.last < candidate.first)
            val reached = previous.endsAt(cursor)
            if (!reached) missing = true
            if (previous.last <= boundary) break
            if (candidate !== head) path = Link(candidate.last, path)
            if (!reached) path = Link(cursor, path)
            candidate = previous
        }
        val visible = candidate.after(boundary)
        val partial = missing || candidate.missingOverlap(boundary)
        val result = when {
            candidate !== head -> StudioWorkPaging(visible, path)
            visible !== head || partial -> StudioWorkPaging(null, null, recoveredHead = visible)
            else -> StudioWorkPaging()
        }
        return if (partial) result.canRetry(this) else result
    }
}

/** Allow a real predecessor when the inclusive cursor row is absent; never accept a future or empty page. */
private suspend fun StudioWorkPageReader.checked(cursor: StudioPublicWorkCursor?): StudioPublicWorkPage =
    bounded(cursor).also { check(it.attempts.isNotEmpty()) }

private suspend fun StudioWorkPageReader.bounded(cursor: StudioPublicWorkCursor?): StudioPublicWorkPage {
    currentCoroutineContext().ensureActive()
    val page = this(cursor)
    currentCoroutineContext().ensureActive()
    if (page.attempts.isNotEmpty() && cursor != null) check(page.last.attempt < cursor.attempt ||
        (page.last.attempt == cursor.attempt && (cursor.rowId == null || page.last <= cursor)))
    return page
}

private fun StudioPublicWorkPage.sameWindow(other: StudioPublicWorkPage?): Boolean =
    other != null && before == other.before && attempts == other.attempts

private fun StudioPublicWorkPage.endsAt(cursor: StudioPublicWorkCursor): Boolean =
    last.attempt == cursor.attempt && (cursor.rowId == null || cursor.rowId == last.rowId)

private val StudioPublicWorkPage.first: StudioPublicWorkCursor
    get() = attempts.first().let { StudioPublicWorkCursor(it.number, it.steps.firstOrNull()?.id) }

private val StudioPublicWorkPage.last: StudioPublicWorkCursor
    get() = attempts.last().let { StudioPublicWorkCursor(it.number, it.steps.lastOrNull()?.id) }

private operator fun StudioPublicWorkCursor.compareTo(other: StudioPublicWorkCursor): Int =
    compareValuesBy(this, other, { it.attempt }, { it.rowId })

private fun StudioPublicWorkPage.missingOverlap(boundary: StudioPublicWorkCursor): Boolean =
    first <= boundary && attempts.none { attempt ->
        attempt.number == boundary.attempt &&
            (if (boundary.rowId == null) attempt.steps.isEmpty() else attempt.steps.any { it.id == boundary.rowId })
    }

/** Compare actual (attempt, row) positions rather than inferring missing records from sparse IDs. */
private fun StudioPublicWorkPage.after(boundary: StudioPublicWorkCursor): StudioPublicWorkPage {
    if (first > boundary) return this
    val visible = attempts.mapNotNull { attempt ->
        when {
            attempt.number > boundary.attempt -> attempt
            attempt.number < boundary.attempt -> null
            else -> attempt.steps.filter { boundary.rowId == null || it.id > boundary.rowId }
                .takeIf { it.isNotEmpty() }?.let { attempt.copy(steps = it) }
        }
    }
    check(visible.isNotEmpty())
    return copy(attempts = visible, before = boundary)
}
