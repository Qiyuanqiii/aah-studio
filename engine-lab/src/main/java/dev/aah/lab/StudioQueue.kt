package dev.aah.lab

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.*
import androidx.lifecycle.Lifecycle
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

private const val PUBLIC_WORK_CHECKPOINT_MILLIS = 1_500L
private const val TIME_BUDGET_EXHAUSTED = "有效运行时间已用完"

internal data class StudioLiveProgress(val changeId: String, val attempt: Int, val snapshot: StudioLiveSnapshot) {
    // Check the tags on the consuming frame, including before the next flow emission.
    fun snapshotFor(changeId: String, attempt: Int?): StudioLiveSnapshot? =
        snapshot.takeIf { this.changeId == changeId && this.attempt == attempt }
}

/** Holds the live presentation for one attempt; only the typed public projection can be saved. */
private class StudioLiveAttempt(val task: StudioTaskExecution, val attempt: Int, val timeline: StudioTaskTimeline) {
    private val started = timeline.begin("本次执行", StudioTimelineState.RUNNING)

    fun snapshot() = StudioLiveProgress(task.record.changeId, attempt, timeline.state.value)

    fun finalWork(status: StudioTaskStatus, phase: RunPhase): StudioPublicWorkAttempt? =
        studioPublicWorkOutcome(status, phase)?.let { outcome ->
            StudioPublicWorkAttempt.capture(attempt, timeline.state.value.rows, outcome)
        }

    fun finish() {
        val record = task.record
        val (end, detail) = when (record.status) {
            StudioTaskStatus.COMPLETED -> StudioTimelineState.PASSED to "最终答复已保存"
            StudioTaskStatus.FAILED -> StudioTimelineState.FAILED to "本次任务未完成"
            StudioTaskStatus.CANCELLED -> StudioTimelineState.CANCELLED to "本次任务已取消"
            StudioTaskStatus.RUNNING, StudioTaskStatus.INTERRUPTED -> when (record.phase) {
                RunPhase.NETWORK -> StudioTimelineState.FAILED to "模型连接中断，可核对后继续"
                else -> StudioTimelineState.CANCELLED to "本次执行已暂停，已发生的操作不撤回"
            }
        }
        timeline.finish(started, end, detail)
        timeline.close(end)
    }
}

/** The execution can be claimed again after a pause. Its previous clock must not follow it. */
internal class StudioAttemptClock(val task: StudioTaskExecution, val attempt: Int, val timing: RunClock)

/** Persist the terminal state before cancelling the in-flight job. */
internal inline fun StudioTaskExecution.cancelFromQueue(
    work: StudioPublicWorkAttempt?,
    clock: StudioAttemptClock? = null,
    crossinline now: () -> Long = { SystemClock.elapsedRealtime() },
    stopActive: () -> Unit,
) {
    finish(StudioTaskStatus.CANCELLED, "用户已取消", work) { run ->
        if (clock != null && clock.task === this && run.attempt > 0 && clock.attempt == run.attempt &&
            (run.phase.busy || run.phase == RunPhase.WAITING)) clock.timing.elapsed(now()) else null
    }
    stopActive()
}

/** A late accounting receipt is not a new queue event. Refresh its existing row in place. */
internal fun MutableStateFlow<List<StudioTaskRecord>>.reserveHostedSearch(task: StudioTaskExecution, attempt: Int) =
    task.reserveHostedSearch(attempt) { before, saved ->
        update { rows -> rows.map { if (it == before) saved else it } }
    }

/** Keep the lease until all children, including a cancelled runner's cleanup, have stopped. */
internal suspend fun MutableStateFlow<StudioTaskExecution?>.runClaimed(
    task: StudioTaskExecution, execute: suspend CoroutineScope.() -> Unit,
) {
    value = task
    try {
        if (requireNotNull(task.record.run).remaining <= 0L) {
            task.checkpoint { it.copy(phase = RunPhase.BUDGET, reason = TIME_BUDGET_EXHAUSTED).note(TIME_BUDGET_EXHAUSTED) }
        } else coroutineScope(execute)
    } finally {
        try {
            // Notification or runner setup may fail before the runner's exception handler exists.
            task.checkpoint {
                if (it.phase.busy) it.copy(phase = RunPhase.REVIEW, reason = "执行中断，请核对记录后继续") else it
            }
        } finally {
            value = null
        }
    }
}

// A submission during cancellation sees an occupied queue, but the old drain cannot pick it up.
// Wait in the queue's own scope until the service and all of its children have finished.
internal fun CoroutineScope.wakeAfterServiceExit(
    drain: Job, requireForeground: () -> Unit, start: () -> Unit,
) = launch {
    drain.join()
    try {
        requireForeground()
    } catch (_: TaskHold) {
        // The next foreground resume will wake the queue without marking pending tasks for review.
        return@launch
    }
    start()
}

internal fun StudioTaskExecution.recordRunFailure(
    failure: Exception, message: String, elapsed: Long,
    work: (StudioTaskStatus, RunPhase) -> StudioPublicWorkAttempt? = { _, _ -> null },
) {
    val run = requireNotNull(record.run).copy(elapsed = elapsed)
    val hold = when {
        failure is TaskHold -> failure
        run.phase == RunPhase.REVIEW -> TaskHold(RunPhase.REVIEW, run.reason)
        failure is EngineTurnInterrupted -> run.modelQuotaHold(false) ?: when {
            run.remaining <= 0L -> TaskHold(RunPhase.BUDGET, TIME_BUDGET_EXHAUSTED)
            run.pending.isNotEmpty() -> TaskHold(RunPhase.REVIEW, "回合已中断，请先核对未确认的操作")
            else -> TaskHold(RunPhase.PAUSED, message)
        }
        failure is ProjectAccessException || failure is SecurityException -> TaskHold(RunPhase.REVIEW, message)
        failure is CancellationException -> TaskHold(RunPhase.REVIEW, "执行中断，请核对记录")
        else -> null
    }
    checkpointWithPublicWork(hold?.let { work(StudioTaskStatus.RUNNING, it.phase) }) {
        it.copy(phase = hold?.phase ?: it.phase, elapsed = elapsed, reason = hold?.message ?: message).note(message)
    }
    if (hold == null) {
        val status = if (failure is ToolApprovalDenied) StudioTaskStatus.CANCELLED else StudioTaskStatus.FAILED
        finish(status, message, work(status, record.phase))
    }
}

/** The session store owns the durable state. Only the foreground service drains the queue. */
internal class StudioQueue(
    val app: Context,
    val newModelClient: () -> okhttp3.OkHttpClient.Builder = { okhttp3.OkHttpClient.Builder() },
) {
    val error = MutableStateFlow("")
    val store = StudioTaskStore(File(app.filesDir, "studio-task.json")) {
        error.value = "部分任务或对话历史不可用"
    }
    val project = ProjectSession(app)
    val library = StudioLibrary(File(app.filesDir, "library"))
    val interactions = StudioAgentInteractionController()
    private val jobs = ConcurrentHashMap<String, StudioTaskExecution>()
    private val files = ConcurrentHashMap<String, StudioTurnAttachments>()
    val records = MutableStateFlow<List<StudioTaskRecord>>(emptyList())
    val active = MutableStateFlow<StudioTaskExecution?>(null)
    private val writers = StudioProjectWriters()

    fun projectReserved(uri: String?) = studioProjectReserved(uri, active.value?.record, records.value)

    fun <T> withProjectWrite(uri: String, block: () -> T): T =
        writers.write(uri, { projectReserved(uri) }, block)

    private val _liveProgress = MutableStateFlow<StudioLiveProgress?>(null)
    val liveProgress = _liveProgress.asStateFlow()
    @Volatile private var liveAttempt: StudioLiveAttempt? = null
    private var current: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var screen = WeakReference<CodingActivity>(null)
    private val startup = StudioQueueStartup()

    fun attach(activity: CodingActivity) {
        screen = WeakReference(activity)
        interactions.foreground = { screen.get()?.lifecycle?.currentState == Lifecycle.State.RESUMED }
        startup.attachRecovery(activity.lifecycle, { screen.get() === activity }) {
            scope.launch {
                startup.restore(::restoreTasks, { error.value = "恢复任务失败 · ${it.message}" }) {
                    if (screen.get()?.lifecycle?.currentState == Lifecycle.State.RESUMED) start()
                }
            }
        }
        // Recovery can finish after this activity has gone into the background.
        // Only the currently attached foreground host may wake the service.
        activity.lifecycle.onStudioQueueResumed { onForegroundOpportunity(activity) }
    }

    private suspend fun restoreTasks() {
        val saved = withContext(Dispatchers.IO) {
            try { library.migrate(app, project) }
            catch (failure: Exception) { error.value = "旧 APK 归档失败 · ${failure.message}" }
            StudioQueueRestore(store.tasks())
        }
        try {
            for (item in saved.pending) {
                if (jobs.containsKey(item.changeId)) continue
                val run = item.runForRestore()
                val record = withContext(Dispatchers.IO) {
                    store.restore(item, item.recoverRun(run))
                } ?: continue
                // Do not replace an owner that started or finished while the store was saving.
                synchronized(this) {
                    if (records.value.none { it.changeId == item.changeId }) register(record)
                }
            }
        } finally {
            // Publish the archive once, after the smaller set of live tasks.
            records.update(saved::merge)
        }
    }

    private fun attachedHost() = screen.get()?.takeUnless { it.isDestroyed || it.isFinishing }
    private fun canUseForeground(host: CodingActivity) = host.lifecycle.currentState == Lifecycle.State.RESUMED &&
        !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    fun host(): CodingActivity = attachedHost() ?: throw TaskHold(RunPhase.WAITING, "请返回 AAH 继续")
    fun foreground(): CodingActivity = host().takeIf(::canUseForeground)
        ?: throw TaskHold(RunPhase.WAITING, "请在前台重新确认")

    fun onForegroundOpportunity(host: CodingActivity) {
        if (screen.get() === host) start()
    }

    @Volatile private var attemptClock: StudioAttemptClock? = null
    private fun publish(item: StudioTaskRecord) {
        if (active.value?.record?.changeId == item.changeId) {
            attemptClock?.timing?.transition(SystemClock.elapsedRealtime(), item.phase)
        }
        records.update { list -> listOf(item) + list.filterNot { it.changeId == item.changeId } }
    }
    private fun register(item: StudioTaskRecord) {
        jobs[item.changeId] = StudioTaskExecution(store, item, ::publish)
        publish(item)
    }

    @Synchronized
    fun submit(
        item: StudioTaskRecord, attachments: StudioTurnAttachments = StudioTurnAttachments(), primaryOnly: Boolean = false,
    ): StudioTaskRecord {
        attachments.projectAttachment?.let { file ->
            require(item.run?.kind == RunKind.MODEL) { "工程附件仅用于当前模型任务" }
            file.checkSubmission(item.scope, project.uri?.toString(), files.values.mapNotNull { it.projectAttachment })
        }
        val rooted = if (item.scope.mode == TaskMode.PROJECT && item.run?.kind == RunKind.MODEL &&
            !item.restarted && item.run.fact("retryOf") == null && item.projects == null) {
            val target = Uri.parse(requireNotNull(item.target))
            if (primaryOnly) {
                require(project.uri == target) { "主工程已切换，请重新确认本轮范围" }
                item
            } else item.copy(projects = project.freezeTaskProjects(target))
        } else item
        rooted.checkTurnAttachments(!attachments.isEmpty)
        val saved = store.start(if (attachments.isEmpty) rooted else rooted.copy(hasTurnAttachments = true))
        if (!attachments.isEmpty) files[saved.changeId] = attachments
        register(saved)
        start()
        return saved
    }

    // A submission may arrive while attach is registering older on-disk jobs on the main thread.
    fun next() = if (startup.restoring) null else nextStudioQueued(jobs.values)

    fun start() = startup.startWithForeground(
        workReady = { active.value == null && next() != null },
        hostReady = { attachedHost()?.let(::canUseForeground) == true },
        launch = { checkNotNull(app.startForegroundService(Intent(app, StudioTaskService::class.java))) },
        onRejected = { stopForSystem("系统暂不允许后台执行，请返回前台继续") },
    )

    fun stopForSystem(reason: String) {
        startup.clearRequest()
        jobs.values.forEach { execution ->
            if (execution.record.phase.busy || execution.record.phase == RunPhase.QUEUED)
                execution.checkpoint { it.copy(phase = RunPhase.REVIEW, reason = reason) }
        }
        current?.cancel()
    }

    fun onServiceDestroyed(drain: Job) {
        stopForSystem("系统已停止执行服务")
        scope.wakeAfterServiceExit(drain, { foreground() }, ::start)
    }

    fun pause(id: String) {
        val task = jobs[id] ?: return
        task.checkpoint {
            when (it.phase) {
                RunPhase.QUEUED -> it.copy(phase = RunPhase.PAUSED)
                RunPhase.ACTIVE -> it.copy(phase = RunPhase.PAUSING, reason = "等待当前步骤结束")
                else -> it
            }
        }
        if (active.value == task && task.record.run?.pending?.isEmpty() == true &&
            task.record.run?.kind == RunKind.MODEL) current?.cancel(TaskHold(RunPhase.PAUSED, "已在工具边界暂停"))
    }

    fun needsAttachments(item: StudioTaskRecord) = item.hasTurnAttachments && files[item.changeId] == null

    // Both the activity and system installer handoff run on the main thread.
    fun requestTestsOnly(changeId: String, attempt: Int): StudioTestScopeResult {
        val task = active.value?.takeIf { it.record.changeId == changeId } ?: return StudioTestScopeResult.NOT_RUNNING
        val result = task.requestTestsOnly(changeId, attempt)
        if (result == StudioTestScopeResult.APPLIED) {
            liveAttempt?.takeIf { it.task === task && it.attempt == attempt }?.let {
                it.timeline.invalidateText()
                val change = it.timeline.begin("执行要求已收窄", StudioTimelineState.RUNNING)
                it.timeline.finish(change, StudioTimelineState.PASSED, "只跑测试，不安装；保留已经完成的操作")
            }
            screen.get()?.invalidateApprovalForScopeChange(changeId, attempt)
            interactions.invalidateForTestScope(changeId)
        }
        return result
    }

    fun resume(id: String, strict: Boolean, extra: Boolean) {
        val task = jobs[id] ?: return
        if (task.record.phase.group != 1 || task == active.value || task.record.requiresManualReview ||
            needsAttachments(task.record)) return
        task.checkpoint { it.resumeAfterConfirmation(strict, extra) }
        start()
    }

    fun retry(item: StudioTaskRecord): String? = try {
        val retry = item.retryRecord()
        val latest = store.load(item.scope, item.sessionId)
        val attempt = if (latest?.changeId == item.changeId) retry
            else retry.copy(sessionId = java.util.UUID.randomUUID().toString(), previousChangeId = null)
        if (records.value.any { it.run?.fact("retryOf") == item.changeId && !it.phase.ended }) null
        else submit(attempt).changeId
    } catch (e: Exception) {
        error.value = "重试失败 · ${e.message}"
        null
    }

    fun cancel(id: String) {
        val task = jobs[id] ?: return
        val record = task.record
        if (record.phase.ended) return
        val progress = liveAttempt?.takeIf { it.task === task }
        val clock = attemptClock?.takeIf { active.value === task }
        task.cancelFromQueue(progress?.finalWork(StudioTaskStatus.CANCELLED, RunPhase.CANCELLED), clock) {
            if (active.value == task) {
                liveAttempt?.takeIf { it.task === task }?.finish()
                current?.cancel()
                screen.get()?.gradleWorker?.discardPendingBuild()
            }
        }
        jobs.remove(id)
        files.remove(id)?.projectAttachment?.release()
        scope.launch {
            record.gradleJobs.filter { it.changeId == id }.forEach { ref ->
                try { host().gradleWorker.cancelJob(ref.jobId) }
                catch (failure: Exception) { error.value = "未能停止 Gradle 作业 · ${failure.message}" }
            }
        }
    }

    suspend fun drain(show: (StudioTaskRecord) -> Unit) {
        startup.clearRequest()
        while (true) {
            currentCoroutineContext().ensureActive()
            val task = next() ?: return
            if (!task.claim()) {
                if (jobs.remove(task.record.changeId, task)) files.remove(task.record.changeId)?.projectAttachment?.release()
                continue
            }
            try {
                runAttempt(task, show)
            } finally {
                val progress = liveAttempt
                current = null
                attemptClock = null
                liveAttempt = null
                progress?.finish()
                _liveProgress.value = progress?.snapshot()
                if (task.record.phase.ended) {
                    jobs.remove(task.record.changeId)
                    files.remove(task.record.changeId)?.projectAttachment?.release()
                }
            }
        }
    }

    private suspend fun runAttempt(task: StudioTaskExecution, show: (StudioTaskRecord) -> Unit) =
        active.runClaimed(task) {
            val record = task.record
            val run = requireNotNull(record.run)
            show(record)
            val timing = RunClock(run.elapsed, SystemClock.elapsedRealtime())
            attemptClock = StudioAttemptClock(task, run.attempt, timing)
            fun elapsed() = timing.elapsed(SystemClock.elapsedRealtime())
            val progress = if (run.kind == RunKind.MODEL) {
                StudioLiveAttempt(task, run.attempt, StudioTaskTimeline { entry ->
                    try {
                        // Persist each host-dispatched step before it can roll out of the preview.
                        store.recordDisplayWork(task.record, run.attempt, entry)
                    } catch (_: Exception) {
                        error.value = "未能保存一项对话工作记录"
                    }
                })
            } else null
            liveAttempt = progress
            _liveProgress.value = progress?.snapshot()
            val followProgress = progress?.let { attempt ->
                launch {
                    attempt.timeline.state.collect { if (liveAttempt === attempt) _liveProgress.value = attempt.snapshot() }
                }
            }
            val savePublicProgress = progress?.let { attempt ->
                launch(Dispatchers.IO) {
                    attempt.timeline.state.collectPublicWorkCheckpoints(
                        attempt.attempt,
                        // A process kill may lose this in-memory window. Terminal writes do not
                        // wait for the collector; they seal the current timeline in the task save.
                        afterWrite = { delay(PUBLIC_WORK_CHECKPOINT_MILLIS) },
                    ) { work ->
                        try {
                            task.recordPublicWork(work)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Presentation checkpoints must not stop the task or expose diagnostics.
                        }
                    }
                }
            }
            val runner = StudioRunner(this@StudioQueue, task, files[record.changeId] ?: StudioTurnAttachments(), progress?.timeline)
            // Enter the handler before a timer or user action can cancel this attempt.
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    withContext(Dispatchers.IO) {
                        writers.awaitPriorWrites(record)
                        if (elapsed() >= run.minutes * 60000L) throw TaskHold(RunPhase.BUDGET, TIME_BUDGET_EXHAUSTED)
                        val (reply, outcome, testsOnly) = runner.runTask()
                        ensureActive()
                        val target = task.record.target
                        val completed = if (target != null && record.scope.mode == TaskMode.NEW_PROJECT)
                            record.scope.copy(mode = TaskMode.PROJECT, target = target) else record.scope
                        task.complete(reply, completed, testsOnly, outcome, elapsed(),
                            progress?.finalWork(StudioTaskStatus.COMPLETED, RunPhase.DONE))
                    }
                } catch (failure: Exception) {
                    val message = runner.safe(failure.message ?: failure.javaClass.simpleName).take(STUDIO_FAILURE_LIMIT)
                    task.recordRunFailure(failure, message, elapsed()) { status, phase -> progress?.finalWork(status, phase) }
                }
            }
            current = job
            val ticker = launch(Dispatchers.IO) {
                watchStudioRunBudget(
                    timing.awaitingDecision, { run.minutes * 60000L - elapsed() }, SystemClock::elapsedRealtime,
                    onTick = {
                        task.checkpoint { it.copy(elapsed = elapsed()) }
                        ensureActive() // The ticker may have been cancelled during the synchronous write.
                        if (app.getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE)
                            withContext(Dispatchers.Main) { pause(record.changeId) }
                    },
                    onExpired = { job.cancel(TaskHold(RunPhase.BUDGET, TIME_BUDGET_EXHAUSTED)) },
                )
            }
            try { job.join() } finally {
                ticker.cancel()
                followProgress?.cancel()
                savePublicProgress?.cancel()
            }
        }

    companion object {
        @Volatile private var shared: StudioQueue? = null
        fun get(context: Context) = shared ?: synchronized(this) {
            shared ?: StudioQueue(context.applicationContext).also { shared = it }
        }
    }
}

internal const val OPEN_STUDIO_TASK = "dev.aah.openTask"

class StudioTaskService : Service() {
    private val queue by lazy { StudioQueue.get(this) }
    private var loop: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = queue.active.value?.record
        val action = intent?.action
        if (action != null) {
            if (current != null && current.acceptsControl(intent.getStringExtra("id"), intent.getIntExtra("attempt", -1))) {
                if (action == "pause") queue.pause(current.changeId)
                if (action == "cancel") queue.cancel(current.changeId)
            }
            if (loop == null) stopSelf()
            return START_NOT_STICKY
        }
        try {
            show(current ?: queue.next()?.record)
            if (loop?.isActive != true) loop = scope.launch {
                yield()
                try { queue.drain(::show) }
                catch (e: Exception) {
                    if (e is CancellationException && !isActive) throw e
                    queue.error.value = "执行服务中断 · ${e.message}"
                    queue.stopForSystem("服务已中断，请核对后继续")
                } finally {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        } catch (e: RuntimeException) {
            queue.stopForSystem("无法启动前台服务 · ${e.javaClass.simpleName}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun show(record: StudioTaskRecord?) {
        val channel = "studio.execution"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "任务进度", NotificationManager.IMPORTANCE_LOW))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = packageManager.getLaunchIntentForPackage(packageName)!!.apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(OPEN_STUDIO_TASK, record?.changeId)
        }
        val builder = Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.studio_symbol_list).setOngoing(true)
            .setContentTitle(if (record?.run?.kind == RunKind.BUILD) "AAH 正在构建" else "AAH 正在执行任务")
            .setUsesChronometer(true).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(PendingIntent.getActivity(this, record?.changeId.hashCode(), open, flags))
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (record != null) for ((key, label) in listOf("pause" to "暂停", "cancel" to "取消")) {
            val intent = Intent(this, StudioTaskService::class.java).setAction(key)
                .putExtra("id", record.changeId).putExtra("attempt", record.run?.attempt)
            val request = "${record.changeId}-${record.run?.attempt}".hashCode()
            builder.addAction(Notification.Action.Builder(null, label, PendingIntent.getService(this, request, intent, flags)).build())
        }
        startForeground(620, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        queue.stopForSystem("系统后台运行时限已到，请返回前台继续")
        stopSelf()
    }
    override fun onDestroy() {
        loop?.takeIf { it.isActive }?.let { queue.onServiceDestroyed(it) }
        scope.cancel()
        super.onDestroy()
    }
}
