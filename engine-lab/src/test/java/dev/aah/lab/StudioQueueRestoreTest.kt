package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class StudioQueueRestoreTest {
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/A", "", "model")
    private val run = StudioRun(RunKind.MODEL, "Demo", ApprovalMode.REQUEST)

    private fun item(id: String, status: StudioTaskStatus) =
        StudioTaskRecord(scope, "task", status = status, changeId = id, run = run)

    @Test fun aThousandFinishedTurnsNeedOnePreparedListOnColdStart() {
        val records = List(1000) { item("id-$it", StudioTaskStatus.COMPLETED) }
        val snapshot = StudioQueueRestore(records)
        assertTrue(snapshot.pending.isEmpty())
        val merged = snapshot.merge(emptyList())
        assertEquals(records.reversed(), merged)
        assertSame(merged, snapshot.merge(emptyList()))
        assertEquals(1000, snapshot.merge(merged).size)
    }

    @Test fun currentOwnersWinWhenTheStateFlowTransformIsRetried() {
        val old = item("old", StudioTaskStatus.INTERRUPTED)
        val live = item("live", StudioTaskStatus.RUNNING)
        val stale = live.copy(status = StudioTaskStatus.FAILED)
        val snapshot = StudioQueueRestore(listOf(live, stale, old, old))
        assertEquals(listOf(live), snapshot.pending)
        assertEquals(listOf(old), snapshot.merge(emptyList()))
        val submitted = item("new", StudioTaskStatus.RUNNING)
        val cancelled = old.copy(status = StudioTaskStatus.CANCELLED)
        val current = listOf(submitted, cancelled, live)
        assertEquals(current, snapshot.merge(current))
        assertEquals(listOf(submitted, live, old), snapshot.merge(listOf(submitted, live)))
    }

    @Test fun liveWorkIsRecoveredIndependentlyOfTheArchive() {
        val record = item("pending", StudioTaskStatus.RUNNING)
        val snapshot = StudioQueueRestore(listOf(record, record))
        assertEquals(listOf(record), snapshot.pending)
        val existing = listOf(record)
        assertSame(existing, snapshot.merge(existing))
    }
}
