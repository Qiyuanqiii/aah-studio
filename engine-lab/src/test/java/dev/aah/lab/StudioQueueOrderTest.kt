package dev.aah.lab

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StudioQueueOrderTest {
    @get:Rule val files = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "", "")
    private fun input(id: String, time: Long, kind: RunKind = RunKind.MODEL) =
        StudioTaskRecord(scope, id, changeId = id, run = StudioRun(kind, "local", ApprovalMode.REQUEST, queued = time))
    private fun open(file: File) = StudioTaskStore(file)
    private fun StudioTaskStore.nextPending(): StudioTaskExecution? =
        nextStudioQueued(tasks().map { StudioTaskExecution(this, it) })

    @Test fun equalAndReversedWallClocksSurviveReopenAndClaimInAdmissionOrder() {
        val file = File(files.root, "sessions")
        val store = open(file)
        val rows = listOf(input("z", 2000), input("x", 2000, RunKind.BUILD), input("a", 1500, RunKind.TEST))
        rows.forEach { store.start(it) }
        for (expected in rows) {
            val next = open(file).nextPending()!!
            assertEquals(expected.changeId, next.record.changeId)
            assertEquals(expected.run!!.queued, next.record.run!!.queued)
            assertTrue(next.claim())
            next.finish(StudioTaskStatus.COMPLETED)
        }
        assertNull(open(file).nextPending())
    }

    @Test fun manualResumeGoesToTailButReadOnlyRecoveryDoesNotChangeSlots() {
        val file = File(files.root, "sessions")
        val store = open(file)
        val a = store.start(input("a", 9000))
        val b = store.start(input("b", 8000))
        val aOwner = StudioTaskExecution(store, a)
        aOwner.checkpoint { it.copy(phase = RunPhase.PAUSED) }
        assertEquals("b", store.nextPending()!!.record.changeId)
        aOwner.checkpoint { it.resumeAfterConfirmation(false, false) }
        assertEquals("b", store.nextPending()!!.record.changeId)
        val active = requireNotNull(store.claim(b))
        val reopened = open(file)
        val resto = reopened.restore(active, active.recoverRun(active.run!!))!!
        assertEquals(RunPhase.QUEUED, resto.phase)
        assertEquals(b.run!!.queueOrder, resto.run!!.queueOrder)
        assertEquals("b", reopened.nextPending()!!.record.changeId)
    }

    @Test fun recoveryWhileAwayGetsANewForegroundWakeAndNeverStartsFromPauseOrStop() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        var recovering = true
        val dispatch = mutableListOf<Lifecycle.State>()
        owner.lifecycle.onStudioQueueResumed {
            if (!recovering) dispatch += owner.lifecycle.currentState
        }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        assertTrue(dispatch.isEmpty())
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        recovering = false
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertTrue(dispatch.isEmpty())
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(listOf(Lifecycle.State.RESUMED), dispatch)
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        assertEquals(1, dispatch.size)
    }

    @Test fun restoringAPreRunFormatTaskDoesNotReadmitItBehindANewSubmission() {
        val file = File(files.root, "sessions")
        val store = open(file)
        val legacy = store.start(StudioTaskRecord(scope, "legacy"))
        store.start(input("fresh", 1000))
        val fallback = StudioRun(RunKind.MODEL, "local", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 1)
        val recovered = store.restore(legacy, legacy.recoverRun(fallback))!!
        assertNull(recovered.run!!.queueOrder)
        assertEquals(legacy.changeId, store.nextPending()!!.record.changeId)
    }

    @Test fun legacySlotsPrecedeFreshAdmissionsAndUnsafeRecoveryDoesNotRequeue() {
        val file = File(files.root, "sessions")
        val store = open(file)
        val earlier = store.start(input("old", 7000))
        // v1 records before queue tickets existed; use the same on-disk envelope and reopen it.
        file.writeText(file.readText().replace("\"queueOrder\":${earlier.run!!.queueOrder},", ""))
        val resumed = open(file)
        assertNull(resumed.load()!!.run!!.queueOrder)
        resumed.start(input("new", 2000))
        val first = resumed.nextPending()!!
        assertEquals("old", first.record.changeId)
        assertTrue(first.claim())
        first.beforeTool("write_file")
        val saved = first.record
        val held = resumed.restore(saved, saved.recoverRun(saved.run!!))!!
        assertEquals(RunPhase.REVIEW, held.phase)
        assertEquals("new", resumed.nextPending()!!.record.changeId)
    }
}
