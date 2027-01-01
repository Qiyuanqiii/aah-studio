package dev.aah.lab

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

private const val MAX_HISTORY_BYTES = 192 * 1024
private const val MAX_HISTORY_TURNS = 6
private const val MAX_RECEIPT_BYTES = 96 * 1024
private const val MAX_SESSIONS = 24
private const val MAX_TITLE_CODE_POINTS = 120
private const val MAX_GRADLE_JOB_REFS = 8
private const val MAX_DELIVERY_BYTES = 8 * 1024
private const val TASK_STORE_VERSION = 1

internal data class StudioTaskScope @JvmOverloads constructor(
    val mode: TaskMode, val target: String?, val endpoint: String, val model: String,
    val planProfile: String? = null,
) {
    fun matches(provider: ProviderSettings) = provider.model == model &&
        provider.responsesUrl.toString() == endpoint && provider.chatGpt?.profileId == planProfile
}

internal val TaskMode.conversationMode: TaskMode get() = if (this == TaskMode.DEVICE) TaskMode.CODE else this

// A blank conversation never inherits a hidden task from the same folder or model.
internal fun nextStudioTurn(scope: StudioTaskScope, text: String, displayed: StudioTaskRecord?): StudioTaskRecord {
    if (displayed == null || scope.mode == TaskMode.NEW_PROJECT || (displayed.run != null && displayed.run.kind != RunKind.MODEL)) {
        return StudioTaskRecord(scope, text)
    }
    return displayed.forNext(text, scope, newConversation = displayed.status == StudioTaskStatus.RUNNING)
}

// Validate the connection before switching the project, which can release the current build.
internal fun StudioTaskRecord.checkConversationProvider(provider: ProviderSettings?) {
    if (run?.kind != RunKind.MODEL) return
    check(provider != null && scope.matches(provider)) {
        "请先恢复原模型与服务地址，以及原计费账户"
    }
}

internal enum class StudioTaskStatus { RUNNING, COMPLETED, CANCELLED, FAILED, INTERRUPTED }

internal data class StudioGradleJobRef @JvmOverloads constructor(
    val jobId: String, val project: String, val changeId: String,
    val projectId: String? = null, val grantGeneration: String? = null, val operation: String? = null,
) {
    fun belongsTo(root: StudioProjectRoot) =
        project == root.uri && projectId == root.id && grantGeneration == root.grantGeneration
}

internal fun gradleHistoryGapKey(root: StudioProjectRoot?) =
    if (root == null) "gradleHistoryGap" else crossProjectFact(root.id, "gradleHistoryGap")

internal fun StudioTaskRecord.hasGradleHistoryGap(root: StudioProjectRoot?): Boolean {
    val frozenRoot = root?.let { projects?.lookup(it.id) }
    return (if (root == null) projects == null else frozenRoot?.sameGrant(root) == true) &&
        run?.fact(gradleHistoryGapKey(root)) == "true"
}

private fun StudioTaskRecord.markLegacyGradleRetention(): StudioTaskRecord {
    // Old records only had a rolling suffix. A full suffix says nothing about earlier jobs.
    if (run == null || gradleJobs.size < MAX_GRADLE_JOB_REFS || gradleJobs.none { it.changeId == changeId } ||
        status !in setOf(StudioTaskStatus.RUNNING, StudioTaskStatus.INTERRUPTED)) return this
    val frozen = projects
    val keys = if (frozen == null) listOf(gradleHistoryGapKey(null))
        else (listOf(frozen.primary) + frozen.secondary).map(::gradleHistoryGapKey)
    return copy(run = run.withFacts(*keys.map { it to "true" }.toTypedArray()))
}

private fun StudioTaskRecord.retainGradleJob(job: StudioGradleJobRef): Pair<List<StudioGradleJobRef>, StudioRun?> {
    val all = gradleJobs + job
    if (all.size <= MAX_GRADLE_JOB_REFS) return all to run
    val frozen = projects
    val roots = frozen?.let { listOf(it.primary) + it.secondary }.orEmpty()
    val boundaries = if (frozen == null) setOfNotNull(run?.fact("lastJobBeforeEdit"), run?.fact("lastJobBeforeConfirmedEdit"))
        else roots.mapNotNull { run?.fact(crossProjectFact(it.id, "lastJobBeforeEdit")) }.toSet()
    // The edit fence is an ID, not an index; never evict it while retaining older jobs.
    // There are at most five frozen roots, so some slot always lies outside these fences.
    // Always keep the incoming reference: callers must be able to poll the ID we return.
    val removable = gradleJobs.filterNot { it.jobId in boundaries }
    fun root(ref: StudioGradleJobRef) = roots.firstOrNull(ref::belongsTo)
    fun isCurrent(ref: StudioGradleJobRef): Boolean = when {
        ref.changeId != changeId -> false
        ref == job -> true
        frozen == null -> isCurrentGradleJob(ref.jobId)
        else -> root(ref)?.let { crossProjectJobIsCurrent(it, ref.jobId) } == true
    }
    val evicted = removable.firstOrNull { !isCurrent(it) }
        ?: removable.firstOrNull { it.operation == "list" }
        ?: removable.first()
    val evidence = if (evicted.operation == "list" || !isCurrent(evicted)) run
        else run?.withFacts(gradleHistoryGapKey(root(evicted)) to "true")
    return all.filterNot { it.jobId == evicted.jobId } to evidence
}

internal data class StudioTaskSummary(
    val sessionId: String,
    val task: String,
    val status: StudioTaskStatus,
    val updatedAtMillis: Long,
    val pinned: Boolean = false,
    val originalTitle: String = task,
    val match: String? = null,
)

internal data class StudioConversationHead(val changeId: String, val title: String, val updatedAtMillis: Long)

internal data class StudioTaskRecord(
    val scope: StudioTaskScope,
    val task: String,
    val status: StudioTaskStatus = StudioTaskStatus.RUNNING,
    val restarted: Boolean = false,
    val sideEffect: String? = null,
    val history: List<JsonObject> = emptyList(),
    val receipts: List<JsonObject> = emptyList(),
    val changeId: String = UUID.randomUUID().toString(),
    val sessionId: String = UUID.randomUUID().toString(),
    val updatedAtMillis: Long = 0L,
    val gradleJobs: List<StudioGradleJobRef> = emptyList(),
    val sessionTitle: String = taskTitle(task),
    val previousChangeId: String? = null,
    val agentProgress: StudioAgentTaskProgress = StudioAgentTaskProgress(),
    val delivery: JsonObject? = null,
    val memory: StudioConversationMemory = StudioConversationMemory(),
    val hasTurnAttachments: Boolean = false,
    val endNote: String? = null,
    val run: StudioRun? = null,
    val publicWork: List<StudioPublicWorkAttempt> = emptyList(),
    val projects: StudioTaskProjects? = null,
) {
    init {
        require(projects == null || (scope.mode == TaskMode.PROJECT && scope.target == projects.primary.uri &&
            projects.secondary.isNotEmpty())) { "任务主工程与冻结授权不一致" }
    }
    val hasAgentInteraction: Boolean get() = agentProgress.question?.changeId == changeId ||
        agentProgress.plan?.changeId == changeId

    fun canRestart(currentScope: StudioTaskScope?) = status == StudioTaskStatus.RUNNING &&
        projects == null && scope == currentScope && !restarted && sideEffect == null && !hasAgentInteraction && !hasTurnAttachments

    fun modelHistory(): List<JsonObject> {
        val messages = listOfNotNull(memory.context()?.let { conversationMessage("user", it) }) +
            history.filterNot { it.text("role") == "assistant" && it.messageText().isNullOrEmpty() }
        if (!restarted) return messages
        return messages + conversationMessage("user", task) + receipts.flatMapIndexed { index, receipt ->
            val id = "call_aah_checkpoint_$index"
            listOf(
                buildJsonObject {
                    put("type", "function_call")
                    put("name", receipt.getValue("name"))
                    put("arguments", receipt.getValue("arguments").toString())
                    put("call_id", id)
                },
                buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", id)
                    put("output", receipt.getValue("output"))
                },
            )
        }
    }

    fun forNext(task: String, scope: StudioTaskScope, newConversation: Boolean): StudioTaskRecord {
        if (this.scope != scope || newConversation) return StudioTaskRecord(scope, task)
        return StudioTaskRecord(scope, task, history = history, sessionId = sessionId, gradleJobs = gradleJobs,
            sessionTitle = sessionTitle, previousChangeId = changeId, agentProgress = agentProgress, delivery = delivery, memory = memory)
    }

    fun complete(reply: String, scope: StudioTaskScope): StudioTaskRecord {
        val turns = history.chunked(2) + listOf(listOf(conversationMessage("user", task), conversationMessage("assistant", reply)))
        val retained = turns.takeLast(MAX_HISTORY_TURNS).boundedSuffix(MAX_HISTORY_BYTES) { JsonArray(it).wireSize() }
        val older = turns.dropLast(retained.size).map { exchange ->
            exchange.mapIndexed { index, message ->
                val limit = if (index == 0) 480 else 830
                "${message.text("role")}: ${memoryExcerpt(message.messageText().orEmpty(), limit)}"
            }.joinToString("\n")
        }
        return copy(scope = scope, status = StudioTaskStatus.COMPLETED, history = retained.flatten(), receipts = emptyList(),
            memory = memory.archive(older))
    }

    fun reply() = history.lastOrNull()?.messageText()
}

/** An in-process, one-shot capability: no request payload, per-call ID or replay log on disk. */
internal class StudioHostedSearchReservation(
    val reserved: StudioTaskRecord, private var settle: ((ResponsesUsage) -> StudioTaskRecord?)?,
) {
    @Synchronized fun record(report: ResponsesUsage): StudioTaskRecord? {
        val commit = settle ?: return null
        settle = null // Never replay an ambiguous I/O failure or a write followed by a failed publisher.
        return commit(report)
    }
}

private fun StudioTaskRecord.sameHostedAttempt(other: StudioTaskRecord): Boolean =
    scope == other.scope && sessionId == other.sessionId && changeId == other.changeId &&
        run?.kind == RunKind.MODEL && other.run?.kind == RunKind.MODEL &&
        run.attempt == other.run.attempt && run.queueOrder == other.run.queueOrder

internal class StudioTaskStore @JvmOverloads constructor(
    private val file: File,
    private val onHistoryFailure: () -> Unit = {},
) {
    private val archive = File(file.parentFile, "task-history")
    private val displayLedger = StudioConversationLedger(File(file.parentFile, "studio-conversation-display-v1"))
    // Only IDs survive the background scan. They locate candidates, never authorize a turn.
    private var legacyTurns: Map<String, List<String>>? = null

    fun tasks(): List<StudioTaskRecord> {
        val state = synchronized(lock) { read() }
        val archived = archivedTasks()
        historyBestEffort { ensureDisplayLedger(state, archived) }
        return (state.records + archived).distinctBy { it.changeId }
    }

    // Archive entries are published by atomic rename. Keep enumeration and parsing off
    // the store monitor, including when an old install has no display ledger yet.
    private fun archivedTasks(): List<StudioTaskRecord> {
        val invalid = hashSetOf<String>()
        val records = archive.listFiles().orEmpty().filter { it.extension == "json" }.mapNotNull { entry ->
            var sessionId: String? = null
            val record = historyBestEffort {
                val json = Json.parseToJsonElement(entry.readText()).jsonObject
                sessionId = json.text("sessionId")
                json.toRecord().also { check(archiveEntry(it.changeId) == entry) }
            }
            if (record == null) sessionId?.let(invalid::add)
            record
        }
        val index = records.groupBy({ it.sessionId }, { it.changeId }).toMutableMap()
        invalid.forEach { index[it] = emptyList() }
        synchronized(lock) { legacyTurns = index }
        return records
    }

    private fun ensureDisplayLedger(hot: Sessions? = null, snapshot: List<StudioTaskRecord>? = null) {
        if (displayLedger.migrated) return
        synchronized(migrationLock) {
            if (displayLedger.migrated) return
            val state = hot ?: synchronized(lock) { read() }
            val archived = snapshot ?: archivedTasks()
            val ordered = displayOrder(state, (state.records + archived).distinctBy { it.changeId })
            // A long migration must not monopolize task admission. Only a single
            // display transaction at a time needs the same monitor as normal writes.
            for (record in ordered) synchronized(lock) {
                if (displayLedger.migrated) return
                displayLedger.importLegacyTurn(record)
            }
            synchronized(lock) {
                if (displayLedger.migrated) return
                val previous = state.records.associateBy { it.changeId }
                val newer = read().records.filter { previous[it.changeId] != it }
                displayLedger.importLegacy(newer.asReversed())
            }
        }
    }

    private fun displayOrder(state: Sessions, records: List<StudioTaskRecord>): List<StudioTaskRecord> {
        val present = state.records.mapTo(hashSetOf()) { it.changeId }
        return records.sortedWith(compareBy({ it.updatedAtMillis }, { it.changeId in present }, { it.changeId }))
    }

    private inline fun <T> historyBestEffort(
        onReadFailure: (Exception) -> Unit = {}, block: () -> T,
    ): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (failure: Exception) {
        runCatching(onHistoryFailure)
        onReadFailure(failure)
        null
    }

    private fun recoverDisplayScope(sessionId: String, state: Sessions? = null): StudioDisplayScopeMove? {
        val move = displayLedger.scopeMove(sessionId) ?: return null
        if (move.finished) return move
        fun StudioTaskRecord.matchesMove() = this.sessionId == move.sessionId && this.changeId == move.changeId
        val committed = (state ?: read()).records.firstOrNull { it.matchesMove() }
            ?: File(archive, "${studioDigest(move.changeId)}.json").takeIf { it.isFile }?.let {
                Json.parseToJsonElement(it.readText()).jsonObject.toRecord().takeIf { item -> item.matchesMove() }
            }
        if (committed == null || committed.scope != move.to || !move.from.createdProject(committed.scope, committed.status))
            return move // The authoritative write did not commit; keep the source where it was.
        return displayLedger.finishScopeMove(move, committed)
    }

    private inline fun <T> withDisplayLedger(block: () -> T): T {
        ensureDisplayLedger()
        return synchronized(lock, block)
    }

    fun conversationReply(scope: StudioTaskScope, sessionId: String, changeId: String): String? = withDisplayLedger {
        if (recoverDisplayScope(sessionId)?.permits(scope) == false) return@withDisplayLedger null
        displayLedger.conversationReply(scope, sessionId, changeId)
    }

    fun conversationPage(
        scope: StudioTaskScope, sessionId: String, excludeChangeId: String? = null,
        before: String? = null, limit: Int = 8,
    ): StudioConversationPage = withDisplayLedger {
        if (recoverDisplayScope(sessionId)?.permits(scope) == false) return@withDisplayLedger StudioConversationPage(emptyList(), null)
        displayLedger.conversationPage(scope, sessionId, excludeChangeId, before, limit)
    }

    fun publicWorkPage(
        scope: StudioTaskScope, sessionId: String, changeId: String,
        before: StudioPublicWorkCursor? = null, limit: Int = 16,
    ): StudioPublicWorkPage = withDisplayLedger {
        if (recoverDisplayScope(sessionId)?.permits(scope) == false) return@withDisplayLedger StudioPublicWorkPage(emptyList(), null)
        displayLedger.publicWorkPage(scope, sessionId, changeId, before, limit)
    }

    fun recordDisplayWork(record: StudioTaskRecord, attempt: Int, row: StudioTimelineEntry) = withDisplayLedger {
        if (record.run?.kind != RunKind.MODEL || record.run.attempt != attempt || record.status != StudioTaskStatus.RUNNING)
            return@withDisplayLedger
        val step = row.publicWorkStep() ?: return@withDisplayLedger
        if (recoverDisplayScope(record.sessionId)?.permits(record.scope) == false) return@withDisplayLedger
        displayLedger.work(record, attempt, step)
    }

    // An outgoing turn must be durable before its slot is reused or evicted.
    private fun archive(record: StudioTaskRecord) {
        check(archive.isDirectory || archive.mkdirs()) { "无法保存历史任务" }
        val name = studioDigest(record.changeId)
        val next = File(archive, "$name.tmp")
        FileOutputStream(next).use { stream ->
            stream.write(record.toJson().toString().toByteArray())
            stream.fd.sync()
        }
        Files.move(next.toPath(), File(archive, "$name.json").toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    fun load(): StudioTaskRecord? = synchronized(lock) { read().latest() }

    fun load(scope: StudioTaskScope, sessionId: String? = null): StudioTaskRecord? = synchronized(lock) {
        read().scoped(scope, sessionId)
    }

    /** Inspector navigation only: do not change the queue's definition of a live session. */
    fun conversationFromTask(scope: StudioTaskScope, sessionId: String): StudioTaskRecord? =
        conversationOwner(scope, sessionId)?.task

    fun draftSummary(scope: StudioTaskScope, sessionId: String): StudioTaskSummary? {
        // A missing owner is not an error; a failed archive read can be retried in the inbox.
        // Leave the message empty so the UI uses its localized error, not a filename or JSON excerpt.
        val owner = conversationOwner(scope, sessionId) { throw IOException(null, it) } ?: return null
        val task = owner.task
        return StudioTaskSummary(sessionId, owner.alias ?: task.sessionTitle, task.status,
            task.updatedAtMillis, originalTitle = task.sessionTitle)
    }

    private fun conversationOwner(
        scope: StudioTaskScope, sessionId: String, onArchiveReadFailure: ((Exception) -> Unit)? = null,
    ): ColdOwner? {
        fun Sessions.current() = records.firstOrNull { it.sessionId == sessionId }
        synchronized(lock) {
            val state = read()
            state.current()?.let { return if (it.scope == scope) ColdOwner(it, state.names[sessionId]) else null }
            if (archiveHead(sessionId).exists() || legacyTurns != null)
                return archivedConversation(scope, sessionId, state, onArchiveReadFailure)
        }
        // Inspector navigation runs on IO. If it beat startup, prepare the legacy index
        // here, then check again for an owner committed while the scan was in flight.
        archivedTasks()
        return synchronized(lock) {
            val state = read()
            state.current()?.let { return if (it.scope == scope) ColdOwner(it, state.names[sessionId]) else null }
            archivedConversation(scope, sessionId, state, onArchiveReadFailure)
        }
    }

    // A cold alias is display metadata, not conversation text or evidence of an owner.
    private data class ColdOwner(val task: StudioTaskRecord, val alias: String? = null)

    private fun archivedConversation(
        scope: StudioTaskScope, sessionId: String, state: Sessions, onReadFailure: ((Exception) -> Unit)? = null,
    ): ColdOwner? = historyBestEffort(onReadFailure ?: {}) {
        fun File.isIndexedFile(): Boolean {
            if (isFile) return true
            // Only the draft inbox distinguishes damaged metadata from an absent owner.
            if (onReadFailure != null && exists()) throw IOException()
            return false
        }
        val head = archiveHead(sessionId)
        if (head.exists()) {
            if (!head.isIndexedFile()) return null
            val value = head.readText()
            // The original index is just the opaque change ID; keep accepting it unchanged.
            val meta = if (value.startsWith("{") && !archiveEntry(value).isFile)
                Json.parseToJsonElement(value).jsonObject else null
            if (meta != null && meta.text("version") != "1") return null
            val id = meta?.let { it.text("changeId") ?: return null } ?: value
            val entry = archiveEntry(id)
            if (!entry.isIndexedFile()) return null
            return Json.parseToJsonElement(entry.readText()).jsonObject.toRecord().takeIf {
                it.changeId == id && it.sessionId == sessionId && it.scope == scope
            }?.let { ColdOwner(it, meta?.text("alias")) }
        }

        // Pre-index archives have no persisted sequence. Only accept a single record or a
        // complete, uncompacted transcript whose prefixes prove every turn. Clock order and
        // the best-effort display ledger alone are not an authority for model continuation.
        if (recoverDisplayScope(sessionId, state)?.permits(scope) == false) return null
        val ids = legacyTurns?.get(sessionId) ?: return null
        if (ids.isEmpty() || ids.size > MAX_HISTORY_TURNS) return null
        val records = ids.map { id ->
            val entry = archiveEntry(id)
            if (!entry.isFile) return null
            Json.parseToJsonElement(entry.readText()).jsonObject.toRecord().takeIf {
                it.changeId == id && it.sessionId == sessionId && it.scope == scope
            } ?: return null
        }
        val display = displayLedger.conversationPage(scope, sessionId, null, null, 1).turns.singleOrNull()
        if (display != null && records.none { it.changeId == display.changeId }) return null
        if (records.size == 1) return ColdOwner(records.single())
        val ordered = records.sortedBy { it.history.size }
        val latest = ordered.last()
        latest.takeIf {
            ordered.withIndex().all { (index, turn) ->
                val size = (index + 1) * 2
                turn.status == StudioTaskStatus.COMPLETED && turn.memory == StudioConversationMemory() &&
                    turn.history.size == size && turn.history == latest.history.take(size)
            }
        }?.let { ColdOwner(it) }
    }

    private fun archiveHead(sessionId: String) = File(File(archive, "heads"), studioDigest(sessionId))

    private fun archiveEntry(changeId: String) = File(archive, "${studioDigest(changeId)}.json")

    private fun checkColdConversation(record: StudioTaskRecord, state: Sessions): String? {
        val expected = record.previousChangeId ?: return null
        val head = archiveHead(record.sessionId)
        val parent = archiveEntry(expected)
        // A first submission can carry an in-memory transcript (for example a prepared
        // conversation). Don't enumerate unrelated archive entries to prove that it is new.
        if (!head.exists() && !parent.exists()) {
            check(legacyTurns?.containsKey(record.sessionId) != true &&
                !displayLedger.hasConversationEvidence(record.scope, record.sessionId)) { "会话中的任务已变更" }
            return null
        }
        val latest = archivedConversation(record.scope, record.sessionId, state)
        check(latest != null && latest.task.changeId == expected && latest.task.status != StudioTaskStatus.RUNNING) { "会话中的任务已变更" }
        return latest.alias
    }

    fun recent(scope: StudioTaskScope): List<StudioTaskSummary> = synchronized(lock) {
        read().summaries(scope)
    }

    // A rename leaves the turn ID unchanged. Read the title and turn metadata together.
    fun conversationHead(scope: StudioTaskScope, id: String): StudioConversationHead? = synchronized(lock) {
        val state = read()
        state.scoped(scope, id)?.let { StudioConversationHead(it.changeId, state.displayTitle(it), it.updatedAtMillis) }
    }

    // Keep display preferences outside task records. Running jobs can still write older snapshots.
    fun updateConversation(scope: StudioTaskScope, id: String, pinned: Boolean? = null,
        title: String? = null): List<StudioTaskSummary> = synchronized(lock) {
        val state = read()
        val record = checkNotNull(state.scoped(scope, id)) { "该对话已不可用，请刷新后重试" }
        val pins = when (pinned) {
            null -> state.pins
            true -> state.pins + id
            false -> state.pins - id
        }
        val names = if (title == null) state.names else {
            val name = title.trim()
            require(name.codePointCount(0, name.length) in 1..MAX_TITLE_CODE_POINTS && name.none { it.isISOControl() }) {
                "请输入 1 至 $MAX_TITLE_CODE_POINTS 个字符的单行标题"
            }
            if (name == record.sessionTitle) state.names - id else state.names + (id to redactTaskText(name))
        }
        val next = state.copy(pins = pins, names = names)
        write(next, state)
        next.summaries(scope)
    }

    fun select(scope: StudioTaskScope, sessionId: String): StudioTaskRecord? = synchronized(lock) {
        val state = read()
        val record = state.scoped(scope, sessionId) ?: return@synchronized null
        write(state.withRecord(record, moveToFront = true, makeLatest = true), state)
        record
    }

    fun save(record: StudioTaskRecord): StudioTaskRecord = save(record, starting = false)

    /** A freshly submitted or cancelled turn may have taken ownership since tasks() returned. */
    fun restore(snapshot: StudioTaskRecord, resumed: StudioRun): StudioTaskRecord? = synchronized(lock) {
        val current = read().scoped(snapshot.scope, snapshot.sessionId)
        if (current != snapshot || current.status != StudioTaskStatus.RUNNING) return@synchronized null
        if (current.run == resumed) current else save(current.copy(run = resumed))
    }

    fun reserveHostedSearch(expected: StudioTaskRecord): StudioHostedSearchReservation? = synchronized(lock) {
        val state = read()
        val owner = state.scoped(expected.scope, expected.sessionId) ?: return@synchronized null
        val run = owner.run ?: return@synchronized null
        if (!owner.sameHostedAttempt(expected) || owner.status != StudioTaskStatus.RUNNING ||
            run.phase != RunPhase.ACTIVE || run.requests >= run.limit) return@synchronized null
        val saved = owner.copy(run = run.recordModelRequest(ModelRequestKind.WEB_SEARCH),
            updatedAtMillis = System.currentTimeMillis())
        write(state.withRecord(saved, moveToFront = false, makeLatest = false), state)
        StudioHostedSearchReservation(saved) { report -> settleHostedSearch(saved, report) }
    }

    // Patch only usage on the authoritative record; a cancelled slot may already be archived.
    // Never use save(staleSnapshot): it could replace newer work, reorder it or recreate a missing slot.
    private fun settleHostedSearch(reserved: StudioTaskRecord, report: ResponsesUsage): StudioTaskRecord? = synchronized(lock) {
        val state = read()
        val hot = state.records.firstOrNull { it.sessionId == reserved.sessionId && it.changeId == reserved.changeId }
        val owner = hot ?: archiveEntry(reserved.changeId).takeIf { it.isFile }?.let {
            Json.parseToJsonElement(it.readText()).jsonObject.toRecord()
        } ?: return@synchronized null
        if (!owner.sameHostedAttempt(reserved)) return@synchronized null
        val run = requireNotNull(owner.run)
        val kind = ModelRequestKind.WEB_SEARCH
        val slot = requireNotNull(reserved.run).requestMetrics.getValue(kind).requests
        if ((run.requestMetrics[kind]?.requests ?: 0) < slot) return@synchronized null
        val live = hot != null && owner.status == StudioTaskStatus.RUNNING && run.phase != RunPhase.QUEUED && !run.phase.ended
        if (!live && owner.status != StudioTaskStatus.CANCELLED) return@synchronized null
        val saved = owner.copy(run = run.withResponseUsage(report, kind))
        if (saved != owner) {
            if (hot == null) archive(saved)
            else write(state.withRecord(saved, moveToFront = false, makeLatest = false), state)
        }
        saved
    }

    fun saveDisplayedCompletion(record: StudioTaskRecord, reply: String): StudioTaskRecord {
        historyBestEffort { ensureDisplayLedger() }
        return save(record, starting = false, displayReply = reply)
    }

    fun claim(record: StudioTaskRecord): StudioTaskRecord? = synchronized(lock) {
        val current = read().scoped(record.scope, record.sessionId) ?: return@synchronized null
        if (current.changeId != record.changeId || current.phase != RunPhase.QUEUED) return@synchronized null
        val run = requireNotNull(current.run)
        save(current.copy(restarted = current.restarted || run.attempt > 0,
            run = run.copy(phase = RunPhase.ACTIVE, attempt = run.attempt + 1, reason = "", step = "准备任务")
                .note("第 ${run.attempt + 1} 次执行")))
    }

    fun start(record: StudioTaskRecord): StudioTaskRecord = save(record, starting = true)

    private fun save(record: StudioTaskRecord, starting: Boolean, displayReply: String? = null): StudioTaskRecord = synchronized(lock) {
        val state = read()
        val previous = state.records.firstOrNull { it.sessionId == record.sessionId }
        val sameTurn = previous?.takeIf { it.changeId == record.changeId }
        if (previous != null && sameTurn == null) {
            check(previous.scope == record.scope && previous.status != StudioTaskStatus.RUNNING &&
                record.previousChangeId == previous.changeId) { "会话中的任务已变更" }
        }
        // An inspector can remain open while a newer turn completes and is evicted too.
        // Apply the same expected-parent check as for a hot session, at actual admission.
        val coldAlias = if (starting && previous == null) checkColdConversation(record, state) else null
        if (starting) {
            check(record.status == StudioTaskStatus.RUNNING) { "任务已结束" }
            check(if (record.restarted) sameTurn?.canRestart(record.scope) == true else sameTurn == null) { "任务已开始或无法恢复" }
        }
        if (sameTurn != null) {
            check(sameTurn.projects == record.projects) { "本任务的工程授权不能更换" }
            check(sameTurn.status == StudioTaskStatus.RUNNING || sameTurn.status == record.status) { "任务已结束" }
            check(sameTurn.scope == record.scope || sameTurn.scope.createdProject(record.scope, record.status)) { "会话授权已变更" }
        }
        val next = if (starting && record.restarted) checkNotNull(sameTurn).copy(restarted = true) else record
        val sideEffect = sameTurn?.sideEffect ?: next.sideEffect
        val saved = next.copy(
            run = next.run?.let { run ->
                // The same store lock serializes admission and writes the rank atomically with the turn.
                // Deliberate resume joins the tail. A checkpoint or read-only crash recovery keeps its slot.
                val admitted = next.phase == RunPhase.QUEUED && (sameTurn == null || sameTurn.run?.phase?.group == 1)
                val order = if (admitted) {
                    val last = state.records.asSequence().filter { it.status == StudioTaskStatus.RUNNING }
                        .mapNotNull { it.run?.queueOrder }.maxOrNull() ?: 0L
                    Math.addExact(last, 1L)
                } else sameTurn?.run?.queueOrder ?: run.queueOrder
                run.copy(phase = next.phase, queueOrder = order)
            },
            updatedAtMillis = System.currentTimeMillis(),
            gradleJobs = previous?.gradleJobs ?: next.gradleJobs.takeLast(MAX_GRADLE_JOB_REFS),
            sideEffect = sideEffect,
            receipts = if (sideEffect == null) next.receipts else emptyList(),
            restarted = next.restarted || sameTurn?.restarted == true,
            previousChangeId = null,
        )
        val moveToFront = sameTurn == null || starting
        val makeLatest = moveToFront && (record.status == StudioTaskStatus.RUNNING || state.latest()?.status != StudioTaskStatus.RUNNING)
        val updated = state.withRecord(saved, moveToFront, makeLatest).let {
            if (coldAlias == null) it else it.copy(names = it.names + (saved.sessionId to coldAlias))
        }
        if (sameTurn == null) {
            val kept = updated.records.mapTo(hashSetOf()) { it.changeId }
            state.records.filterNot { it.changeId in kept }.forEach(::archive)
        }
        val scopeSource = sameTurn?.takeIf { it.scope != saved.scope }
        if (scopeSource != null) {
            // Stage only private recovery metadata before the authoritative write.
            // No destination is visible until the completed, same-identity record commits.
            historyBestEffort { displayLedger.stageScopeMove(scopeSource, saved.scope, displayReply) }
        }
        // Never retry model work because optional display I/O failed.
        write(updated, state)
        historyBestEffort {
            // Bootstrap older history in its original scope before moving its partition.
            if (!displayLedger.migrated) {
                // On upgrade the IO restore will import both the archive and the newest
                // committed slots. A submission must not walk the archive on Main.
                if (archive.exists()) return@historyBestEffort
                displayLedger.importLegacy(displayOrder(state, state.records))
            }
            var recovered = recoverDisplayScope(saved.sessionId, updated)
            if (scopeSource != null) {
                if (recovered == null) {
                    // A temporary stage failure may have cleared now. The validated main write has committed.
                    displayLedger.stageScopeMove(scopeSource, saved.scope, displayReply)
                    recovered = recoverDisplayScope(saved.sessionId, updated)
                }
                check(recovered?.finished == true && recovered.changeId == saved.changeId && recovered.to == saved.scope) {
                    "显示会话迁移尚未完成"
                }
                return@historyBestEffort // Replay already saved the full display reply and terminal work.
            }
            if (sameTurn == null) previous?.let { displayLedger.repairTurn(it) }
            if (sameTurn == null || sameTurn.status != saved.status || displayReply != null)
                displayLedger.saveTurn(saved, displayReply)
            val previousWork = sameTurn?.publicWork.orEmpty()
            saved.publicWork.filter { it.outcome != null && it !in previousWork }.forEach { attempt ->
                // Normal dispatch has already persisted every row. This also covers
                // older fixture/import paths that finish with a typed bounded attempt.
                attempt.steps.sortedBy { it.id }.forEach { displayLedger.work(saved, attempt.number, it) }
                attempt.outcome?.let { displayLedger.finishAttempt(saved, attempt.number, it) }
            }
        }
        saved
    }

    fun recordGradleJob(scope: StudioTaskScope, sessionId: String, job: StudioGradleJobRef): StudioTaskRecord = synchronized(lock) {
        val state = read()
        val record = checkNotNull(state.scoped(scope, sessionId)) { "Gradle 任务的会话已变更" }
        check(record.status == StudioTaskStatus.RUNNING && record.changeId == job.changeId) { "Gradle 任务的会话已结束或变更" }
        val root = record.projects?.let { snapshot -> job.projectId?.let(snapshot::lookup) }
        val matches = if (record.projects == null) job.projectId == null && job.grantGeneration == null &&
            (scope.mode == TaskMode.NEW_PROJECT || scope.mode == TaskMode.PROJECT && scope.target == job.project)
            else root != null && job.belongsTo(root)
        check(job.jobId.isNotBlank() && job.project.isNotBlank() && matches) { "Gradle 任务的工程授权已变更" }
        val previous = record.gradleJobs.firstOrNull { it.jobId == job.jobId }
        check(previous == null || previous == job) { "Gradle 任务标识已被使用" }
        if (previous == job) return@synchronized record
        val (retained, evidence) = record.retainGradleJob(job)
        val saved = record.copy(
            gradleJobs = retained,
            run = evidence,
            sideEffect = record.sideEffect ?: "gradle_start_job",
            receipts = emptyList(),
            updatedAtMillis = System.currentTimeMillis(),
        )
        write(state.withRecord(saved, moveToFront = false, makeLatest = false), state)
        saved
    }

    private fun read(): Sessions {
        if (!file.isFile) return Sessions(null, emptyList())
        val json = Json.parseToJsonElement(file.readText()).jsonObject
        if ("version" !in json) {
            val legacyId = json.text("changeId") ?: UUID.nameUUIDFromBytes(json.toString().toByteArray(Charsets.UTF_8)).toString()
            val record = json.toRecord(legacyId, file.lastModified())
            return Sessions(record.sessionId, listOf(record))
        }
        check(json["version"] == JsonPrimitive(TASK_STORE_VERSION)) { "不支持的任务存储版本" }
        return Sessions(json.text("latestSessionId"), json.getValue("sessions").jsonArray.map { it.jsonObject.toRecord() },
            json["pinnedSessions"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty(),
            json["sessionNames"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty())
    }

    private fun write(state: Sessions, before: Sessions) {
        // Publish the exact outgoing owner before removing its hot slot. If either write
        // fails, the still-committed hot record takes precedence, so a later retry is safe.
        val retained = state.records.mapTo(hashSetOf()) { it.sessionId }
        for (old in before.records) if (old.sessionId !in retained) {
            val head = archiveHead(old.sessionId)
            val dir = requireNotNull(head.parentFile)
            check(dir.isDirectory || dir.mkdirs()) { "无法保存历史会话索引" }
            val next = File(dir, "${head.name}.tmp")
            FileOutputStream(next).use { out ->
                // Versioned only when an alias exists. Replacing an older head with a raw ID
                // also commits an explicit reset to the original title.
                val alias = before.names[old.sessionId]
                val value = if (alias == null) old.changeId else buildJsonObject {
                    put("version", 1); put("changeId", old.changeId); put("alias", alias)
                }.toString()
                out.write(value.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(next.toPath(), head.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }

        val json = buildJsonObject {
            put("version", TASK_STORE_VERSION)
            state.latestSessionId?.let { put("latestSessionId", it) }
            put("sessions", JsonArray(state.records.map { it.toJson() }))
            if (state.pins.isNotEmpty()) put("pinnedSessions", JsonArray(state.pins.map { JsonPrimitive(it) }))
            if (state.names.isNotEmpty()) put("sessionNames", buildJsonObject {
                state.names.forEach { (id, name) -> put(id, name) }
            })
        }
        val next = File(file.parentFile, file.name + ".new")
        try {
            FileOutputStream(next).use { output ->
                output.write(json.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(next.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(next.toPath())
        }
    }

    private data class Sessions(
        val latestSessionId: String?, val records: List<StudioTaskRecord>,
        val pins: Set<String> = emptySet(), val names: Map<String, String> = emptyMap(),
    ) {
        fun displayTitle(record: StudioTaskRecord) = names[record.sessionId] ?: record.sessionTitle

        fun summaries(scope: StudioTaskScope) = records.filter { it.scope == scope }.map {
            StudioTaskSummary(it.sessionId, displayTitle(it), it.status,
                it.updatedAtMillis, it.sessionId in pins, it.sessionTitle)
        }.sortedByDescending { it.pinned }

        fun latest() = records.firstOrNull { it.sessionId == latestSessionId }

        fun scoped(scope: StudioTaskScope, sessionId: String?): StudioTaskRecord? {
            val preferredId = sessionId ?: latestSessionId
            return records.firstOrNull { it.scope == scope && it.sessionId == preferredId }
                ?: if (sessionId == null) records.firstOrNull { it.scope == scope } else null
        }

        fun withRecord(record: StudioTaskRecord, moveToFront: Boolean, makeLatest: Boolean): Sessions {
            val latest = if (makeLatest || latestSessionId == null) record.sessionId else latestSessionId
            val updated = if (moveToFront) listOf(record) + records.filterNot { it.sessionId == record.sessionId }
                else records.map { if (it.sessionId == record.sessionId) record else it }
            // Evict only when a turn is added: selecting a conversation must never drop an
            // unpinned record before save() has an opportunity to archive it.
            if (records.any { it.changeId == record.changeId }) return copy(latestSessionId = latest, records = updated)
            var ordinary = 0
            val kept = updated.filter { item ->
                item.sessionId in pins || ++ordinary <= MAX_SESSIONS ||
                    item.status == StudioTaskStatus.RUNNING || item.sessionId == latest
            }
            val ids = kept.mapTo(hashSetOf()) { it.sessionId }
            return Sessions(latest, kept, pins.intersect(ids), names.filterKeys { it in ids })
        }
    }

    private companion object {
        val lock = Any()
        val migrationLock = Any()
    }
}

internal class StudioTaskExecution(private val store: StudioTaskStore, initial: StudioTaskRecord,
    private val publish: (StudioTaskRecord) -> Unit = {},
) {
    private val current = MutableStateFlow(initial)
    val records = current.asStateFlow()
    val record: StudioTaskRecord get() = current.value
    private var started = initial.run != null && initial.updatedAtMillis != 0L

    @Synchronized fun checkpoint(transform: (StudioRun) -> StudioRun) = checkpointWithPublicWork(null, transform)

    @Synchronized fun checkpointWithPublicWork(work: StudioPublicWorkAttempt?, transform: (StudioRun) -> StudioRun) =
        update { it.copy(run = transform(requireNotNull(it.run))).rememberPublicWork(work) }

    @Synchronized fun reserveHostedSearch(
        attempt: Int, refresh: (StudioTaskRecord, StudioTaskRecord) -> Unit,
    ): StudioHostedUsageRecorder? {
        if (!started || record.status != StudioTaskStatus.RUNNING || record.phase != RunPhase.ACTIVE ||
            record.run?.attempt != attempt) return null
        val receipt = store.reserveHostedSearch(record) ?: return null
        current.value = receipt.reserved
        publish(record)
        return { usage ->
            synchronized(this) {
                val before = record
                receipt.record(usage)?.let { saved ->
                    if (before.sameHostedAttempt(saved)) {
                        current.value = saved
                        refresh(before, saved)
                    }
                }
            }
        }
    }

    @Synchronized fun recordPublicWork(work: StudioPublicWorkAttempt) = update { it.rememberPublicWork(work) }

    @Synchronized fun requestTestsOnly(changeId: String, attempt: Int): StudioTestScopeResult {
        val current = record
        val run = current.run ?: return StudioTestScopeResult.NOT_RUNNING
        if (!started || current.changeId != changeId || run.attempt != attempt || !current.canRequestTestsOnly)
            return StudioTestScopeResult.NOT_RUNNING
        if (run.testsOnly) return StudioTestScopeResult.ALREADY_APPLIED
        val crossTests = current.projects?.let { listOf(it.primary) + it.secondary }.orEmpty()
            .flatMap { root -> listOf("tests", "testAttempt", "checkedGradle").map { crossProjectFact(root.id, it) to null } }.toTypedArray()
        update {
            it.copy(
                agentProgress = it.agentProgress.copy(
                    goal = "只跑测试，不安装",
                    todos = emptyList(),
                    plan = it.agentProgress.plan?.takeUnless { plan -> plan.changeId == changeId },
                    question = it.agentProgress.question?.takeUnless { question -> question.changeId == changeId && question.answer == null },
                ),
                run = run.copy(testsOnly = true, projectInstallStarted = run.projectInstallStarted || run.fact("installed") != null)
                    .withFacts("block" to null, "asked" to null, "awaitRetest" to null,
                        "tests" to null, "liveTestReceipt" to null, "liveTestAttempt" to null, "liveTestFromBuild" to null)
                    .withFacts(*crossTests).note(TEST_ONLY_SCOPE_NOTICE),
            )
        }
        return StudioTestScopeResult.APPLIED
    }

    @Synchronized fun enforceLiveToolScope(name: String, @Suppress("UNUSED_PARAMETER") args: JsonObject) {
        val run = record.run ?: return
        if (run.testsOnly && !allowedInTestScope(name)) throw StudioTaskScopeChanged()
    }

    /** Only the short, already staged publication competes with cancel; APK/source copying never holds this lock. */
    @Synchronized fun publishSignedBuild(publish: () -> Unit) {
        ensureRunning()
        if (record.phase != RunPhase.ACTIVE || record.run?.releaseBuild != true)
            throw CancellationException("签名构建已暂停或结束，未发布 APK")
        publish()
    }

    /** Called on the main thread synchronously immediately before launching the APK install activity. */
    @Synchronized fun admitProjectInstall() {
        ensureRunning()
        checkpoint {
            if (it.testsOnly) throw StudioTaskScopeChanged()
            it.copy(projectInstallStarted = true)
        }
    }

    @Synchronized fun claim(): Boolean {
        if (record.phase != RunPhase.QUEUED || !started) return false
        current.value = store.claim(record) ?: return false
        publish(record)
        return true
    }

    @Synchronized fun start() {
        if (record.status != StudioTaskStatus.RUNNING) throw CancellationException("任务已结束")
        current.value = store.start(record)
        started = true
        publish(record)
    }

    @Synchronized fun beforeTool(name: String) {
        ensureRunning()
        val plan = record.agentProgress.plan
        if (record.run?.testsOnly != true && plan?.changeId == record.changeId && plan.review != StudioAgentPlanReview.APPROVED) {
            throw ToolApprovalDenied("当前计划尚未获准执行")
        }
        if (name !in recoveryReadTools && name !in localInteractionTools && name !in studioOrchestrationTools) update { current ->
            if (current.sideEffect != null) current else current.copy(sideEffect = name, receipts = emptyList())
        }
    }

    fun toolResult(name: String, arguments: JsonObject, result: JsonObject) {
        if (name !in recoveryReadTools || result["success"] != JsonPrimitive(true)) return
        val resultItems = result["contentItems"] as? JsonArray ?: return
        val output = (resultItems.singleOrNull() as? JsonObject)?.text("text") ?: return
        update { current ->
            if (current.sideEffect != null) return@update current
            val receipt = buildJsonObject {
                put("name", name)
                put("arguments", arguments)
                put("output", redactTaskText(output))
            }
            val retained = (current.receipts + receipt).takeLast(6).boundedSuffix(MAX_RECEIPT_BYTES) { it.wireSize() }
            current.copy(receipts = retained)
        }
    }

    fun complete(reply: String, scope: StudioTaskScope, testsOnly: Boolean? = null,
        outcome: String? = null, elapsed: Long? = null, work: StudioPublicWorkAttempt? = null) = update(displayReply = reply) {
        if (testsOnly != null && it.run?.testsOnly != testsOnly)
            throw TaskHold(RunPhase.REVIEW, "已更改为只跑测试，请继续当前任务；不会重新执行已完成的操作。")
        val final = if (outcome != null && elapsed != null) it.copy(
            run = it.run?.copy(elapsed = elapsed, step = outcome, reason = outcome),
        ) else it
        final.complete(reply, scope).rememberPublicWork(work)
    }

    @Synchronized fun finish(
        status: StudioTaskStatus,
        reason: String? = null,
        work: StudioPublicWorkAttempt? = null,
    ) {
        val note = reason?.let { redactTaskText(it).take(280).trimEnd(Char::isHighSurrogate) }
        if (!started && status == StudioTaskStatus.CANCELLED && record.status == StudioTaskStatus.RUNNING) {
            current.value = record.copy(status = status, receipts = emptyList(), endNote = note)
        } else {
            update { it.copy(status = status, receipts = emptyList(), endNote = note).rememberPublicWork(work) }
        }
    }

    @Synchronized @JvmOverloads fun recordGradleJob(
        jobId: String, project: String, root: StudioProjectRoot? = null, operation: String? = null,
    ) {
        ensureRunning()
        current.value = store.recordGradleJob(record.scope, record.sessionId,
            StudioGradleJobRef(jobId, project, record.changeId, root?.id, root?.grantGeneration, operation))
        publish(record)
    }

    @Synchronized fun updateAgentProgress(transform: (StudioAgentTaskProgress) -> StudioAgentTaskProgress) {
        ensureRunning()
        if (record.run?.testsOnly == true) throw StudioTaskScopeChanged()
        update { it.copy(agentProgress = transform(it.agentProgress)) }
    }

    @Synchronized fun recordDelivery(value: JsonObject) {
        ensureRunning()
        require(value.wireSize() <= MAX_DELIVERY_BYTES) { "交付记录超过 8 KiB 上限" }
        update { it.copy(delivery = value) }
    }

    /** Keep the archive and job history, but do not present them as evidence for edited sources. */
    @Synchronized fun invalidateSourceEvidence(confirmed: Boolean = true) = update { task ->
        val lastJob = task.gradleJobs.lastOrNull { it.changeId == task.changeId }
        val run = requireNotNull(task.run)
        // An uncertain write invalidates evidence but cannot authorize a duplicate launch.
        val retest = if (confirmed) task.gradleJobs.lastOrNull()?.jobId else run.fact("lastJobBeforeConfirmedEdit")
        task.copy(
            delivery = task.delivery.takeUnless { task.deliveryChangeId == task.changeId },
            run = run.withFacts(
                "version" to null, "apk" to null, "tests" to null, "files" to null,
                "installed" to null, "installReceipt" to null, "launched" to null,
                "verified" to null, "visual" to null, "uiReceipt" to null,
                "liveTestReceipt" to null,
                "liveTestAttempt" to null,
                "liveTestFromBuild" to null,
                "lastJobBeforeEdit" to lastJob?.jobId, "lastJobBeforeConfirmedEdit" to retest,
                gradleHistoryGapKey(null) to run.fact(gradleHistoryGapKey(null)).takeUnless { confirmed },
            ),
        )
    }

    @Synchronized fun saveConversationSummary(previous: StudioConversationMemory, consumed: Int, summary: String) {
        ensureRunning()
        check(record.memory == previous) { "待整理的会话内容已变更" }
        update { it.copy(memory = previous.compacted(consumed, summary)) }
    }

    private fun ensureRunning() {
        if (!started || record.status != StudioTaskStatus.RUNNING) throw CancellationException("任务已结束")
    }

    @Synchronized private fun update(displayReply: String? = null, transform: (StudioTaskRecord) -> StudioTaskRecord) {
        val previous = record
        if (!started || previous.status != StudioTaskStatus.RUNNING) return
        val next = transform(previous)
        if (next != previous) {
            current.value = if (displayReply == null) store.save(next) else store.saveDisplayedCompletion(next, displayReply)
            publish(record)
        }
    }
}

private fun StudioTaskRecord.rememberPublicWork(work: StudioPublicWorkAttempt?): StudioTaskRecord {
    if (work == null || run?.kind != RunKind.MODEL || run.attempt != work.number) return this
    val next = publicWork.retainingWorkAttempt(work)
    return if (next == publicWork) this else copy(publicWork = next)
}

private fun StudioTaskScope.createdProject(next: StudioTaskScope, status: StudioTaskStatus) =
    mode == TaskMode.NEW_PROJECT && next.mode == TaskMode.PROJECT && next.target != null &&
        endpoint == next.endpoint && model == next.model && planProfile == next.planProfile &&
        status == StudioTaskStatus.COMPLETED

private fun StudioTaskRecord.toJson() = buildJsonObject {
    put("mode", scope.mode.name)
    scope.target?.let { put("target", it) }
    put("endpoint", scope.endpoint)
    scope.planProfile?.let { put("planProfile", it) }
    put("model", scope.model)
    put("sessionId", sessionId)
    put("sessionTitle", sessionTitle)
    put("updatedAtMillis", updatedAtMillis)
    put("task", task)
    put("changeId", changeId)
    put("status", status.name)
    run?.let { put("run", it.json()) }
    projects?.let { put("projects", it.toJson()) }
    endNote?.let { put("endNote", it) }
    put("restarted", restarted)
    sideEffect?.let { put("sideEffect", it) }
    put("history", JsonArray(history))
    put("receipts", JsonArray(receipts))
    if (!agentProgress.isEmpty) put("agentProgress", agentProgress.toJson())
    if (publicWork.isNotEmpty()) put("publicWork", publicWork.publicWorkJson())
    delivery?.let { put("delivery", it) }
    if (memory != StudioConversationMemory()) put("conversationMemory", memory.toJson())
    if (hasTurnAttachments) put("hasTurnAttachments", true)
    if (gradleJobs.isNotEmpty()) put("gradleRetention", 1)
    if (gradleJobs.isNotEmpty()) put("gradleJobs", JsonArray(gradleJobs.map { job ->
        buildJsonObject {
            put("jobId", job.jobId)
            put("project", job.project)
            put("changeId", job.changeId)
            job.projectId?.let { put("projectId", it) }
            job.grantGeneration?.let { put("grantGeneration", it) }
            job.operation?.let { put("operation", it) }
        }
    }))
}

private fun JsonObject.toRecord(legacyId: String? = null, lastModified: Long = 0L) = StudioTaskRecord(
    scope = StudioTaskScope(TaskMode.valueOf(requiredText("mode")).conversationMode, text("target"),
        requiredText("endpoint"), requiredText("model"), text("planProfile")),
    task = requiredText("task"),
    status = StudioTaskStatus.valueOf(requiredText("status")),
    endNote = text("endNote"),
    run = get("run")?.jsonObject?.let(StudioRun::read),
    projects = get("projects")?.let { requireNotNull(StudioTaskProjects.fromJson(it.jsonObject)) { "冻结工程清单无效" } },
    restarted = getValue("restarted").jsonPrimitive.boolean,
    sideEffect = text("sideEffect"),
    history = getValue("history").jsonArray.map { it.jsonObject },
    receipts = getValue("receipts").jsonArray.map { it.jsonObject },
    changeId = text("changeId") ?: checkNotNull(legacyId),
    sessionId = text("sessionId") ?: checkNotNull(legacyId),
    updatedAtMillis = get("updatedAtMillis")?.jsonPrimitive?.long ?: lastModified,
    gradleJobs = get("gradleJobs")?.jsonArray.orEmpty().map { item ->
        val job = item.jsonObject
        StudioGradleJobRef(job.requiredText("jobId"), job.requiredText("project"), job.requiredText("changeId"),
            job.text("projectId"), job.text("grantGeneration"), job.text("operation")?.takeIf { it in setOf("list", "test", "task") })
    },
    // Older titles may contain controls or trailing spaces. The current task may be a later turn.
    sessionTitle = taskTitle(text("sessionTitle") ?: requiredText("task")),
    agentProgress = get("agentProgress")?.jsonObject?.toStudioAgentTaskProgress() ?: StudioAgentTaskProgress(),
    delivery = get("delivery")?.jsonObject,
    memory = StudioConversationMemory.fromJson(get("conversationMemory") as? JsonObject),
    hasTurnAttachments = get("hasTurnAttachments")?.jsonPrimitive?.boolean ?: false,
    publicWork = get("publicWork").readPublicWork(),
).let { if (get("gradleRetention") == JsonPrimitive(1)) it else it.markLegacyGradleRetention() }

internal val recoveryReadTools = setOf("read_source", "read_file", "read_project_lines", "list_files", "list_project_files",
    "search_project", "list_skills", "read_skill", "git_status", "git_diff", "git_log",
    "gradle_list_jobs", "gradle_job_status", "gradle_job_log",
    STUDIO_READ_TASK_PROGRESS)
// Temporary attachment reads neither mutate the project nor persist content in recovery receipts.
internal val localInteractionTools = setOf("plan_development", STUDIO_UPDATE_TASK_PROGRESS, STUDIO_ASK_USER_QUESTION,
    STUDIO_REQUEST_PLAN_REVIEW, LIST_ATTACHMENT_ENTRIES, READ_ATTACHMENT_TEXT)

private val credentialText = Regex("(?i)Bearer [^\\s]+|sk-[A-Za-z0-9_-]+")
internal fun redactTaskText(text: String, exactKey: String = ""): String {
    val scrubbed = if (exactKey.isEmpty()) text else text.replace(exactKey, "[credential]")
    return scrubbed.replace(credentialText, "[credential]")
}

private val titleControls = Regex("\\p{Cc}")
private fun taskTitle(task: String): String {
    // Stored and reused when restoring a title after a language change; do not persist UI copy.
    val first = task.lineSequence().map { line -> line.trim { it.isWhitespace() || it.isISOControl() } }
        .firstOrNull { it.isNotEmpty() } ?: return "…"
    // Replacing a control can change token boundaries, so redact on both sides of that change.
    val safe = redactTaskText(first)
    val title = if (safe.any(Char::isISOControl)) redactTaskText(safe.replace(titleControls, " ")) else safe
    if (title.codePointCount(0, title.length) <= MAX_TITLE_CODE_POINTS) return title
    return title.substring(0, title.offsetByCodePoints(0, MAX_TITLE_CODE_POINTS)).trimEnd()
}

private fun conversationMessage(role: String, text: String) = buildJsonObject {
    put("type", "message")
    put("role", role)
    put("content", buildJsonArray {
        add(buildJsonObject {
            put("type", if (role == "assistant") "output_text" else "input_text")
            put("text", redactTaskText(text))
        })
    })
}

private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.requiredText(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.messageText() = get("content")?.jsonArray?.singleOrNull()?.jsonObject?.text("text")
private fun JsonElement.wireSize() = toString().toByteArray(Charsets.UTF_8).size

private fun <T> List<T>.boundedSuffix(maxBytes: Int, bytes: (T) -> Int): List<T> {
    var remaining = maxBytes
    return asReversed().takeWhile {
        remaining -= bytes(it)
        remaining >= 0
    }.asReversed()
}
