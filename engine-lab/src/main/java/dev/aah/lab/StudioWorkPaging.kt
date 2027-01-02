package dev.aah.lab

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** View-local order for already-requested head reads. An earlier, slow cache read cannot
 * acquire a newer version than a navigation read that observed the source after it. */
internal class StudioWorkDisplaySource(private val readPage: StudioWorkPageReader) {
    private val gate = Mutex()
    private var sequence = 0L

    suspend fun readHead(): StudioWorkDisplayHead = gate.withLock {
        val page = readPage(null)
        StudioWorkDisplayHead(page, ++sequence)
    }

    suspend fun navigate(move: suspend (StudioWorkPageReader) -> StudioWorkPaging): StudioWorkPaging {
        var head: StudioWorkDisplayHead? = null
        val result = move { cursor ->
            if (cursor != null) readPage(cursor) else requireNotNull(readHead().also { head = it }.page)
        }
        return head?.let(result::atHead) ?: result
    }
}

internal data class StudioWorkDisplayHead(
    val page: StudioPublicWorkPage? = null,
    val sequence: Long = 0L,
    val unavailable: Boolean = false,
)

/** A null page normally follows the live head. Navigation holds only the visible page and return cursors. */
internal class StudioWorkPaging private constructor(
    val page: StudioPublicWorkPage?,
    private val newer: Link?,
    val recoveredHead: StudioPublicWorkPage? = null,
    private val retryFrom: Retry? = null,
    private val pin: HeadPin? = null,
) {
    constructor() : this(null, null)

    private class HeadPin(val sequence: Long, val wholeWindow: Boolean)
    private class Link(val cursor: StudioPublicWorkCursor, val next: Link?)
    // Retry the same hop, not another page. Never retain the previous hop's own retry snapshot.
    private class Retry(val origin: StudioWorkPaging, val earlierHead: StudioPublicWorkPage?)
    val incomplete: Boolean get() = retryFrom != null
    val followsLive: Boolean get() = page == null && recoveredHead == null

    fun visible(cached: StudioPublicWorkPage?): StudioPublicWorkPage? = page ?: recoveredHead ?: cached

    internal fun atHead(head: StudioWorkDisplayHead): StudioWorkPaging {
        val shown = recoveredHead ?: return this
        if (incomplete) return this
        val whole = shown.samePositions(head.page)
        // A trimmed suffix has a source order too, but is not a full-window metadata sample.
        return StudioWorkPaging(null, null, recoveredHead = if (whole) head.page else shown,
            pin = HeadPin(head.sequence, whole))
    }

    fun canRelease(cached: StudioPublicWorkPage?, sequence: Long = 0L): Boolean {
        val shown = recoveredHead ?: return false
        if (incomplete) return false
        val stamp = pin ?: return shown.sameWindow(cached)
        if (sequence < stamp.sequence) return false
        return shown.sameWindow(cached) ||
            (stamp.wholeWindow && sequence > stamp.sequence && shown.samePositions(cached))
    }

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
        var checkedThrough: StudioPublicWorkCursor? = null
        while (link != null) {
            val next = readPage.bounded(link.cursor)
            if (next.attempts.isNotEmpty() && next.last > boundary) {
                // A saved endpoint may now yield a later first row: intermediate rows that
                // were missing on the way out became readable. Never step across that seam.
                val seam = next.unreadSeam(boundary, link, checkedThrough)
                if (seam != null) return bridge(boundary, link, seam, next, missingLink, readPage)
                return saved(next, boundary, link, missingLink)
            }
            // Every row in this saved hop may be missing. Keep walking to the next readable hop.
            missingLink = true
            checkedThrough = link.cursor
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

    private fun saved(
        next: StudioPublicWorkPage, boundary: StudioPublicWorkCursor, link: Link, missing: Boolean,
    ): StudioWorkPaging {
        val reached = next.endsAt(link.cursor)
        val result = StudioWorkPaging(next.after(boundary), if (reached) link.next else link)
        return if (!missing && reached && !next.missingOverlap(boundary)) result else result.canRetry(this)
    }

    // Resolve one predecessor inside the saved window per tap; never scan arbitrarily far.
    // For a wider remaining seam, retain the visible page and a retry that advances the seek.
    private suspend fun bridge(
        boundary: StudioPublicWorkCursor, link: Link, seam: StudioPublicWorkCursor,
        next: StudioPublicWorkPage, missing: Boolean, readPage: StudioWorkPageReader,
    ): StudioWorkPaging {
        val prefix = readPage.bounded(seam)
        if (prefix.attempts.isEmpty() || prefix.last <= boundary) {
            // An attempt-end cursor is inclusive but its row ID is not known until read.
            val adjacent = prefix.attempts.isNotEmpty() && prefix.last == boundary && prefix.endsAt(seam)
            return saved(next, boundary, link, missing || !adjacent)
        }
        val pending = Link(seam, link)
        val rest = prefix.unreadSeam(boundary, pending, null)
        if (rest != null) {
            val closer = StudioWorkPaging(page, Link(rest, pending), recoveredHead)
            return closer.canRetry(closer)
        }
        val reached = prefix.endsAt(seam)
        val result = StudioWorkPaging(prefix.after(boundary), if (reached) link else pending)
        return if (missing || !reached || prefix.missingOverlap(boundary)) result.canRetry(this) else result
    }

    private fun StudioPublicWorkPage.unreadSeam(
        boundary: StudioPublicWorkCursor, link: Link, checkedThrough: StudioPublicWorkCursor?,
    ): StudioPublicWorkCursor? {
        if (first <= boundary) return null
        val end = before ?: return null
        // At a cross-attempt seam an inclusive attempt-end cursor can include rows after
        // the visible boundary even though it does not carry a row ID itself.
        val beyond = end > boundary || (end.rowId == null && end.attempt == boundary.attempt)
        if (!beyond || checkedThrough?.let { end.atOrBeforeEnd(it) } == true ||
            link.cursor.atOrBeforeEnd(end)) return null
        return end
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

// Head reads are ordered per card, not by assumed monotonicity of display labels or outcomes.
private fun StudioPublicWorkPage.samePositions(other: StudioPublicWorkPage?): Boolean =
    other != null && before == other.before && attempts.size == other.attempts.size &&
        attempts.indices.all { i ->
            val a = attempts[i]
            val b = other.attempts[i]
            a.number == b.number && a.steps.size == b.steps.size && a.steps.indices.all { a.steps[it].id == b.steps[it].id }
        }

private fun StudioPublicWorkCursor.atOrBeforeEnd(other: StudioPublicWorkCursor): Boolean =
    attempt < other.attempt || (attempt == other.attempt && (other.rowId == null || (rowId != null && rowId <= other.rowId)))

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
