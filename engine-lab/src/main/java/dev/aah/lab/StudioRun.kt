package dev.aah.lab

import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

internal enum class RunPhase(val title: String) {
    QUEUED("已排队"), ACTIVE("运行中"), PAUSING("暂停中"), PAUSED("已暂停"),
    WAITING("待重新确认"), NETWORK("等待网络"), REVIEW("中断待核对"), BUDGET("已达预算"),
    DONE("已完成"), FAILED("未完成"), CANCELLED("已取消");

    val ended get() = this in setOf(DONE, FAILED, CANCELLED)
    val busy get() = this in setOf(ACTIVE, PAUSING)
    val group get() = if (ended) 2 else if (busy || this == QUEUED) 0 else 1
}

internal enum class RunKind { MODEL, BUILD, TEST }

internal const val STUDIO_FAILURE_LIMIT = 400
internal const val STUDIO_RETRY_NOTE = "手动重试 · 保留上次执行回执"

internal class TaskHold(val phase: RunPhase, reason: String) : CancellationException(reason) {
    // Retain the failure site without chaining an exception whose message may contain private data.
    constructor(phase: RunPhase, safeReason: String, failure: Throwable) : this(phase, safeReason) {
        stackTrace = failure.stackTrace
    }
}

internal fun studioDigest(value: String) = value.toByteArray().studioDigest()
internal fun ByteArray.studioDigest() = MessageDigest.getInstance("SHA-256").digest(this).toHexString()

/** Monotonic time within a single ownership period. Never charge time spent awaiting a person. */
internal class RunClock(private val base: Long, start: Long) {
    private var since = start
    private var charged = 0L
    private val waiting = MutableStateFlow(false)
    val awaitingDecision = waiting.asStateFlow()

    @Synchronized fun transition(now: Long, phase: RunPhase) {
        if (!waiting.value) charged += (now - since).coerceAtLeast(0L)
        since = now
        waiting.value = phase == RunPhase.WAITING
    }
    @Synchronized fun elapsed(now: Long) = base + charged + if (waiting.value) 0L else (now - since).coerceAtLeast(0L)
}

internal data class StudioRun(
    val kind: RunKind,
    val project: String,
    val approval: ApprovalMode,
    val limit: Int = 48,
    val minutes: Int = 30,
    val rounds: Int = 3,
    val queued: Long = System.currentTimeMillis(),
    val phase: RunPhase = RunPhase.QUEUED,
    val attempt: Int = 0,
    val elapsed: Long = 0,
    val requests: Int = 0,
    val tokens: Long = 0,
    val repairs: Int = 0,
    val reason: String = "",
    val step: String = "",
    val log: String = "",
    val pending: Map<String, String> = emptyMap(),
    val executed: Map<String, String> = emptyMap(),
    val child: String = "",
    val evidence: JsonObject = JsonObject(emptyMap()),
    val engine: AgentEngineKind = AgentEngineKind.CODEX,
    val inputCache: InputCache? = null,
    val latestMainInputTokens: Long? = null,
    val latestMainTokensPerSecond: Double? = null,
    val testsOnly: Boolean = false,
    val projectInstallStarted: Boolean = false,
    // A local user can request this kind of build, not authorise a future use of the key.
    val releaseBuild: Boolean = false,
    val stepProjectId: String? = null,
    val touchedProjectIds: Set<String> = emptySet(),
    val requestMetrics: Map<ModelRequestKind, StudioRequestMetrics> = emptyMap(),
    // Assigned by the task store when a turn joins the queue, not by the wall clock.
    val queueOrder: Long? = null,
    val receiptFormat: StudioReceiptFormat = StudioReceiptFormat.CANONICAL,
    // Snapshot at queue admission, never read the mutable preference during execution.
    val deviceAssistant: Boolean = false,
) {
    init { require(!releaseBuild || kind == RunKind.BUILD) { "仅手动构建可选择自有签名" } }

    val remaining get() = minutes * 60000L - elapsed

    fun resumeAfterConfirmation(strict: Boolean, extra: Boolean): StudioRun {
        if (phase.group != 1 || (phase == RunPhase.BUDGET && !extra)) return this
        val extend = phase == RunPhase.BUDGET && extra
        return copy(phase = RunPhase.QUEUED, queued = System.currentTimeMillis(),
            approval = if (strict || pending.isNotEmpty()) ApprovalMode.REQUEST else approval,
            limit = limit + if (extend) 24 else 0, minutes = minutes + if (extend) 12 else 0,
            rounds = rounds + if (extend) 1 else 0).note("用户确认继续")
    }

    fun note(text: String) = copy(log = (log + redactTaskText(text).take(2200) + "\n").takeLast(24000))

    fun interrupted(readOnly: Boolean): StudioRun = when {
        !phase.busy -> this
        phase == RunPhase.PAUSING -> copy(phase = RunPhase.PAUSED, reason = "暂停时执行进程已退出，请核对最后一步")
        pending.isNotEmpty() -> copy(phase = RunPhase.REVIEW, reason = "需核对执行结果 · " + pending.values.joinToString().take(200))
        readOnly && attempt == 1 && kind == RunKind.MODEL && executed.isEmpty() ->
            copy(phase = RunPhase.QUEUED, reason = "从只读步骤恢复")
        else -> copy(phase = RunPhase.REVIEW, reason = "执行进程已退出，请核对记录后继续")
    }

    fun json() = buildJsonObject {
        put("kind", kind.name)
        put("receiptFormat", receiptFormat.name)
        if (kind == RunKind.MODEL) {
            put("engine", engine.name)
            put("deviceAssistant", deviceAssistant)
        }
        put("project", project)
        put("approval", approval.name)
        put("limit", limit)
        put("minutes", minutes)
        put("rounds", rounds)
        put("queued", queued)
        queueOrder?.let { put("queueOrder", it) }
        put("phase", phase.name)
        put("attempt", attempt)
        put("elapsed", elapsed)
        put("requests", requests)
        put("tokens", tokens)
        inputCache?.let { put("inputCache", it.json()) }
        if (requestMetrics.isNotEmpty()) putJsonObject("requestMetrics") {
            requestMetrics.forEach { (kind, metrics) -> put(kind.name, metrics.json()) }
        }
        latestMainInputTokens?.let { put("latestMainInputTokens", it) }
        latestMainTokensPerSecond?.let { put("latestMainTokensPerSecond", it) }
        if (testsOnly) put("testsOnly", true)
        if (projectInstallStarted) put("projectInstallStarted", true)
        if (releaseBuild) put("releaseBuild", true)
        stepProjectId?.let { put("stepProjectId", it) }
        if (touchedProjectIds.isNotEmpty()) put("touchedProjectIds", JsonArray(touchedProjectIds.map(::JsonPrimitive)))
        put("repairs", repairs)
        put("reason", reason)
        put("step", step)
        put("log", log)
        put("pending", JsonObject(pending.mapValues { JsonPrimitive(it.value) }))
        put("executed", JsonObject(executed.mapValues { JsonPrimitive(it.value) }))
        put("child", child)
        put("evidence", evidence)
    }

    companion object {
        fun read(value: JsonObject) = StudioRun(
            kind = RunKind.valueOf(value.getValue("kind").jsonPrimitive.content),
            // Existing digests cannot reveal their original member order. Never silently re-key old receipts.
            receiptFormat = value["receiptFormat"]?.let { StudioReceiptFormat.valueOf(it.jsonPrimitive.content) }
                ?: StudioReceiptFormat.LEGACY,
            // Only legacy runs lack an engine. Never resume an unknown engine as another one.
            engine = value["engine"]?.let { AgentEngineKind.valueOf(it.jsonPrimitive.content) } ?: AgentEngineKind.CODEX,
            // Every pre-mode model task had these tools. Preserve its catalogue on restore, not the new default.
            // Only a missing field is legacy; a malformed present value never enables personal tools.
            deviceAssistant = value["kind"] == JsonPrimitive(RunKind.MODEL.name) &&
                ("deviceAssistant" !in value || value["deviceAssistant"] == JsonPrimitive(true)),
            project = value.getValue("project").jsonPrimitive.content,
            approval = ApprovalMode.valueOf(value.getValue("approval").jsonPrimitive.content),
            limit = value.getValue("limit").jsonPrimitive.int,
            minutes = value.getValue("minutes").jsonPrimitive.int,
            rounds = value.getValue("rounds").jsonPrimitive.int,
            queued = value.getValue("queued").jsonPrimitive.long,
            queueOrder = value["queueOrder"]?.jsonPrimitive?.long,
            phase = RunPhase.valueOf(value.getValue("phase").jsonPrimitive.content),
            attempt = value.getValue("attempt").jsonPrimitive.int,
            elapsed = value.getValue("elapsed").jsonPrimitive.long,
            requests = value.getValue("requests").jsonPrimitive.int,
            tokens = value.getValue("tokens").jsonPrimitive.long,
            inputCache = value.readInputCache(),
            requestMetrics = value.readRequestMetrics(),
            latestMainInputTokens = value.reportedTokenCount("latestMainInputTokens"),
            latestMainTokensPerSecond = (value["latestMainTokensPerSecond"] as? JsonPrimitive)
                ?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() && it > 0 },
            testsOnly = (value["testsOnly"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: false,
            projectInstallStarted = (value["projectInstallStarted"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: false,
            releaseBuild = value["releaseBuild"]?.let { require(!it.jsonPrimitive.isString); it.jsonPrimitive.boolean } ?: false,
            stepProjectId = (value["stepProjectId"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
            touchedProjectIds = (value["touchedProjectIds"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content }
                .distinct().take(MAX_SECONDARY_PROJECTS + 1).toSet(),
            repairs = value.getValue("repairs").jsonPrimitive.int,
            reason = value.getValue("reason").jsonPrimitive.content,
            step = value.getValue("step").jsonPrimitive.content,
            log = value.getValue("log").jsonPrimitive.content,
            pending = value.getValue("pending").jsonObject.mapValues { it.value.jsonPrimitive.content },
            executed = value.getValue("executed").jsonObject.mapValues { it.value.jsonPrimitive.content },
            child = value.getValue("child").jsonPrimitive.content,
            evidence = value.getValue("evidence").jsonObject,
        )
    }
}

/** Old pending records can predate the entire run envelope as well as the device-mode field. */
internal fun StudioTaskRecord.runForRestore() = run ?: StudioRun(
    RunKind.MODEL, target?.substringAfterLast("%2F") ?: "本机", ApprovalMode.REQUEST,
    phase = RunPhase.ACTIVE, attempt = 1, deviceAssistant = true,
)

internal val StudioTaskRecord.target get() = run?.child?.ifBlank { null } ?: scope.target
internal val StudioTaskRecord.phase get() = when (status) {
    StudioTaskStatus.RUNNING -> run?.phase ?: RunPhase.REVIEW
    StudioTaskStatus.COMPLETED -> RunPhase.DONE
    StudioTaskStatus.FAILED -> RunPhase.FAILED
    StudioTaskStatus.CANCELLED -> RunPhase.CANCELLED
    StudioTaskStatus.INTERRUPTED -> RunPhase.REVIEW
}

internal enum class StudioReceiptFormat { LEGACY, CANONICAL }

// JSON object fields are unordered at every depth; array order and primitive representation are meaningful.
private fun JsonElement.orderedReceiptArgs(): JsonElement = when (this) {
    is JsonObject -> JsonObject(toSortedMap().mapValues { (_, value) -> value.orderedReceiptArgs() })
    is JsonArray -> JsonArray(map { it.orderedReceiptArgs() })
    is JsonPrimitive -> this
}

internal fun operationId(
    name: String, args: JsonObject, apk: String?, format: StudioReceiptFormat = StudioReceiptFormat.CANONICAL,
): String {
    val version = if (name == "verify_project_ui" || name == "install_project_apk") apk.orEmpty() else ""
    val identity = when (format) {
        StudioReceiptFormat.LEGACY -> JsonObject(args.toSortedMap())
        StudioReceiptFormat.CANONICAL -> args.orderedReceiptArgs()
    }
    return studioDigest(name + version + identity)
}

internal enum class WriteOutcome { CONFIRMED, UNCHANGED, UNKNOWN }

internal fun checkPendingWrite(before: String?, after: String, actual: String?): WriteOutcome = when {
    actual == after -> WriteOutcome.CONFIRMED
    before != null && before == (actual ?: "absent") -> WriteOutcome.UNCHANGED
    else -> WriteOutcome.UNKNOWN
}

internal fun StudioTaskRecord.retryRecord(): StudioTaskRecord {
    require(status == StudioTaskStatus.FAILED && !hasTurnAttachments)
    val former = requireNotNull(run)
    val crossDuplicateFacts = projects?.let { listOf(it.primary) + it.secondary }.orEmpty().flatMap {
        listOf(crossProjectFact(it.id, "revision"), crossProjectFact(it.id, "lastJobBeforeEdit"))
    }.toSet()
    check(former.pending.isEmpty()) { "仍有未核对的操作" }
    val retry = StudioRun(former.kind, former.project, ApprovalMode.REQUEST,
        former.limit, former.minutes, former.rounds, attempt = former.attempt, child = former.child,
        executed = former.executed, receiptFormat = former.receiptFormat, log = former.log.takeLast(1800), engine = former.engine,
        deviceAssistant = former.deviceAssistant, testsOnly = former.testsOnly,
        projectInstallStarted = former.projectInstallStarted, releaseBuild = former.releaseBuild,
        // Carry only duplicate guards, never a previous task's test or delivery evidence.
        evidence = JsonObject(former.evidence.filterKeys {
            it == "lastJobBeforeConfirmedEdit" || it.startsWith("gradleLaunch:") || it in crossDuplicateFacts
        }),
    ).withFacts("retryOf" to changeId)
        .note(STUDIO_RETRY_NOTE)
    return StudioTaskRecord(scope, task, run = retry, sessionId = sessionId, previousChangeId = changeId,
        sessionTitle = sessionTitle, history = history, memory = memory, gradleJobs = gradleJobs, projects = projects)
}

internal fun StudioTaskRecord.acceptsControl(id: String?, attempt: Int): Boolean =
    id == changeId && attempt == run?.attempt && !phase.ended
