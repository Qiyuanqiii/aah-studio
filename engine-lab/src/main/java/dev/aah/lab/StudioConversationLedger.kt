package dev.aah.lab

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

internal data class StudioConversationPage(val turns: List<StudioConversationTurn>, val before: String?)
internal data class StudioPublicWorkCursor(val attempt: Int, val rowId: Long?)
internal data class StudioPublicWorkPage(
    val attempts: List<StudioPublicWorkAttempt>,
    val before: StudioPublicWorkCursor?,
)

/**
 * App-private display history. Access is serialized by StudioTaskStore. Independent of
 * model history/compaction; no provider response envelopes, raw tool data, or live drafts.
 * Links address preceding items directly, so reading a page never scans a session.
 */
internal class StudioConversationLedger(private val root: File) {
    val migrated: Boolean get() = File(root, "legacy-v1.json").isFile

    fun finishMigration() = File(root, "legacy-v1.json").writeLedger(buildJsonObject { put("complete", true) })

    fun moveScope(from: StudioTaskScope, to: StudioTaskScope, sessionId: String) {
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
        val file = turn(session, record.changeId)
        val existing = file.readLedger()
        val head = File(session, "head.json")
        val previous = if (existing != null) existing.ledgerText("previous")
            else head.readLedger()?.ledgerText("changeId")
        val reply = if (record.status == StudioTaskStatus.COMPLETED) {
            (completedReply ?: existing?.ledgerText("reply") ?: record.legacyDisplayReply())?.let { redactTaskText(it) }
        } else null
        file.writeLedger(buildJsonObject {
            put("changeId", record.changeId)
            put("task", redactTaskText(record.task))
            reply?.let { put("reply", it) }
            put("status", record.status.name)
            previous?.takeIf { it != record.changeId }?.let { put("previous", it) }
        })
        if (existing == null) head.writeLedger(buildJsonObject { put("changeId", record.changeId) })
    }

    fun repairTurn(record: StudioTaskRecord) {
        val item = turn(session(record.scope, record.sessionId), record.changeId).readLedger()
        if (item == null || item.ledgerText("status") != record.status.name) saveTurn(record)
    }

    fun work(record: StudioTaskRecord, attempt: Int, step: StudioPublicWorkStep) {
        if (attempt <= 0 || step.id <= 0) return
        val directory = workDirectory(session(record.scope, record.sessionId), record.changeId)
        val meta = attemptMeta(directory, attempt)
        val former = meta.readLedger()
        val row = workRow(directory, attempt, step.id)
        val existing = row.readLedger()
        val previousStep = if (existing != null) existing.positiveLong("previous") else former?.positiveLong("row")
        if (existing != null && existing.ledgerText("state") !in mutableWorkStates) return
        val nextState = step.state.takeUnless { it.pending } ?: StudioPublicWorkState.UNCONFIRMED
        val junit = step.junit?.takeIf { step.kind.acceptsJUnitCounts && it.matches(nextState) }
        row.writeLedger(buildJsonObject {
            put("id", step.id)
            put("kind", step.kind.name)
            put("state", nextState.name)
            if (previousStep != null && previousStep < step.id) put("previous", previousStep)
            junit?.let { put("tests", it.tests); put("failures", it.failures) }
        }, sync = false)
        // Begin records arrive in order; receipts only update their existing row.
        if (previousStep == null || former == null || step.id > (former.positiveLong("row") ?: 0)) {
            writeAttemptMeta(directory, attempt, maxOf(step.id, former?.positiveLong("row") ?: 0),
                former?.ledgerText("outcome")?.let { safeEnum<StudioPublicWorkState>(it) })
        }
    }

    fun finishAttempt(record: StudioTaskRecord, attempt: Int, outcome: StudioPublicWorkState) {
        if (attempt <= 0 || outcome.pending || outcome == StudioPublicWorkState.OBSERVED) return
        val directory = workDirectory(session(record.scope, record.sessionId), record.changeId)
        writeAttemptMeta(directory, attempt, attemptMeta(directory, attempt).readLedger()?.positiveLong("row"), outcome, sync = true)
    }

    fun hasWork(record: StudioTaskRecord): Boolean =
        File(workDirectory(session(record.scope, record.sessionId), record.changeId), "head.json").isFile

    fun conversationPage(
        scope: StudioTaskScope,
        sessionId: String,
        excludeChangeId: String?,
        before: String?,
        limit: Int,
    ): StudioConversationPage {
        val session = session(scope, sessionId)
        val count = limit.coerceIn(1, 32)
        // A known selected turn anchors the chronicle to what happened before it.
        // Its absent previous link means first turn, not "fall back to the latest".
        val anchor = if (before == null) excludeChangeId?.let { turn(session, it).readLedger() } else null
        var id = when {
            before != null -> before
            anchor != null -> anchor.ledgerText("previous")
            else -> File(session, "head.json").readLedger()?.ledgerText("changeId")
        }
        val turns = ArrayList<StudioConversationTurn>(count)
        val seen = hashSetOf<String>()
        // 'before' is an inclusive continuation (the first item the last page did not return).
        while (id != null && turns.size < count && seen.add(id)) {
            val changeId = id
            val item = turn(session, changeId).readLedger() ?: break
            id = item.ledgerText("previous")
            if (excludeChangeId == changeId) continue
            val status = item.ledgerText("status")?.let { safeEnum<StudioTaskStatus>(it) } ?: break
            val task = item.ledgerText("task") ?: break
            turns += StudioConversationTurn(changeId, task, item.ledgerText("reply"), status,
                File(workDirectory(session, changeId), "head.json").isFile)
        }
        return StudioConversationPage(turns.asReversed(), id?.takeUnless { it in seen || turns.size < count })
    }

    fun publicWorkPage(
        scope: StudioTaskScope,
        sessionId: String,
        changeId: String,
        before: StudioPublicWorkCursor?,
        limit: Int,
    ): StudioPublicWorkPage {
        val directory = workDirectory(session(scope, sessionId), changeId)
        var attempt = before?.attempt ?: File(directory, "head.json").readLedger()?.positiveInt("attempt")
        var rowCursor = before?.rowId
        val attempts = ArrayList<StudioPublicWorkAttempt>()
        var remaining = limit.coerceIn(1, 64)
        val seenAttempts = hashSetOf<Int>()
        while (attempt != null && remaining > 0 && attempt > 0 && seenAttempts.add(attempt)) {
            val currentAttempt = attempt
            val meta = attemptMeta(directory, currentAttempt).readLedger() ?: break
            val outcome = meta.ledgerText("outcome")?.let { safeEnum<StudioPublicWorkState>(it) }
                ?.takeUnless { it.pending || it == StudioPublicWorkState.OBSERVED }
            var rowId = rowCursor ?: meta.positiveLong("row")
            val steps = ArrayList<StudioPublicWorkStep>()
            while (rowId != null && remaining > 0) {
                val currentRow = rowId
                val saved = workRow(directory, currentAttempt, currentRow).readLedger() ?: break
                saved.step()?.takeIf { it.id == currentRow }?.let(steps::add) ?: break
                remaining--
                rowId = saved.positiveLong("previous")?.takeIf { it < currentRow }
            }
            if (steps.isNotEmpty() || outcome != null) attempts += StudioPublicWorkAttempt(currentAttempt, steps.asReversed(), outcome)
            if (remaining == 0 && rowId != null)
                return StudioPublicWorkPage(attempts.asReversed(), StudioPublicWorkCursor(currentAttempt, rowId))
            if (steps.isEmpty()) remaining--
            val previous = meta.positiveInt("previous")?.takeIf { it < currentAttempt }
            attempt = previous
            rowCursor = null
        }
        return StudioPublicWorkPage(attempts.asReversed(),
            attempt?.takeIf { remaining == 0 && it !in seenAttempts }?.let { StudioPublicWorkCursor(it, null) })
    }

    /** The pre-ledger store retains some authentic safe rows and complete user/assistant pairs. */
    fun importLegacy(records: List<StudioTaskRecord>) {
        if (migrated) return
        for (record in records) {
            saveTurn(record)
            for (attempt in record.publicWork.sortedBy { it.number }) {
                for (step in attempt.steps.sortedBy { it.id }) work(record, attempt.number, step)
                attempt.outcome?.let { finishAttempt(record, attempt.number, it) }
            }
        }
        finishMigration()
    }

    private fun writeAttemptMeta(directory: File, attempt: Int, row: Long?, outcome: StudioPublicWorkState?, sync: Boolean = false) {
        val meta = attemptMeta(directory, attempt)
        val old = meta.readLedger()
        val head = File(directory, "head.json")
        val previous = if (old != null) old.positiveInt("previous") else head.readLedger()?.positiveInt("attempt")
        meta.writeLedger(buildJsonObject {
            row?.let { put("row", it) }
            outcome?.let { put("outcome", it.name) }
            previous?.takeIf { it < attempt }?.let { put("previous", it) }
        }, sync)
        if (old == null) head.writeLedger(buildJsonObject { put("attempt", attempt) }, sync)
    }

    private fun session(scope: StudioTaskScope, sessionId: String): File {
        val scopeKey = buildJsonObject {
            put("mode", scope.mode.conversationMode.name)
            put("target", scope.target)
            put("endpoint", scope.endpoint)
            put("model", scope.model)
            put("planProfile", scope.planProfile)
        }.toString()
        return File(File(root, studioDigest(scopeKey)), studioDigest(sessionId))
    }

    private fun turn(session: File, id: String) = File(session, "${studioDigest(id)}.json")
    private fun workDirectory(session: File, changeId: String) = File(session, "${studioDigest(changeId)}.work")
    private fun attemptDirectory(work: File, attempt: Int) = File(work, attempt.toString())
    private fun attemptMeta(work: File, attempt: Int) = File(attemptDirectory(work, attempt), "meta.json")
    private fun workRow(work: File, attempt: Int, id: Long) = File(attemptDirectory(work, attempt), "$id.json")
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

private val mutableWorkStates = setOf(StudioPublicWorkState.UNCONFIRMED.name)
private inline fun <reified T : Enum<T>> safeEnum(value: String): T? = enumValues<T>().firstOrNull { it.name == value }

private fun JsonObject.step(): StudioPublicWorkStep? {
    val id = positiveLong("id") ?: return null
    val kind = ledgerText("kind")?.let { safeEnum<StudioPublicWorkKind>(it) } ?: return null
    val state = ledgerText("state")?.let { safeEnum<StudioPublicWorkState>(it) } ?: return null
    if (state.pending || state == StudioPublicWorkState.OBSERVED && kind != StudioPublicWorkKind.VERIFY_UI) return null
    val tests = positiveInt("tests")
    val failures = (get("failures") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    val junit = if (kind.acceptsJUnitCounts && tests != null && failures != null)
        StudioJUnitCounts(tests, failures).takeIf { it.matches(state) } else null
    return StudioPublicWorkStep(id, kind, state, junit)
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
