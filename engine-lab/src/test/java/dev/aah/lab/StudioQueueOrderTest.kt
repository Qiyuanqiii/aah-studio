package dev.aah.lab

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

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

    @Test fun failedReadWakesConcurrentSubmissionOnceAndAllowsRecoveryOnReattach() = runBlocking {
        val file = File(files.root, "sessions")
        val store = open(file)
        val startup = StudioQueueStartup()
        val read = CompletableDeferred<Unit>()
        val failure = IOException("unavailable task history")
        var reported: Exception? = null
        var starts = 0
        fun wake() {
            if (startup.requestService { store.nextPending() != null }) starts++
        }
        val recovery = launch(start = CoroutineStart.UNDISPATCHED) {
            startup.restore({ read.await(); throw failure }, { reported = it }, ::wake)
        }
        val queued = store.start(input("new", 100))
        wake()
        startup.restore({ fail("overlapping recovery") }, { throw it }, ::wake)
        assertEquals(0, starts)
        read.complete(Unit)
        recovery.join()
        assertSame(failure, reported)
        assertEquals(1, starts)

        // A resume or a second attach can race the outstanding service request.
        wake()
        var reloads = 0
        repeat(2) { startup.restore({ reloads++; store.tasks() }, { throw it }, ::wake) }
        assertEquals(1, reloads)
        assertEquals(1, starts)
        startup.clearRequest()
        val task = store.nextPending()!!
        assertTrue(task.claim())
        assertNull(open(file).claim(queued))
        task.finish(StudioTaskStatus.COMPLETED)
        wake()
        assertEquals(1, starts)
        assertEquals(1, open(file).tasks().single().run!!.attempt)
        store.start(input("later", 200))
        wake()
        assertEquals(2, starts)
    }

    @Test fun sameHostRetriesTransientColdReadOnceThenKeepsTheDurableQueueOrder(): Unit = runBlocking {
        val cold = open(files.root.resolve("cold"))
        val older = cold.start(input("older", 200))
        val host = object : LifecycleOwner { override val lifecycle = LifecycleRegistry.createUnsafe(this) }
        host.lifecycle.currentState = Lifecycle.State.RESUMED
        val startup = StudioQueueStartup()
        var loads = 0
        val errors = mutableListOf<Exception>()
        val registered = mutableMapOf<String, StudioTaskExecution>()
        fun load() {
            launch(start = CoroutineStart.UNDISPATCHED) {
                startup.restore({
                    if (++loads == 1) throw IOException("temporarily unavailable")
                    for (r in cold.tasks()) registered.putIfAbsent(r.changeId, StudioTaskExecution(cold, r))
                }, errors::add, {})
            }
        }
        startup.attachRecovery(host.lifecycle, { true }, ::load)
        assertEquals(1, loads)
        val newer = cold.start(input("newer", 100))
        registered[newer.changeId] = StudioTaskExecution(cold, newer)
        host.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(1, loads)
        host.lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(2, loads)
        assertEquals(1, errors.size)
        for (id in listOf(older.changeId, newer.changeId)) {
            val next = requireNotNull(nextStudioQueued(registered.values))
            assertEquals(id, next.record.changeId)
            assertTrue(next.claim())
            next.finish(StudioTaskStatus.COMPLETED)
        }
        host.lifecycle.currentState = Lifecycle.State.STARTED
        host.lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(2, loads)
        assertNull(nextStudioQueued(registered.values))
    }

    @Test fun retryIsEventBoundedAndSkipsStaleHostsAndNonIoFailures(): Unit = runBlocking {
        suspend fun attempts(failure: Exception, current: Boolean): Int {
            val host = object : LifecycleOwner { override val lifecycle = LifecycleRegistry.createUnsafe(this) }
            host.lifecycle.currentState = Lifecycle.State.RESUMED
            val startup = StudioQueueStartup()
            var count = 0
            startup.attachRecovery(host.lifecycle, { current }) {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    startup.restore({ count++; throw failure }, {}, {})
                }
            }
            assertEquals(1, count)
            repeat(2) {
                host.lifecycle.currentState = Lifecycle.State.STARTED
                host.lifecycle.currentState = Lifecycle.State.RESUMED
            }
            return count
        }
        assertEquals(3, attempts(IOException("not yet readable"), true))
        assertEquals(1, attempts(IOException("obsolete host"), false))
        assertEquals(1, attempts(IllegalStateException("unknown version"), true))
        assertEquals(1, attempts(kotlinx.coroutines.CancellationException("cancelled"), true))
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
