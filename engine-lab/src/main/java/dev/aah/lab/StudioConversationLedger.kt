package dev.aah.lab

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal data class StudioConversationTurn(
    val changeId: String,
    val task: String,
    val reply: String?,
    val status: StudioTaskStatus,
    val hasWork: Boolean,
)

internal data class StudioConversationPage(
    val turns: List<StudioConversationTurn>,
    val before: String?,
    val incomplete: Boolean = false,
    // The older rows are usable, but a missing indexed head can hide newer turns.
    val usedOlderHead: Boolean = false,
)
internal data class StudioPublicWorkCursor(val attempt: Int, val rowId: Long?)
internal data class StudioDeviceWorkHead(val attempt: Int, val step: StudioPublicWorkStep?)
internal data class StudioPublicWorkPage(
    val attempts: List<StudioPublicWorkAttempt>,
    val before: StudioPublicWorkCursor?,
    val deviceHead: StudioDeviceWorkHead? = null,
)

internal data class StudioDisplayScopeMove(
    val sessionId: String,
    val changeId: String,
    val from: StudioTaskScope,
    val to: StudioTaskScope,
    val reply: String?,
    val finished: Boolean = false,
) {
    fun permits(scope: StudioTaskScope): Boolean = if (finished) scope != from else scope != to
}

/**
 * App-private display history. Access is serialized by StudioTaskStore. Independent of
 * model history/compaction; no provider response envelopes, raw tool data, or live drafts.
 * Normal pages follow preceding links directly. If an index is missing it can be rebuilt
 * from committed data in the same partition. Replay pending transactions before using an index.
 */
internal class StudioConversationLedger(private val root: File) {
    val migrated: Boolean get() = File(root, "legacy-v1.json").isFile

    fun finishMigration() = File(root, "legacy-v1.json").writeLedger(buildJsonObject { put("complete", true) })

    // Withdrawn/uncommitted plans cannot publish a reply or create a destination partition.
    // The task store checks the authoritative, committed owner before calling finishScopeMove.
    fun stageScopeMove(record: StudioTaskRecord, destination: StudioTaskScope, reply: String?) {
        val move = StudioDisplayScopeMove(record.sessionId, record.changeId, record.scope, destination,
            reply?.let { redactTaskText(it) })
        saveScopeMove(move)
    }

    // Presence can identify a formerly stored session, but this display-only data
    // is never sufficient to supply a task or authorize a continuation.
    fun hasConversationEvidence(scope: StudioTaskScope, sessionId: String): Boolean =
        session(scope, sessionId).exists() || scopeMoveFile(sessionId).exists()

    fun scopeMove(sessionId: String): StudioDisplayScopeMove? {
        val item = scopeMoveFile(sessionId).readLedger() ?: return null
        val sameSession = item.ledgerText("sessionId")?.takeIf { it == sessionId } ?: error("无效的显示会话迁移")
        val changeId = item.ledgerText("changeId") ?: error("无效的显示会话迁移")
        val from = (item["from"] as? JsonObject)?.readScope() ?: error("无效的显示会话迁移")
        val to = (item["to"] as? JsonObject)?.readScope() ?: error("无效的显示会话迁移")
        return StudioDisplayScopeMove(sameSession, changeId, from, to, item.ledgerText("reply"),
            item["finished"] == JsonPrimitive(true))
    }

    fun finishScopeMove(move: StudioDisplayScopeMove, committed: StudioTaskRecord): StudioDisplayScopeMove {
        check(!move.finished && committed.sessionId == move.sessionId && committed.changeId == move.changeId &&
            committed.status == StudioTaskStatus.COMPLETED && committed.scope == move.to) { "无效的显示会话迁移" }
        moveScope(move.from, move.to, move.sessionId)
        // Also repair an interruption after the atomic directory move but before the final reply/work.
        saveTurn(committed, move.reply)
        for (attempt in committed.publicWork.sortedBy { it.number }) {
            attempt.steps.sortedBy { it.id }.forEach { work(committed, attempt.number, it) }
            attempt.outcome?.let { finishAttempt(committed, attempt.number, it) }
        }
        return move.copy(reply = null, finished = true).also(::saveScopeMove)
    }

    private fun scopeMoveFile(sessionId: String): File =
        File(File(root, "scope-moves"), "${studioDigest(sessionId)}.json")

    private fun saveScopeMove(move: StudioDisplayScopeMove) = scopeMoveFile(move.sessionId).writeLedger(buildJsonObject {
        put("sessionId", move.sessionId)
        put("changeId", move.changeId)
        put("from", move.from.ledgerScope())
        put("to", move.to.ledgerScope())
        move.reply?.let { put("reply", it) }
        if (move.finished) put("finished", true)
    })

    private fun moveScope(from: StudioTaskScope, to: StudioTaskScope, sessionId: String) {
        if (from == to) return
        val old = session(from, sessionId)
        if (!old.isDirectory) return
        val destination = session(to, sessionId)
        check(!destination.exists()) { "显示历史的目标会话已存在" }
        destination.parentFile.requireLedgerDirectory()
        Files.move(old.toPath(), destination.toPath(), ATOMIC_MOVE)
    }

    fun saveTurn(record: StudioTaskRecord, completedReply: String? = null) {
        if (record.run?.kind != null && record.run.kind != RunKind.MODEL) return
        val session = session(record.scope, record.sessionId)
        val latest = turnHead(session)
        val file = turn(session, record.changeId)
        val existing = file.readLedger()
        val previous = if (existing != null) existing.ledgerText("previous") else latest
        val reply = if (record.status == StudioTaskStatus.COMPLETED) {
            (completedReply ?: existing?.ledgerText("reply") ?: record.legacyDisplayReply())?.let { redactTaskText(it) }
        } else null
        val writes = linkedMapOf(file to buildJsonObject {
            put("changeId", record.changeId)
            put("task", redactTaskText(record.task))
            reply?.let { put("reply", it) }
            put("status", record.status.name)
            previous?.takeIf { it != record.changeId }?.let { put("previous", it) }
        })
        // A pre-journal writer could have persisted the direct successor before the head.
        if (existing == null || (latest != record.changeId && previous == latest)) {
            writes[File(session, "head.json")] = turnIndex(record.changeId)
        }
        session.commitLedger(writes)
    }

    fun repairTurn(record: StudioTaskRecord) {
        val session = session(record.scope, record.sessionId)
        val latest = turnHead(session)
        val item = turn(session, record.changeId).readLedger()
        if (item == null || item.ledgerText("status") != record.status.name ||
            (latest != record.changeId && item.ledgerText("previous") == latest)
        ) saveTurn(record)
    }

    fun work(record: StudioTaskRecord, attempt: Int, step: StudioPublicWorkStep) {
        if (attempt <= 0 || step.id <= 0) return
        val directory = workDirectory(session(record.scope, record.sessionId), record.changeId)
        val latestAttempt = workHead(directory)
        val former = readAttempt(directory, attempt)
        val lastRow = former?.positiveLong("row") ?: 0L
        val row = workRow(directory, attempt, step.id)
        val existing = row.readLedger()
        if (existing != null && existing.ledgerText("state") !in mutableWorkStates && step.id <= lastRow) return

        // Appends and updates are constant. A missing older row can arrive after
        // its successors; locate its closest neighbors once on that rare path.
        val neighbors = if (existing == null && step.id < lastRow) storedRowIds(directory, attempt) else emptyList()
        val predecessor = when {
            step.id > lastRow -> lastRow.takeIf { it > 0 }
            existing != null -> existing.positiveLong("previous")
            else -> neighbors.lastOrNull { it < step.id }
        }
        val successor = neighbors.firstOrNull { it > step.id }
        val nextState = step.state.takeUnless { it.pending } ?: StudioPublicWorkState.UNCONFIRMED
        val junit = step.junit?.takeIf { step.kind.acceptsJUnitCounts && it.matches(nextState) }
        val body = if (existing != null && existing.ledgerText("state") !in mutableWorkStates) existing
        else buildJsonObject {
            put("id", step.id)
            put("kind", step.kind.name)
            put("state", nextState.name)
            step.projectCode.validWorkProjectCode()?.let { put("projectCode", it) }
            junit?.let { put("tests", it.tests); put("failures", it.failures) }
        }
        val writes = linkedMapOf(row to body.relink(predecessor))
        if (successor != null) {
            val nextFile = workRow(directory, attempt, successor)
            nextFile.readLedger()?.let { writes[nextFile] = it.relink(step.id) }
        }
        val oldDevice = former?.positiveLong("deviceRow")
        val deviceRow = if (step.kind.isDeviceAction) maxOf(oldDevice ?: 0L, step.id) else oldDevice
        if (former == null || step.id > lastRow || deviceRow != oldDevice) {
            writeAttemptIndex(writes, directory, attempt, maxOf(step.id, lastRow), former, latestAttempt,
                deviceRow = deviceRow)
        }
        directory.commitLedger(writes, sync = false)
    }

    fun finishAttempt(record: StudioTaskRecord, attempt: Int, outcome: StudioPublicWorkState) {
        if (attempt <= 0 || !outcome.isAttemptOutcome) return
        val directory = workDirectory(session(record.scope, record.sessionId), record.changeId)
        val latestAttempt = workHead(directory)
        val former = readAttempt(directory, attempt)
        val writes = linkedMapOf<File, JsonObject>()
        writeAttemptIndex(writes, directory, attempt, former?.positiveLong("row"), former, latestAttempt, outcome.name)
        directory.commitLedger(writes)
    }

    fun hasWork(record: StudioTaskRecord): Boolean =
        workHead(workDirectory(session(record.scope, record.sessionId), record.changeId)) != null

    fun conversationReply(scope: StudioTaskScope, sessionId: String, changeId: String): String? {
        val session = session(scope, sessionId)
        session.replayLedger()
        val item = turn(session, changeId).readLedger() ?: return null
        return item.ledgerText("reply")?.takeIf {
            item.ledgerText("changeId") == changeId && item.ledgerText("status") == StudioTaskStatus.COMPLETED.name
        }
    }

    fun conversationPage(
        scope: StudioTaskScope,
        sessionId: String,
        excludeChangeId: String?,
        before: String?,
        limit: Int,
        preserveSearchHead: Boolean = false,
    ): StudioConversationPage {
        val session = session(scope, sessionId)
        val count = limit.coerceIn(1, 32)
        // An explicit continuation already supplies its starting turn; it needs no fallback scan.
        val policy = if (preserveSearchHead || before != null) TurnHeadPolicy.INDEXED else TurnHeadPolicy.READABLE
        val head = selectTurnHead(session, policy)
        // A known selected turn anchors the chronicle to what happened before it.
        // Its absent previous link means first turn, not "fall back to the latest".
        val anchor = if (before == null) excludeChangeId?.let { turn(session, it).readLedger() } else null
        val anchorPrevious = anchor?.ledgerText("previous")
        if (anchor != null) {
            // The selected turn is excluded: only its identity and link are needed to page older rows.
            // With no link, verify the whole turn before treating it as the start of history.
            val brokenAnchor = when {
                anchor.ledgerText("changeId") != excludeChangeId -> true
                anchorPrevious != null -> false
                "previous" in anchor -> true
                else -> anchor.displayTurn(excludeChangeId) { false } == null
            }
            if (brokenAnchor) return StudioConversationPage(emptyList(), before = null, incomplete = true)
        }
        var id = when {
            before != null -> before
            anchor != null -> anchorPrevious
            else -> head.id
        }
        val turns = ArrayList<StudioConversationTurn>(count)
        val seen = hashSetOf<String>()
        // 'before' is an inclusive continuation (the first item the last page did not return).
        while (id != null && turns.size < count && seen.add(id)) {
            val changeId = id
            val item = turn(session, changeId).readLedger() ?: break
            val previous = item.ledgerText("previous")
            if ("previous" in item && previous == null) break
            val row = item.displayTurn(changeId) {
                changeId != excludeChangeId && workHead(workDirectory(session, changeId)) != null
            } ?: break
            if (changeId != excludeChangeId) turns += row
            id = previous
        }
        // Browsing can show the readable suffix. Export must distinguish a broken link from the first turn.
        val usedOlderHead = excludeChangeId != null && anchor == null && before == null && head.missingIndexed
        // A valid index with no readable fallback is not evidence of an empty conversation.
        val incomplete = (id != null && (id in seen || turns.size < count)) || (usedOlderHead && head.id == null)
        return StudioConversationPage(turns.asReversed(), if (incomplete) null else id, incomplete, usedOlderHead)
    }

    private inline fun JsonObject.displayTurn(expectedId: String?, hasWork: () -> Boolean): StudioConversationTurn? {
        val id = ledgerText("changeId")?.takeIf { it == expectedId } ?: return null
        val status = ledgerText("status")?.let { safeEnum<StudioTaskStatus>(it) } ?: return null
        val task = ledgerText("task") ?: return null
        val reply = ledgerText("reply")
        if ("reply" in this && reply == null) return null
        return StudioConversationTurn(id, task, reply, status, hasWork())
    }

    fun publicWorkPage(
        scope: StudioTaskScope,
        sessionId: String,
        changeId: String,
        before: StudioPublicWorkCursor?,
        limit: Int,
    ): StudioPublicWorkPage {
        val directory = workDirectory(session(scope, sessionId), changeId)
        val latest = workHead(directory)
        var attempt = before?.attempt ?: latest
        var rowCursor = before?.rowId
        val attempts = ArrayList<StudioPublicWorkAttempt>()
        var remaining = limit.coerceIn(1, 64)
        val seenAttempts = hashSetOf<Int>()
        var deviceRow: Long? = null
        fun page(next: StudioPublicWorkCursor?): StudioPublicWorkPage {
            val visible = attempts.asReversed()
            val device = if (before == null && latest != null) {
                // At most one extra row read, using only a row ID committed with the row.
                // This optional read is not part of the requested page's linked rows. A bad
                // off-page receipt cannot make an otherwise readable page/cursor unavailable.
                val indexed = deviceRow?.let { id ->
                    try {
                        workRow(directory, latest, id).readLedger()?.step()
                    } catch (_: SerializationException) {
                        null
                    } catch (_: IOException) {
                        null
                    }
                }?.takeIf { it.id == deviceRow && it.kind.isDeviceAction }
                val onPage = visible.firstOrNull { it.number == latest }?.steps?.lastOrNull { it.kind.isDeviceAction }
                StudioDeviceWorkHead(latest, listOfNotNull(indexed, onPage).maxByOrNull { it.id })
            } else null
            return StudioPublicWorkPage(visible, next, device)
        }
        while (attempt != null && remaining > 0 && attempt > 0 && seenAttempts.add(attempt)) {
            val currentAttempt = attempt
            val meta = readAttempt(directory, currentAttempt) ?: break
            if (before == null && latest == currentAttempt) {
                deviceRow = meta.positiveLong("deviceRow")?.takeIf { it <= (meta.positiveLong("row") ?: 0L) }
            }
            val outcome = meta.ledgerText("outcome")?.let { safeEnum<StudioPublicWorkState>(it) }
                ?.takeIf { it.isAttemptOutcome }
            var rowId = rowCursor ?: meta.positiveLong("row")
            val steps = ArrayList<StudioPublicWorkStep>()
            while (rowId != null && remaining > 0) {
                val currentRow = rowId
                val saved = workRow(directory, currentAttempt, currentRow).readLedger()
                if (saved == null) {
                    // Unexpected missing data: continue at a real older row, not a synthetic receipt.
                    rowId = storedRowIds(directory, currentAttempt).lastOrNull { it < currentRow }
                    continue
                }
                saved.step()?.takeIf { it.id == currentRow }?.let(steps::add) ?: break
                remaining--
                rowId = saved.positiveLong("previous")?.takeIf { it < currentRow }
            }
            if (steps.isNotEmpty() || outcome != null) attempts += StudioPublicWorkAttempt(currentAttempt, steps.asReversed(), outcome)
            if (remaining == 0 && rowId != null)
                return page(StudioPublicWorkCursor(currentAttempt, rowId))
            if (steps.isEmpty()) remaining--
            val previous = meta.positiveInt("previous")?.takeIf { it < currentAttempt }
            attempt = previous
            rowCursor = null
        }
        return page(attempt?.takeIf { remaining == 0 && it !in seenAttempts }?.let { StudioPublicWorkCursor(it, null) })
    }

    /** The pre-ledger store retains some authentic safe rows and complete user/assistant pairs. */
    fun importLegacy(records: List<StudioTaskRecord>) {
        if (migrated) return
        records.forEach(::importLegacyTurn)
        finishMigration()
    }

    fun importLegacyTurn(record: StudioTaskRecord) {
        saveTurn(record)
        for (attempt in record.publicWork.sortedBy { it.number }) {
            for (step in attempt.steps.sortedBy { it.id }) work(record, attempt.number, step)
            attempt.outcome?.let { finishAttempt(record, attempt.number, it) }
        }
    }

    // How to use a current-format index whose turn is temporarily missing.
    private enum class TurnHeadPolicy { REPAIR, INDEXED, READABLE }

    private data class TurnHead(val id: String?, val missingIndexed: Boolean = false)

    private fun turnHead(directory: File): String? = selectTurnHead(directory, TurnHeadPolicy.REPAIR).id

    private fun selectTurnHead(directory: File, policy: TurnHeadPolicy): TurnHead {
        directory.replayLedger()
        val head = File(directory, "head.json")
        val indexedId = head.readLedger()?.takeIf { it.positiveInt("links") == LEDGER_LINK_VERSION }?.ledgerText("changeId")
        if (indexedId != null && (policy == TurnHeadPolicy.INDEXED || turn(directory, indexedId).isFile)) {
            return TurnHead(indexedId)
        }
        val candidates = directory.listFiles().orEmpty().filter { it.isFile && turnName.matches(it.name) }.mapNotNull { file ->
            val body = file.readLedger() ?: return@mapNotNull null
            val id = body.ledgerText("changeId")?.takeIf { turn(directory, it).name == file.name } ?: return@mapNotNull null
            Triple(id, body.ledgerText("previous"), file.lastModified())
        }
        val precedents = candidates.mapNotNullTo(hashSetOf()) { it.second }
        val latest = candidates.filterNot { it.first in precedents }
            .maxWithOrNull(compareBy({ it.third }, { it.first }))?.first
        // A readable older turn is a temporary display fallback, not a replacement for the indexed
        // turn. Keep the pointer for retry; missing/legacy indexes and writer repairs still persist.
        if (latest != null && (indexedId == null || policy == TurnHeadPolicy.REPAIR)) head.writeLedger(turnIndex(latest))
        return TurnHead(latest, missingIndexed = indexedId != null && policy == TurnHeadPolicy.READABLE)
    }

    private fun workHead(directory: File): Int? {
        directory.replayLedger()
        val head = File(directory, "head.json")
        val indexed = head.readLedger()
        indexed?.takeIf { it.positiveInt("links") == LEDGER_LINK_VERSION }?.positiveInt("attempt")
            ?.takeIf { attemptMeta(directory, it).isFile }?.let { return it }
        var previous: Int? = null
        for (number in storedAttemptIds(directory)) {
            val meta = readAttempt(directory, number) ?: continue
            val previousAttempt = previous
            attemptMeta(directory, number).writeLedger(attemptIndex(meta.positiveLong("row"),
                meta.ledgerText("outcome"), previousAttempt, meta.positiveLong("deviceRow")), sync = false)
            previous = number
        }
        val latest = previous ?: return null
        head.writeLedger(workIndex(latest))
        return latest
    }

    private fun readAttempt(directory: File, number: Int): JsonObject? {
        val path = attemptMeta(directory, number)
        val existing = path.readLedger()
        val lastRow = existing?.positiveLong("row")
        if (existing != null && existing.positiveInt("links") == LEDGER_LINK_VERSION &&
            (lastRow == null || workRow(directory, number, lastRow).isFile)
        ) return existing
        if (!attemptDirectory(directory, number).isDirectory) return null
        val rows = storedRowIds(directory, number)
        if (rows.isEmpty() && existing == null) return null
        // Older writers could leave an authentic row unlinked even with a readable meta file.
        // The marker is written last, so a crash during this one-time repair can be retried.
        var priorRow: Long? = null
        var deviceRow: Long? = null
        for (id in rows) {
            val file = workRow(directory, number, id)
            val data = file.readLedger() ?: continue
            if (data.step()?.let { it.id == id && it.kind.isDeviceAction } == true) deviceRow = id
            if (data.positiveLong("previous") != priorRow) file.writeLedger(data.relink(priorRow), sync = false)
            priorRow = id
        }
        val previous = existing?.positiveInt("previous") ?: storedAttemptIds(directory).lastOrNull { it < number }
        val rebuilt = attemptIndex(priorRow, existing?.ledgerText("outcome"), previous, deviceRow)
        path.writeLedger(rebuilt)
        return rebuilt
    }

    private fun storedAttemptIds(directory: File): List<Int> = directory.listFiles().orEmpty().mapNotNull {
        it.name.toIntOrNull()?.takeIf { id -> id > 0 && id.toString() == it.name && it.isDirectory }
    }.sorted()

    private fun storedRowIds(directory: File, attempt: Int): List<Long> =
        attemptDirectory(directory, attempt).listFiles().orEmpty().mapNotNull {
            it.nameWithoutExtension.toLongOrNull()?.takeIf { id ->
                id > 0 && it.isFile && it.name == "$id.json"
            }
        }.sorted()

    private fun writeAttemptIndex(
        writes: MutableMap<File, JsonObject>,
        directory: File,
        attempt: Int,
        row: Long?,
        old: JsonObject?,
        latest: Int?,
        outcome: String? = old?.ledgerText("outcome"),
        deviceRow: Long? = old?.positiveLong("deviceRow"),
    ) {
        val meta = attemptMeta(directory, attempt)
        val peers = if (old == null && latest != null && attempt < latest) storedAttemptIds(directory) else emptyList()
        val previous = old?.positiveInt("previous") ?: latest?.takeIf { it < attempt }
            ?: peers.lastOrNull { it < attempt }
        writes[meta] = attemptIndex(row, outcome, previous, deviceRow)
        if (latest == null || attempt > latest) {
            writes[File(directory, "head.json")] = workIndex(attempt)
        } else peers.firstOrNull { it > attempt }?.let { successor ->
            val nextFile = attemptMeta(directory, successor)
            readAttempt(directory, successor)?.let {
                writes[nextFile] = attemptIndex(it.positiveLong("row"), it.ledgerText("outcome"), attempt, it.positiveLong("deviceRow"))
            }
        }
    }

    private fun turnIndex(changeId: String) = buildJsonObject {
        put("links", LEDGER_LINK_VERSION)
        put("changeId", changeId)
    }

    private fun workIndex(attempt: Int) = buildJsonObject {
        put("links", LEDGER_LINK_VERSION)
        put("attempt", attempt)
    }

    private fun attemptIndex(row: Long?, outcome: String?, previous: Int?, deviceRow: Long? = null) = buildJsonObject {
        put("links", LEDGER_LINK_VERSION)
        row?.let { put("row", it) }
        deviceRow?.let { if (row != null && it <= row) put("deviceRow", it) }
        outcome?.let { put("outcome", it) }
        previous?.let { put("previous", it) }
    }

    private fun session(scope: StudioTaskScope, sessionId: String): File {
        val scopeKey = scope.ledgerScope().toString()
        return File(File(root, studioDigest(scopeKey)), studioDigest(sessionId))
    }

    private fun turn(session: File, id: String) = File(session, "${studioDigest(id)}.json")
    private fun workDirectory(session: File, changeId: String) = File(session, "${studioDigest(changeId)}.work")
    private fun attemptDirectory(work: File, attempt: Int) = File(work, attempt.toString())
    private fun attemptMeta(work: File, attempt: Int) = File(attemptDirectory(work, attempt), "meta.json")
    private fun workRow(work: File, attempt: Int, id: Long) = File(attemptDirectory(work, attempt), "$id.json")
}

private fun StudioTaskScope.ledgerScope() = buildJsonObject {
    put("mode", mode.conversationMode.name)
    put("target", target)
    put("endpoint", endpoint)
    put("model", model)
    put("planProfile", planProfile)
}

private fun JsonObject.readScope(): StudioTaskScope? {
    val mode = ledgerText("mode")?.let { safeEnum<TaskMode>(it) } ?: return null
    val endpoint = ledgerText("endpoint") ?: return null
    val model = ledgerText("model") ?: return null
    return StudioTaskScope(mode, ledgerText("target"), endpoint, model, ledgerText("planProfile"))
}

private fun StudioTaskRecord.legacyDisplayReply(): String? {
    if (status != StudioTaskStatus.COMPLETED || history.size < 2) return null
    val user = history[history.lastIndex - 1]
    val assistant = history.last()
    return assistant.recordedMessage("assistant", "output_text")?.takeIf {
        user.recordedMessage("user", "input_text") == redactTaskText(task)
    }
}

private fun JsonObject.recordedMessage(role: String, partType: String): String? {
    if (ledgerText("role") != role || ledgerText("type") != "message") return null
    val part = (get("content") as? JsonArray)?.singleOrNull() as? JsonObject ?: return null
    return part.ledgerText("text")?.takeIf { part.ledgerText("type") == partType }
}

private val turnName = Regex("[0-9a-f]{64}\\.json")
private val ledgerPath = Regex("(?:head\\.json|[0-9a-f]{64}\\.json|[1-9][0-9]*/(?:meta|[1-9][0-9]*)\\.json)")
private const val LEDGER_TRANSACTION = "pending.json"
private const val LEDGER_LINK_VERSION = 1

private fun JsonObject.relink(previous: Long?): JsonObject =
    JsonObject((this - "previous") + if (previous != null) mapOf("previous" to JsonPrimitive(previous)) else emptyMap())

/**
 * The atomic rename of pending.json is the commit point. If the process stops before the
 * last indexed file is replaced, the next reader/writer idempotently replays every target.
 * A one-file transaction only needs the existing atomic-file protocol.
 */
private fun File.commitLedger(writes: Map<File, JsonObject>, sync: Boolean = true) {
    if (writes.isEmpty()) return
    check(!File(this, LEDGER_TRANSACTION).isFile) { "显示历史写入尚未恢复" }
    if (writes.size == 1) {
        val (file, body) = writes.entries.single()
        file.writeLedger(body, sync)
        return
    }
    val changes = writes.map { (file, body) ->
        val path = file.relativeTo(this).invariantSeparatorsPath
        check(ledgerPath.matches(path)) { "无效的显示历史索引" }
        buildJsonObject { put("path", path); put("value", body) }
    }
    File(this, LEDGER_TRANSACTION).writeLedger(buildJsonObject {
        put("writes", JsonArray(changes))
        put("sync", sync)
    }, sync)
    replayLedger()
}

private fun File.replayLedger() {
    val pending = File(this, LEDGER_TRANSACTION)
    val journal = pending.readLedger() ?: return
    val sync = (journal["sync"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: true
    val writes = journal["writes"] as? JsonArray ?: error("无效的显示历史事务")
    check(writes.size in 2..4) { "无效的显示历史事务" }
    val validated = writes.map {
        val change = it as? JsonObject ?: error("无效的显示历史事务")
        val path = change.ledgerText("path")?.takeIf(ledgerPath::matches) ?: error("无效的显示历史索引")
        val value = change["value"] as? JsonObject ?: error("无效的显示历史事务")
        File(this, path) to value
    }
    for ((file, value) in validated) file.writeLedger(value, sync)
    Files.deleteIfExists(pending.toPath())
}

private val mutableWorkStates = setOf(StudioPublicWorkState.UNCONFIRMED.name)
private inline fun <reified T : Enum<T>> safeEnum(value: String): T? = enumValues<T>().firstOrNull { it.name == value }

private fun JsonObject.step(): StudioPublicWorkStep? {
    val id = positiveLong("id") ?: return null
    val kind = ledgerText("kind")?.let { safeEnum<StudioPublicWorkKind>(it) } ?: return null
    val state = ledgerText("state")?.let { safeEnum<StudioPublicWorkState>(it) } ?: return null
    if (!state.isStoredStepFor(kind)) return null
    val tests = positiveInt("tests")
    val failures = (get("failures") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    val junit = if (kind.acceptsJUnitCounts && tests != null && failures != null)
        StudioJUnitCounts(tests, failures).takeIf { it.matches(state) } else null
    return StudioPublicWorkStep(id, kind, state, junit, workProjectCode())
}

private fun JsonObject.ledgerText(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.positiveLong(key: String) =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
private fun JsonObject.positiveInt(key: String) =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }

private fun File.readLedger(): JsonObject? = if (!isFile) null
    else Json.parseToJsonElement(readText(Charsets.UTF_8)) as? JsonObject

private fun File.requireLedgerDirectory() {
    check(isDirectory || mkdirs()) { "无法保存显示历史" }
}

private fun File.writeLedger(value: JsonObject, sync: Boolean = true) {
    val parent = requireNotNull(parentFile)
    parent.requireLedgerDirectory()
    val tmp = File(parent, "$name.new")
    FileOutputStream(tmp).use {
        it.write(value.toString().toByteArray(Charsets.UTF_8))
        if (sync) it.fd.sync()
    }
    Files.move(tmp.toPath(), toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
}
