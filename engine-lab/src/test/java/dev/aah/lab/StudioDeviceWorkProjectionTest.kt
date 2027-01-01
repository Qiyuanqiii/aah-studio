package dev.aah.lab

import java.io.File
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Only synthetic public rows and the real local display ledger; no tool/provider dispatch. */
class StudioDeviceWorkProjectionTest {
    @get:Rule val folders = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://fixture.invalid/responses", "fixture")
    private val active = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 1)
    private fun row(id: Long, state: StudioPublicWorkState) =
        StudioPublicWorkStep(id, StudioPublicWorkKind.DEVICE_OPEN, state)
    private fun File.contents() = walkTopDown().filter { it.isFile }.associate { it.relativeTo(this).path to it.readText() }

    @Test fun sameRowDurableTerminalBeatsStaleCheckpointInBothPresentationsWithoutWrites() {
        val root = folders.newFolder()
        val ledger = StudioConversationLedger(root)
        val record = StudioTaskRecord(scope, "interrupted after local receipt", run = active)
        val pending = row(1, StudioPublicWorkState.UNCONFIRMED)
        val submitted = row(1, StudioPublicWorkState.SUBMITTED)
        ledger.work(record, 1, pending)
        val checkpoint = listOf(StudioPublicWorkAttempt(1, listOf(pending)))
        // Simulate the ledger terminal write ahead of the throttled checkpoint.
        ledger.work(record, 1, submitted)
        val before = root.contents()
        val cold = StudioConversationLedger(root)
        val page = cold.publicWorkPage(scope, record.sessionId, record.changeId, before = null, limit = 4)
        assertEquals(submitted, currentDeviceReceipt(checkpoint, 1, page, true))
        assertEquals(listOf(submitted), reconcileWorkHead(page, checkpoint.single()).single().steps)
        assertEquals(before, root.contents())
        assertEquals(StudioPublicWorkState.UNCONFIRMED, checkpoint.single().steps.single().state)
        // A stale live RUNNING state and a stale completion are not stronger than the terminal receipt.
        for (stale in listOf(StudioPublicWorkState.RUNNING, StudioPublicWorkState.PASSED)) {
            val preview = StudioPublicWorkAttempt(1, listOf(row(1, stale)))
            assertEquals(submitted, currentDeviceReceipt(listOf(preview), 1, page, true))
            assertEquals(submitted, reconcileWorkHead(page, preview).single().steps.single())
        }
    }

    @Test fun ordinarySummaryTracksDurableJUnitFailureAndNewerWorkPastAStaleCheckpoint() {
        val root = folders.newFolder()
        val record = StudioTaskRecord(scope, "interrupted test run", run = active)
        val writer = StudioConversationLedger(root)
        fun loadHead() = StudioConversationLedger(root)
            .publicWorkPage(scope, record.sessionId, record.changeId, before = null, limit = 4)
        val device = row(1, StudioPublicWorkState.SUBMITTED)
        val pending = StudioPublicWorkStep(2, StudioPublicWorkKind.JUNIT, StudioPublicWorkState.UNCONFIRMED)
        val checkpoint = StudioPublicWorkAttempt(1, listOf(device, pending))
        val attempts = listOf(checkpoint)
        writer.work(record, 1, device)
        writer.work(record, 1, pending)
        val live = checkpoint.copy(steps = listOf(device, pending.copy(state = StudioPublicWorkState.RUNNING)))
        assertEquals(live, currentWorkSummary(listOf(live), 1, loadHead()))
        assertEquals(checkpoint, currentWorkSummary(attempts, 1, null))

        // The display ledger advances, but the process never writes another checkpoint.
        val failed = pending.copy(state = StudioPublicWorkState.FAILED, junit = StudioJUnitCounts(7, 2))
        val later = StudioPublicWorkStep(3, StudioPublicWorkKind.READ_FILE, StudioPublicWorkState.PASSED)
        for (receipt in listOf(failed, later)) {
            writer.work(record, 1, receipt)
            val page = loadHead()
            val summary = requireNotNull(currentWorkSummary(attempts, 1, page))
            assertEquals(receipt, summary.steps.last())
            assertEquals(reconcileWorkHead(page, checkpoint).single(), summary)
            assertEquals(summary, currentWorkSummary(listOf(live), 1, page))
            assertEquals(summary, currentWorkSummary(emptyList(), 1, page))
            assertEquals(device, currentDeviceReceipt(attempts, 1, page, true))
        }

        val oldPage = loadHead()
        assertNull(currentWorkSummary(attempts, 2, oldPage))
        val retry = StudioPublicWorkAttempt(2, listOf(pending))
        assertEquals(retry, currentWorkSummary(attempts + retry, 2, oldPage))
    }

    @Test fun laterIndexedDeviceAfterStaleSuccessAndMoreThan24OrdinaryRowsWinsColdHead() {
        val root = folders.newFolder()
        val record = StudioTaskRecord(scope, "interrupted later receipt", run = active)
        val writer = StudioConversationLedger(root)
        val earlier = row(1, StudioPublicWorkState.PASSED)
        val later = row(2, StudioPublicWorkState.SUBMITTED)
        writer.work(record, 1, earlier)
        val checkpoint = listOf(StudioPublicWorkAttempt(1, listOf(earlier)))
        writer.work(record, 1, later)
        for (id in 3L..42L) writer.work(record, 1, StudioPublicWorkStep(id,
            StudioPublicWorkKind.READ_FILE, StudioPublicWorkState.PASSED))
        val before = root.contents()
        val cold = StudioConversationLedger(root)
        val page = cold.publicWorkPage(scope, record.sessionId, record.changeId, null, 4)
        assertEquals(4, page.attempts.single().steps.size)
        assertFalse(page.attempts.single().steps.any { it.kind.isDeviceAction })
        assertEquals(StudioDeviceWorkHead(1, later), page.deviceHead)
        assertEquals(later, currentDeviceReceipt(checkpoint, 1, page, true))
        // Do not insert an old preview on the newest page; the authentic paged rows still exist.
        assertEquals(page.attempts, reconcileWorkHead(page, checkpoint.single()))
        assertNull(currentDeviceReceipt(checkpoint, 2, page, true))
        val retry = record.copy(run = active.copy(attempt = 2))
        writer.work(retry, 2, row(1, StudioPublicWorkState.UNCONFIRMED))
        val newAttempt = cold.publicWorkPage(scope, record.sessionId, record.changeId, null, 4)
        assertEquals(StudioDeviceWorkHead(2, row(1, StudioPublicWorkState.UNCONFIRMED)), newAttempt.deviceHead)
        assertEquals(row(1, StudioPublicWorkState.UNCONFIRMED), currentDeviceReceipt(checkpoint, 2, newAttempt, true))
        // Original attempt data was not altered by any reads or by new attempt indexing.
        val oldRows = before.filterKeys { it.contains("/1/") }
        assertEquals(oldRows, root.contents().filterKeys { it.contains("/1/") })
    }

    @Test fun oldMetaWithoutDevicePointerUsesBoundedPageOrUnknownWithoutRewritingHistory() {
        val root = folders.newFolder()
        val record = StudioTaskRecord(scope, "legacy", run = active)
        val ledger = StudioConversationLedger(root)
        val completed = row(1, StudioPublicWorkState.PASSED)
        ledger.work(record, 1, completed)
        for (id in 2L..33L) ledger.work(record, 1,
            StudioPublicWorkStep(id, StudioPublicWorkKind.READ_FILE, StudioPublicWorkState.PASSED))
        val meta = root.walkTopDown().single { it.name == "meta.json" }
        // Pre-pointer meta format still has valid existing ledger link/version metadata.
        meta.writeText(JsonObject(Json.parseToJsonElement(meta.readText()).jsonObject - "deviceRow").toString())
        val before = root.contents()
        val cold = StudioConversationLedger(root)
        val preview = listOf(StudioPublicWorkAttempt(1, listOf(completed)))
        val limited = cold.publicWorkPage(scope, record.sessionId, record.changeId, null, 4)
        assertNull(limited.deviceHead?.step)
        assertEquals(StudioPublicWorkState.UNCONFIRMED, currentDeviceReceipt(preview, 1, limited, true)?.state)
        val covering = cold.publicWorkPage(scope, record.sessionId, record.changeId, null, 33)
        assertEquals(completed, covering.deviceHead?.step)
        assertEquals(completed, currentDeviceReceipt(preview, 1, covering, true))
        assertEquals(before, root.contents())
    }

    @Test fun retainedFlowStateCannotReattributeReceiptBeforeNewAttemptEmits() {
        val old = StudioLiveProgress("same-turn", 1, StudioLiveSnapshot(rows = listOf(
            StudioTimelineEntry(1, StudioDeviceAction.OPEN.kind.title, StudioTimelineState.PASSED))))
        assertEquals(old.snapshot, old.snapshotFor("same-turn", 1))
        // Same tagged state object is still collected immediately after claim/recomposition.
        assertNull(old.snapshotFor("same-turn", 2))
        assertNull(old.snapshotFor("other-turn", 1))
        assertNull(old.snapshotFor("same-turn", null))
        val next = StudioLiveProgress("same-turn", 2, StudioLiveSnapshot())
        assertEquals(next.snapshot, next.snapshotFor("same-turn", 2))
    }

    @Test fun corruptOptionalIndexedOffPageReceiptCannotEraseHealthyPageOrCursor() {
        val root = folders.newFolder()
        val record = StudioTaskRecord(scope, "corrupt off-page receipt", run = active)
        val writer = StudioConversationLedger(root)
        val earlier = row(1, StudioPublicWorkState.PASSED)
        writer.work(record, 1, earlier)
        for (id in 2L..42L) writer.work(record, 1,
            StudioPublicWorkStep(id, StudioPublicWorkKind.READ_FILE, StudioPublicWorkState.PASSED))
        val expected = writer.publicWorkPage(scope, record.sessionId, record.changeId, null, 4)
        assertEquals((39L..42L).toList(), expected.attempts.single().steps.map { it.id })
        assertEquals(StudioPublicWorkCursor(1, 38), expected.before)
        assertEquals(earlier, expected.deviceHead?.step)

        // Damage only the optional, off-page row in this isolated temporary fixture.
        root.walkTopDown().single { it.name == "1.json" }.writeText("{")
        val before = root.contents()
        val cold = StudioConversationLedger(root)
        val healthy = cold.publicWorkPage(scope, record.sessionId, record.changeId, null, 4)
        assertEquals(expected.attempts, healthy.attempts)
        assertEquals(expected.before, healthy.before)
        assertEquals(StudioDeviceWorkHead(1, null), healthy.deviceHead)
        val preview = listOf(StudioPublicWorkAttempt(1, listOf(earlier)))
        assertEquals(StudioPublicWorkState.UNCONFIRMED, currentDeviceReceipt(preview, 1, healthy, true)?.state)
        assertEquals(before, root.contents())
        // The exact same corrupt row is not silently ignored when it is a required page row.
        assertThrows(SerializationException::class.java) {
            cold.publicWorkPage(scope, record.sessionId, record.changeId, StudioPublicWorkCursor(1, 1), 4)
        }
        assertEquals(before, root.contents())
    }

    @Test fun taskCenterDistinctRowsRetainsIdentityAndDiscardsOnlyDraftChanges() = runBlocking {
        val rows = listOf(StudioTimelineEntry(1, StudioDeviceAction.OPEN.kind.title, StudioTimelineState.PASSED))
        val old = StudioLiveProgress("same-turn", 1, StudioLiveSnapshot("chunk one", rows, 1))
        val streamed = old.copy(snapshot = old.snapshot.copy(text = "chunk two", requestId = 2))
        val retry = streamed.copy(attempt = 2)
        val other = retry.copy(changeId = "other-turn")
        val changed = other.copy(snapshot = other.snapshot.copy(rows = rows.map { it.copy(state = StudioTimelineState.SUBMITTED) }))
        val observed = flowOf(old, streamed, retry, other, changed, null).distinctWorkRows().toList()
        assertEquals(5, observed.size)
        assertEquals(listOf(1, 2, 2, 2, null), observed.map { it?.attempt })
        assertEquals(listOf("same-turn", "same-turn", "other-turn", "other-turn", null), observed.map { it?.changeId })
        assertTrue(observed.filterNotNull().all { it.snapshot.text == null && it.snapshot.requestId == null })
        assertNull(observed.first()!!.snapshotFor("same-turn", 2))
        assertNull(observed[1]!!.snapshotFor("other-turn", 2))
        assertEquals(StudioTimelineState.SUBMITTED, observed[3]!!.snapshotFor("other-turn", 2)!!.rows.single().state)
    }
}
