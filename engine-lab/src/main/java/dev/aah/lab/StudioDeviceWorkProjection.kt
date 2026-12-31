package dev.aah.lab

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Keep the turn/attempt tags, but don't invalidate Task Center for streamed reply text. */
internal fun Flow<StudioLiveProgress?>.distinctWorkRows(): Flow<StudioLiveProgress?> =
    map { progress -> progress?.copy(snapshot = StudioLiveSnapshot(rows = progress.snapshot.rows)) }
        .distinctUntilChanged()

/** A durable terminal receipt is authoritative for its exact attempt and row ID. */
private fun preferDurableWorkStep(saved: StudioPublicWorkStep, preview: StudioPublicWorkStep): StudioPublicWorkStep =
    if (saved.kind == preview.kind && saved.state == StudioPublicWorkState.UNCONFIRMED && preview.state.pending)
        preview else saved

private fun StudioPublicWorkStep.withoutDurableProof(): StudioPublicWorkStep =
    if (kind.isDeviceAction && !state.pending) copy(state = StudioPublicWorkState.UNCONFIRMED) else this

private fun StudioPublicWorkPage?.deviceFor(attempt: Int): StudioPublicWorkStep? {
    val head = this?.deviceHead?.takeIf { it.attempt == attempt }?.step
    val onPage = this?.attempts?.firstOrNull { it.number == attempt }?.steps?.lastOrNull { it.kind.isDeviceAction }
    return listOfNotNull(head, onPage).maxByOrNull { it.id }
}

/** Latest recorded device row in precisely the current attempt, even outside page 1. */
internal fun currentDeviceReceipt(
    attempts: List<StudioPublicWorkAttempt>,
    actualAttempt: Int?,
    page: StudioPublicWorkPage?,
    expectsDurablePage: Boolean,
): StudioPublicWorkStep? {
    val current = attempts.currentWorkAttempt(actualAttempt)
    val number = actualAttempt ?: current?.number ?: return null
    val preview = current?.steps?.lastOrNull { it.kind.isDeviceAction }
    if (!expectsDurablePage) return preview
    val saved = page.deviceFor(number)
    return when {
        saved == null -> preview?.withoutDurableProof()
        preview == null || saved.id > preview.id -> saved
        saved.id == preview.id -> preferDurableWorkStep(saved, preview)
        else -> preview.withoutDurableProof()
    }
}

/** Use the same receipts as the expanded head without falling back to a previous attempt on retry. */
internal fun currentWorkSummary(
    attempts: List<StudioPublicWorkAttempt>,
    actualAttempt: Int?,
    page: StudioPublicWorkPage?,
): StudioPublicWorkAttempt? {
    val preview = attempts.currentWorkAttempt(actualAttempt)
    if (page == null) return preview
    return reconcileWorkHead(page, preview).currentWorkAttempt(actualAttempt)
}

/**
 * Merge only the current-attempt preview into the newest page. Older pages remain archived.
 * Do not overwrite durable rows or reinsert a preview row which precedes the visible page.
 */
internal fun reconcileWorkHead(
    page: StudioPublicWorkPage?,
    preview: StudioPublicWorkAttempt?,
): List<StudioPublicWorkAttempt> {
    val archived = page?.attempts.orEmpty()
    if (preview == null) return archived
    val same = archived.firstOrNull { it.number == preview.number }
    val savedById = same?.steps.orEmpty().associateBy(StudioPublicWorkStep::id)
    val rows = savedById.toMutableMap()
    val firstVisible = same?.steps?.firstOrNull()?.id
    val head = page.deviceFor(preview.number)
    for (recent in preview.steps.takeLast(4)) {
        val saved = savedById[recent.id]
        if (saved != null) {
            rows[recent.id] = preferDurableWorkStep(saved, recent)
        } else if (firstVisible == null || recent.id > firstVisible) {
            rows[recent.id] = if (head != null && head.id == recent.id) preferDurableWorkStep(head, recent)
                else recent.withoutDurableProof()
        }
    }
    val merged = preview.copy(steps = rows.values.sortedBy(StudioPublicWorkStep::id),
        outcome = same?.outcome ?: preview.outcome)
    return (archived.filterNot { it.number == preview.number } + merged).sortedBy { it.number }
}
