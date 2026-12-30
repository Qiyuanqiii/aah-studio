package dev.aah.lab

import java.util.Collections
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class StudioTimelineState { WAITING, RUNNING, PASSED, FAILED, CANCELLED, UNCONFIRMED, OBSERVED, SUBMITTED, NEEDS_ATTENTION }

internal data class StudioTimelineEntry(
    val id: Long,
    val label: String,
    val state: StudioTimelineState,
    val detail: String? = null,
    val junit: StudioJUnitCounts? = null,
    val projectCode: String? = null,
)

internal data class StudioLiveSnapshot(
    val text: String? = null,
    val rows: List<StudioTimelineEntry> = emptyList(),
    val requestId: Long? = null,
)

/**
 * Ephemeral presentation for one execution attempt. Keep this instance private to that attempt
 * and use a new one after a retry. Receipts and authorization remain with their existing hosts.
 * Only pass user-visible assistant text and host-owned labels/details, never tool inputs/results.
 */
internal class StudioTaskTimeline @JvmOverloads constructor(
    private val persistRow: (StudioTimelineEntry) -> Unit = {},
) {
    private val current = MutableStateFlow(StudioLiveSnapshot())
    val state: StateFlow<StudioLiveSnapshot> = current.asStateFlow()

    private var lastRequest = 0L
    private var textOpen = false
    private var lastRow = 0L
    // Track actual in-flight work separately from the rolling live UI preview.
    private val inFlight = mutableMapOf<Long, StudioTimelineEntry>()
    private var closed = false

    /** Called only when the main provider starts an actual request. */
    @Synchronized
    fun beginRequest(requestId: Long): Boolean {
        if (closed || requestId <= lastRequest) return false
        lastRequest = requestId
        textOpen = true
        // Rotate the view identity in the same observable snapshot as the draft reset.
        // Compose is allowed to conflate this reset with the next nonempty snapshot.
        current.value = current.value.copy(text = null, requestId = requestId)
        return true
    }

    /** Updates a full text snapshot, not a delta. Never starts a new request. */
    @Synchronized
    fun visibleText(requestId: Long, text: String?): Boolean {
        if (closed || !textOpen || requestId != lastRequest) return false
        setText(text?.boundedText(MAX_TEXT_CHARS)?.takeUnless(String::isEmpty))
        return true
    }

    @Synchronized
    fun finishRequest(requestId: Long, accepted: Boolean): Boolean {
        if (closed || !textOpen || requestId != lastRequest) return false
        textOpen = false
        if (!accepted) setText(null)
        return true
    }

    /** E.g. a user narrows a live task: disallow late packets for this request. */
    @Synchronized
    fun invalidateText() {
        textOpen = false
        setText(null)
    }

    @Synchronized
    @JvmOverloads
    fun begin(label: String, status: StudioTimelineState, projectId: String? = null): Long {
        if (closed || status.terminal || lastRow == Long.MAX_VALUE) return NO_ROW
        val id = ++lastRow
        val existing = current.value.rows
        val retained = if (existing.size >= MAX_ROWS) {
            // Keep one latest device receipt even when ordinary steps rotate the live preview.
            // Its row ID is unchanged and older rows remain available in the existing paged ledger.
            val protected = existing.indexOfLast { StudioPublicWorkKind.forHostTitle(it.label)?.isDeviceAction == true }
            val drop = existing.indices.firstOrNull { it != protected && existing[it].state.terminal }
                ?: existing.indices.first { it != protected }
            existing.filterIndexed { index, _ -> index != drop }
        } else existing
        val row = StudioTimelineEntry(id, label.oneLine(MAX_LABEL_CHARS), status,
            projectCode = projectId.studioWorkProjectCode())
        inFlight[id] = row
        persistRow(row)
        publishRows(retained + row)
        return id
    }

    /** Can advance a waiting row only at the real start boundary. */
    @Synchronized
    fun start(id: Long): Boolean = updateRow(id) { row ->
        if (row.state != StudioTimelineState.WAITING) null else row.copy(state = StudioTimelineState.RUNNING)
    }

    @JvmOverloads
    @Synchronized
    fun finish(id: Long, state: StudioTimelineState, detail: String? = null, junit: StudioJUnitCounts? = null): Boolean {
        if (!state.terminal) return false
        return updateRow(id) { row -> row.copy(
            state = state,
            detail = detail?.oneLine(MAX_DETAIL_CHARS)?.takeUnless(String::isBlank),
            junit = junit,
        ) }
    }

    /**
     * Atomically closes the attempt. A successful task is not evidence that its outstanding tools
     * passed; any row that never received its real outcome is closed without claiming a result.
     */
    @Synchronized
    fun close(status: StudioTimelineState) {
        if (closed || !status.terminal) return
        closed = true
        textOpen = false
        val rows = current.value.rows.map { row ->
            if (row.state.terminal) row else row.copy(state = StudioTimelineState.UNCONFIRMED)
        }
        inFlight.clear() // persisted starts already mean “unconfirmed” after cold launch
        current.value = StudioLiveSnapshot(rows = Collections.unmodifiableList(rows))
    }

    private fun setText(text: String?) {
        current.value = current.value.copy(text = text)
    }

    private fun updateRow(id: Long, transform: (StudioTimelineEntry) -> StudioTimelineEntry?): Boolean {
        if (closed || id == NO_ROW) return false
        val previous = inFlight[id] ?: return false
        val next = transform(previous) ?: return false
        if (next.state.terminal) {
            inFlight.remove(id)
            persistRow(next)
        } else inFlight[id] = next
        val rows = current.value.rows
        val index = rows.indexOfFirst { it.id == id }
        if (index >= 0) publishRows(rows.toMutableList().apply { this[index] = next })
        return true
    }

    private fun publishRows(rows: List<StudioTimelineEntry>) {
        current.value = current.value.copy(rows = Collections.unmodifiableList(rows))
    }

    private companion object {
        const val NO_ROW = 0L
        const val MAX_ROWS = 24
        const val MAX_LABEL_CHARS = 100
        const val MAX_DETAIL_CHARS = 180
        const val MAX_TEXT_CHARS = 24_000
    }
}

private val StudioTimelineState.terminal: Boolean
    get() = this == StudioTimelineState.PASSED || this == StudioTimelineState.FAILED ||
        this == StudioTimelineState.CANCELLED || this == StudioTimelineState.UNCONFIRMED || this == StudioTimelineState.OBSERVED ||
        this == StudioTimelineState.SUBMITTED || this == StudioTimelineState.NEEDS_ATTENTION

private fun String.boundedText(limit: Int): String {
    val end = minOf(length, limit)
    // Stream packet or cap can leave only the high half of a surrogate pair.
    return substring(0, if (end > 0 && this[end - 1].isHighSurrogate()) end - 1 else end)
}

private fun String.oneLine(limit: Int) = boundedText(limit)
    .map { if (it.isWhitespace() || it.isISOControl()) ' ' else it }.joinToString("").trim()
