package dev.aah.lab

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal class ProjectChangeConflict(val path: String?, message: String) : ProjectAccessException(message)

/** Stores exact task changes in app-private storage, independently of the conversation checkpoint. */
internal class ProjectChangeJournal(private val directory: File) {
    data class Task(val id: String, val task: String, val updatedAt: Long, val changeCount: Int, val undone: Boolean)
    data class Change(val path: String, val before: String?, val after: String?, val directory: Boolean, val pending: Boolean = false)
    data class UndoResult(val restored: Int, val conflicts: List<String> = emptyList(), val failure: String? = null)

    // Text is null only for a directory. A null image means the document was absent.
    data class Image(val documentId: String?, val text: String?) {
        val directory: Boolean get() = text == null
    }

    interface Target {
        fun image(path: String): Image?
        fun childNames(path: String): List<String>
        fun restore(path: String, expected: Image, original: Image?)
    }

    inner class Edit internal constructor(val project: String, private val taskId: String, private val task: String) {
        fun preflight(expected: Map<String, Image?>, target: Target) = synchronized(lock) {
            val record = writableRecord(taskFile(project, taskId), target)
            val otherChanges by lazy { latestOtherChanges(project, taskId) }
            for ((path, before) in expected) {
                checkBefore(path, before, record, target) { otherChanges[path] ?: 0 }
            }
        }

        fun record(path: String, before: Image?, after: Image, target: Target, mutate: ((String) -> Unit) -> Unit) = synchronized(lock) {
            val file = taskFile(project, taskId)
            val record = writableRecord(file, target)
            checkBefore(path, before, record, target) { latestOtherChanges(project, taskId)[path] ?: 0 }
            var step = Step(path, before, after, nextRevision(projectDirectory(project)))
            save(file, record.copy(pending = step))
            try {
                mutate { id ->
                    step = step.copy(after = step.after.copy(documentId = id))
                    save(file, record.copy(pending = step))
                }
            } catch (error: Exception) {
                try {
                    settlePending(file, record.copy(pending = step), target)
                } catch (recoveryError: Exception) {
                    error.addSuppressed(recoveryError)
                }
                throw error
            }
            save(file, record.apply(step))
        }

        private fun writableRecord(file: File, target: Target): Record {
            val record = load(file) ?: Record(taskId, task)
            if (record.undoStarted) throw ProjectChangeConflict(null, "此任务已经开始撤销，请新建任务后再修改项目")
            return settlePending(file, record, target)
                ?: throw ProjectChangeConflict(record.pending?.path, "请检查上次未完成的项目更改 ${record.pending?.path.orEmpty()}")
        }

        private inline fun checkBefore(path: String, before: Image?, record: Record, target: Target, laterRevision: () -> Long) {
            val previous = record.changes[path]
            if (target.image(path) != before || previous != null &&
                (previous.after != before || laterRevision() > previous.revision)) {
                throw ProjectChangeConflict(path, "$path 在任务期间已被修改，请检查文件后开始新任务")
            }
        }

        // Called after a creation rollback confirms a document it just created was removed.
        fun rolledBack(path: String, id: String) = synchronized(lock) {
            val file = taskFile(project, taskId)
            val record = load(file) ?: return@synchronized
            val step = record.changes[path]
            val pending = record.pending
            val removeChange = step?.before == null && step?.after?.documentId == id
            val removePending = pending?.path == path && pending.before == null && pending.after.documentId == id
            if (removeChange || removePending) save(file, record.copy(
                changes = if (removeChange) record.changes - path else record.changes,
                pending = if (removePending) null else pending,
            ))
        }
    }

    fun edit(project: String, taskId: String, task: String) = Edit(project, taskId, task)

    fun history(project: String): List<Task> = synchronized(lock) {
        records(project).mapNotNull { record ->
            val paths = record.changes.keys + listOfNotNull(record.pending?.path)
            if (paths.isEmpty()) null else Task(record.id, record.task, record.updatedAt, paths.size, record.undone)
        }.sortedByDescending(Task::updatedAt).toList()
    }

    // A read-only delivery may have no journal. Once undo starts, invalidate its receipt as well.
    fun confirmedFiles(project: String, taskId: String): List<String>? = synchronized(lock) {
        val record = load(taskFile(project, taskId)) ?: return emptyList()
        if (record.undone || record.undoStarted) return null
        record.changes.values.filter { !it.after.directory && it.path != record.pending?.path }.map { it.path }
    }

    fun review(project: String, taskId: String): List<Change> = synchronized(lock) {
        val record = load(taskFile(project, taskId)) ?: return emptyList()
        val steps = record.pending?.let { record.merge(it).values } ?: record.changes.values
        steps.map { Change(it.path, it.before?.text, it.after.text, it.after.directory, pending = record.pending?.path == it.path) }
    }

    fun undo(project: String, taskId: String, target: Target): UndoResult = synchronized(lock) {
        val file = taskFile(project, taskId)
        var record = load(file) ?: return UndoResult(0, failure = "找不到此任务的项目更改")
        if (record.undone) return UndoResult(0)
        if (record.pending != null) {
            val path = requireNotNull(record.pending).path
            record = try {
                settlePending(file, record, target) ?: return UndoResult(0, conflicts = listOf(path))
            } catch (error: IOException) {
                return UndoResult(0, conflicts = listOf(path), failure = error.message)
            }
        }
        record.restoringPath?.let { path ->
            val step = record.changes.getValue(path)
            val alreadyRestored = try {
                target.image(path) == step.before
            } catch (_: IOException) {
                false
            }
            if (alreadyRestored) {
                record = record.copy(restoringPath = null, restored = record.restored + path)
                save(file, record)
            }
        }
        val remaining = record.changes.values.filter { it.path !in record.restored }
        val byPath = remaining.associateBy(Step::path)
        val laterChanges = latestOtherChanges(project, taskId)
        val conflicts = remaining.filter { step ->
            try {
                (laterChanges[step.path] ?: 0) > step.revision || target.image(step.path) != step.after ||
                    step.after.directory && target.childNames(step.path).any { name ->
                    val child = byPath["${step.path}/$name"]
                    child == null || child.before != null
                }
            } catch (_: IOException) {
                // A replaced parent, unreadable file, or binary replacement cannot match the recorded state.
                true
            }
        }.map(Step::path)
        if (conflicts.isNotEmpty()) return UndoResult(0, conflicts = conflicts)

        var restored = 0
        for (step in remaining.sortedByDescending { it.path.count { char -> char == '/' } }) {
            try {
                record = record.copy(undoStarted = true, restoringPath = step.path)
                save(file, record)
                target.restore(step.path, step.after, step.before)
                restored++
                record = record.copy(restoringPath = null, restored = record.restored + step.path)
                save(file, record)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return UndoResult(restored, failure = "${step.path}：${error.message ?: "无法恢复"}")
            }
        }
        save(file, record.copy(undoStarted = true, undone = true))
        UndoResult(restored)
    }

    private fun settlePending(file: File, record: Record, target: Target): Record? {
        val step = record.pending ?: return record
        val current = target.image(step.path)
        val settled = when {
            current == step.before -> record.copy(pending = null)
            current == step.after -> record.apply(step)
            step.before == null && current != null && current.documentId == step.after.documentId && current.text == "" ->
                record.apply(step.copy(after = current))
            else -> return null
        }
        save(file, settled)
        return settled
    }

    private data class Step(val path: String, val before: Image?, val after: Image, val revision: Long)

    private data class Record(
        val id: String,
        val task: String,
        val updatedAt: Long = 0,
        val changes: Map<String, Step> = emptyMap(),
        val pending: Step? = null,
        val undoStarted: Boolean = false,
        val restoringPath: String? = null,
        val restored: Set<String> = emptySet(),
        val undone: Boolean = false,
    ) {
        fun merge(step: Step): Map<String, Step> {
            val original = if (changes.containsKey(step.path)) changes.getValue(step.path).before else step.before
            return if (original == step.after) changes - step.path else changes + (step.path to step.copy(before = original))
        }

        fun apply(step: Step) = copy(changes = merge(step), pending = null)
    }

    private fun projectDirectory(project: String) = File(directory, hash(project))
    private fun taskFile(project: String, taskId: String) = File(projectDirectory(project), "${hash(taskId)}.json")

    private fun records(project: String): Sequence<Record> {
        val projectDirectory = projectDirectory(project)
        if (!projectDirectory.exists()) return emptySequence()
        val files = projectDirectory.listFiles() ?: throw IOException("无法读取项目更改历史")
        return files.asSequence().filter { it.extension == "json" }.mapNotNull(::load)
    }

    private fun latestOtherChanges(project: String, taskId: String): Map<String, Long> = buildMap {
        for (record in records(project).filter { it.id != taskId && !it.undone }) {
            for (step in record.changes.values + listOfNotNull(record.pending)) {
                if (step.path !in record.restored && step.revision > (get(step.path) ?: 0)) put(step.path, step.revision)
            }
        }
    }

    private fun nextRevision(projectDirectory: File): Long {
        val file = File(projectDirectory, "revision")
        val revision = if (file.isFile) file.readText().toLong() + 1 else 1L
        saveAtomically(file, revision.toString())
        return revision
    }

    private fun load(file: File): Record? {
        if (!file.isFile) return null
        val record = Json.parseToJsonElement(file.readText()).jsonObject
        return Record(
            id = record.getValue("id").jsonPrimitive.content,
            task = record.getValue("task").jsonPrimitive.content,
            updatedAt = record.getValue("updatedAt").jsonPrimitive.long,
            changes = record.getValue("changes").jsonArray.map { it.jsonObject.step() }.associateBy(Step::path),
            pending = record["pending"]?.jsonObject?.step(),
            undoStarted = record.getValue("undoStarted").jsonPrimitive.boolean,
            restoringPath = record["restoringPath"]?.jsonPrimitive?.contentOrNull,
            restored = record.getValue("restored").jsonArray.map { it.jsonPrimitive.content }.toSet(),
            undone = record.getValue("undone").jsonPrimitive.boolean,
        )
    }

    private fun save(file: File, record: Record) {
        val value = buildJsonObject {
            put("id", record.id)
            put("task", redactTaskText(record.task))
            put("updatedAt", System.currentTimeMillis())
            put("changes", JsonArray(record.changes.values.map { it.toJson() }))
            record.pending?.let { put("pending", it.toJson()) }
            put("undoStarted", record.undoStarted)
            record.restoringPath?.let { put("restoringPath", it) }
            put("restored", JsonArray(record.restored.map(::JsonPrimitive)))
            put("undone", record.undone)
        }
        saveAtomically(file, value.toString())
    }

    private fun saveAtomically(file: File, text: String) {
        val parent = requireNotNull(file.parentFile)
        Files.createDirectories(parent.toPath())
        val next = File(parent, "${file.name}.new")
        try {
            FileOutputStream(next).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(next.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(next.toPath())
        }
    }

    private fun Step.toJson() = buildJsonObject {
        put("path", path)
        before?.let { put("before", it.toJson()) }
        put("after", after.toJson())
        put("revision", revision)
    }

    private fun Image.toJson() = buildJsonObject {
        documentId?.let { put("id", it) }
        text?.let { put("text", it) }
    }

    private fun JsonObject.step() = Step(
        getValue("path").jsonPrimitive.content,
        this["before"]?.jsonObject?.image(),
        getValue("after").jsonObject.image(),
        getValue("revision").jsonPrimitive.long,
    )

    private fun JsonObject.image() = Image(this["id"]?.jsonPrimitive?.contentOrNull, this["text"]?.jsonPrimitive?.contentOrNull)

    companion object {
        private val lock = Any()

        /** A journal belongs to a document, independently of the grant used to reach it. */
        @JvmStatic fun projectKey(uri: Uri): String {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(uri)) {
                "请选择 Android 项目目录"
            }
            val documentId = if (uri.pathSegments.getOrNull(2) == "document") DocumentsContract.getDocumentId(uri)
                else DocumentsContract.getTreeDocumentId(uri)
            return DocumentsContract.buildTreeDocumentUri(requireNotNull(uri.authority), documentId).toString()
        }

        private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
