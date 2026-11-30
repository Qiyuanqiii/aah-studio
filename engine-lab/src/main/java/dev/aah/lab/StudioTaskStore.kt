package dev.aah.lab

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.CancellationException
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
import kotlinx.serialization.json.put

private const val MAX_HISTORY_BYTES = 192 * 1024
private const val MAX_RECEIPT_BYTES = 96 * 1024

internal data class StudioTaskScope(val mode: TaskMode, val target: String?, val endpoint: String, val model: String)

internal enum class StudioTaskStatus { RUNNING, COMPLETED, CANCELLED, FAILED, INTERRUPTED }

internal data class StudioTaskRecord(
    val scope: StudioTaskScope,
    val task: String,
    val status: StudioTaskStatus = StudioTaskStatus.RUNNING,
    val restarted: Boolean = false,
    val sideEffect: String? = null,
    val history: List<JsonObject> = emptyList(),
    val receipts: List<JsonObject> = emptyList(),
    val changeId: String = java.util.UUID.randomUUID().toString(),
) {
    fun canRestart(currentScope: StudioTaskScope?) = status == StudioTaskStatus.RUNNING &&
        scope == currentScope && !restarted && sideEffect == null

    fun modelHistory(): List<JsonObject> {
        val messages = history.filterNot { it.text("role") == "assistant" && it.messageText().isNullOrEmpty() }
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
        val prior = history.takeIf { this.scope == scope && !newConversation }.orEmpty()
        return StudioTaskRecord(scope, task, history = prior)
    }

    fun complete(reply: String, scope: StudioTaskScope): StudioTaskRecord {
        val turns = history.chunked(2) + listOf(listOf(conversationMessage("user", task), conversationMessage("assistant", reply)))
        val retained = turns.takeLast(6).boundedSuffix(MAX_HISTORY_BYTES) { JsonArray(it).wireSize() }.flatten()
        return copy(scope = scope, status = StudioTaskStatus.COMPLETED, history = retained, receipts = emptyList())
    }

    fun reply() = history.lastOrNull()?.messageText()
}

internal class StudioTaskStore(private val file: File) {
    fun load(): StudioTaskRecord? {
        if (!file.isFile) return null
        val json = Json.parseToJsonElement(file.readText()).jsonObject
        return StudioTaskRecord(
            scope = StudioTaskScope(TaskMode.valueOf(json.requiredText("mode")), json.text("target"),
                json.requiredText("endpoint"), json.requiredText("model")),
            task = json.requiredText("task"),
            status = StudioTaskStatus.valueOf(json.requiredText("status")),
            restarted = json.getValue("restarted").jsonPrimitive.boolean,
            sideEffect = json.text("sideEffect"),
            history = json.getValue("history").jsonArray.map { it.jsonObject },
            receipts = json.getValue("receipts").jsonArray.map { it.jsonObject },
            changeId = json.text("changeId") ?: java.util.UUID.randomUUID().toString(),
        )
    }

    fun save(record: StudioTaskRecord) {
        val json = buildJsonObject {
            put("mode", record.scope.mode.name)
            record.scope.target?.let { put("target", it) }
            put("endpoint", record.scope.endpoint)
            put("model", record.scope.model)
            put("task", record.task)
            put("changeId", record.changeId)
            put("status", record.status.name)
            put("restarted", record.restarted)
            record.sideEffect?.let { put("sideEffect", it) }
            put("history", JsonArray(record.history))
            put("receipts", JsonArray(record.receipts))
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
}

internal class StudioTaskExecution(private val store: StudioTaskStore, initial: StudioTaskRecord) {
    @Volatile var record = initial
        private set

    @Synchronized fun start() = store.save(record)

    @Synchronized fun beforeTool(name: String) {
        if (record.status != StudioTaskStatus.RUNNING) throw CancellationException("任务已结束")
        if (name !in recoveryReadTools) update { current ->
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

    fun complete(reply: String, scope: StudioTaskScope) = update { it.complete(reply, scope) }

    fun finish(status: StudioTaskStatus) = update { it.copy(status = status, receipts = emptyList()) }

    @Synchronized private fun update(transform: (StudioTaskRecord) -> StudioTaskRecord) {
        val current = record
        if (current.status != StudioTaskStatus.RUNNING) return
        val next = transform(current)
        if (next != current) {
            store.save(next)
            record = next
        }
    }
}

private val recoveryReadTools = setOf("read_source", "read_file", "read_project_lines", "list_files", "list_project_files", "search_project", "git_status")

private val credentialText = Regex("(?i)Bearer [^\\s]+|sk-[A-Za-z0-9_-]+")
internal fun redactTaskText(text: String) = text.replace(credentialText, "[credential]")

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
