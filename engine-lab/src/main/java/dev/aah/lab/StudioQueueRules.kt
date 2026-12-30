package dev.aah.lab

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.IOException
import java.net.URLDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

internal fun Lifecycle.onStudioQueueResumed(wake: () -> Unit) {
    addObserver(LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) wake() })
}

/** Attach and resume run on Main. A service request stays pending until its drain actually begins. */
internal class StudioQueueStartup {
    private var restored = false
    private var retryOnResume = false
    @Volatile var restoring = false
        private set
    private var serviceRequested = false

    /** Register before the normal resume wake so recovery can gate FIFO selection while its disk read runs. */
    fun attachRecovery(lifecycle: Lifecycle, currentHost: () -> Boolean, recover: () -> Unit) {
        if (restored) return
        // Adding an observer to an already-resumed host replays ON_RESUME. Attach owns that first attempt.
        var nextResume = lifecycle.currentState != Lifecycle.State.RESUMED
        lateinit var observer: LifecycleEventObserver
        observer = LifecycleEventObserver { _, event ->
            when {
                restored || event == Lifecycle.Event.ON_DESTROY -> lifecycle.removeObserver(observer)
                event == Lifecycle.Event.ON_PAUSE -> nextResume = true
                event == Lifecycle.Event.ON_RESUME -> {
                    val retry = nextResume && retryOnResume && currentHost()
                    nextResume = false
                    if (retry) recover()
                }
            }
        }
        lifecycle.addObserver(observer)
        recover()
    }

    suspend fun restore(load: suspend () -> Unit, failed: (Exception) -> Unit, wake: () -> Unit) {
        if (restored || restoring) return
        restoring = true
        retryOnResume = false
        try {
            load()
            restored = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Malformed/unknown records need attention, not a disk scan on every foreground transition.
            retryOnResume = failure is IOException
            failed(failure)
        } finally {
            restoring = false
        }
        // A concurrent submission is already durable even when the recovery read failed.
        wake()
    }

    @Synchronized fun requestService(ready: () -> Boolean): Boolean {
        if (restoring || serviceRequested || !ready()) return false
        serviceRequested = true
        return true
    }

    @Synchronized fun clearRequest() {
        serviceRequested = false
    }
}

// Records predating durable FIFO tickets are already waiting when the first ticket is issued.
private val queuePriority = compareBy<StudioTaskExecution>(
    { it.record.run!!.queueOrder != null }, { it.record.run!!.queueOrder ?: it.record.run!!.queued }, { it.record.changeId },
)

internal fun nextStudioQueued(jobs: Collection<StudioTaskExecution>): StudioTaskExecution? =
    jobs.asSequence().filter { it.record.phase == RunPhase.QUEUED }.minWithOrNull(queuePriority)

/** The store returns the current version first, followed by any archived copies. */
internal class StudioQueueRestore(saved: List<StudioTaskRecord>) {
    val pending: List<StudioTaskRecord>
    private val history: List<StudioTaskRecord>

    init {
        val (running, finished) = saved.distinctBy { it.changeId }
            .partition { it.status == StudioTaskStatus.RUNNING }
        pending = running
        // Previously each publish inserted at the head. Materialize this order once on IO.
        history = finished.reversed()
    }

    /** StateFlow may retry this transform if a submission, completion or cancellation races IO. */
    fun merge(current: List<StudioTaskRecord>): List<StudioTaskRecord> {
        if (history.isEmpty()) return current
        if (current.isEmpty()) return history
        val liveIds = current.mapTo(HashSet()) { it.changeId }
        return buildList(current.size + history.size) {
            addAll(current)
            history.filterNotTo(this) { it.changeId in liveIds }
        }
    }
}

// Mirror ProjectChangeJournal.projectKey: the document, not the tree used to reach it, owns the write.
private fun writeKey(uri: String): String {
    val authority = uri.substringBefore("/tree/")
    if (authority == uri) return uri
    val path = uri.substringAfter("/tree/").substringBefore('?').substringBefore('#')
    val id = path.substringAfter("/document/").substringBefore('/')
    return try {
        authority + "/tree/" + URLDecoder.decode(id.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        uri
    }
}

private fun StudioTaskRecord.writeKeys(): List<String> = buildList {
    target?.let { add(writeKey(it)) }
    projects?.secondary?.forEach { add(writeKey(it.uri)) }
}

internal fun studioProjectReserved(
    uri: String?, active: StudioTaskRecord?, records: List<StudioTaskRecord>,
): Boolean {
    val key = writeKey(uri ?: return false)
    // The owner retains the lease until drain's finally block, even while awaiting approval or cancelling.
    return active?.writeKeys()?.contains(key) == true ||
        records.any { it.phase.group == 0 && key in it.writeKeys() }
}

/** Never hold a monitor across SAF access. An already admitted manual save finishes before the runner starts. */
internal class StudioProjectWriters {
    private val writes = mutableMapOf<String, CompletableDeferred<Unit>>()

    fun <T> write(uri: String, reserved: () -> Boolean, block: () -> T): T {
        val key = writeKey(uri)
        val done = CompletableDeferred<Unit>()
        synchronized(writes) {
            if (key in writes || reserved()) throw ProjectAccessException("工程正在使用，请稍后再试")
            writes[key] = done
        }
        return try {
            block()
        } finally {
            synchronized(writes) { writes.remove(key) }
            done.complete(Unit)
        }
    }

    suspend fun awaitPriorWrites(record: StudioTaskRecord) {
        // The queue publishes active before taking this snapshot, so later writers see the reservation.
        val prior = synchronized(writes) { record.writeKeys().mapNotNull(writes::get) }
        prior.forEach { it.await() }
    }
}

internal fun StudioTaskRecord.checkTurnAttachments(hasFiles: Boolean) {
    require(projects == null || (!hasFiles && !hasTurnAttachments)) {
        "多工程任务暂不支持附件。请选择本轮仅主工程，或移除附件后发送。"
    }
}

internal val StudioTaskRecord.requiresManualReview: Boolean
    get() = run?.pending?.values?.any { projects != null || it == "git_commit" || it == "git_push" } == true

internal fun StudioTaskRecord.recoverRun(saved: StudioRun): StudioRun = when {
    hasTurnAttachments -> saved.copy(phase = RunPhase.REVIEW, reason = "请在对话中重新选择附件并提交")
    requiresManualReview -> saved.copy(phase = RunPhase.REVIEW, reason = "有操作缺少完成回执，请核对实际结果")
    saved.phase == RunPhase.WAITING -> saved.copy(reason = if (saved.step == CALENDAR_APPROVAL_TITLE)
        CALENDAR_APPROVAL_WAIT else "待重新确认 · " + saved.step)
    projects != null && saved.phase.group == 0 ->
        saved.copy(phase = RunPhase.REVIEW, reason = "多工程执行已中断，请核对各工程回执后手动继续")
    else -> saved.interrupted(canRestart(scope))
}
