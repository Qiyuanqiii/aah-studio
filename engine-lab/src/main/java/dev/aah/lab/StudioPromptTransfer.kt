package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import kotlinx.serialization.json.*

private const val MAX_BYTES = 2 * 1024 * 1024
internal const val MAX_PROMPT_TRANSFER_ENTRIES = 500
internal const val MAX_PROMPT_TRANSFER_TITLE = 256
internal const val MAX_PROMPT_TRANSFER_CATEGORY = 80
private const val FORMAT = "aah-prompts-v1"

internal enum class PromptTransferIssue { TITLE, CATEGORY, BODY, ENCODING, COUNT, SIZE, FORMAT }

internal class PromptFileError(val issue: PromptTransferIssue) : IllegalArgumentException(issue.name)

private fun checkCount(size: Int) {
    if (size !in 1..MAX_PROMPT_TRANSFER_ENTRIES) throw PromptFileError(PromptTransferIssue.COUNT)
}

private fun checkSize(size: Int) {
    if (size > MAX_BYTES) throw PromptFileError(PromptTransferIssue.SIZE)
}

// A legacy local JSON escape can decode to an unpaired UTF-16 surrogate.
// Check without allocating encoded copies of every body when the export picker opens.
private fun String.hasUnpairedSurrogate(): Boolean {
    var index = 0
    while (index < length) {
        val char = this[index++]
        if (char.isHighSurrogate()) {
            if (index == length || !this[index].isLowSurrogate()) return true
            index++
        } else if (char.isLowSurrogate()) return true
    }
    return false
}

private fun StudioSavedPrompt.transferIssue(): PromptTransferIssue? = when {
    title.length > MAX_PROMPT_TRANSFER_TITLE || title.isBlank() -> PromptTransferIssue.TITLE
    category.length > MAX_PROMPT_TRANSFER_CATEGORY -> PromptTransferIssue.CATEGORY
    body.length > EngineSession.MAX_TASK_TEXT || body.isBlank() -> PromptTransferIssue.BODY
    title.hasUnpairedSurrogate() || category.hasUnpairedSurrogate() || body.hasUnpairedSurrogate() -> PromptTransferIssue.ENCODING
    else -> null
}

private fun StudioSavedPrompt.validateForTransfer() {
    transferIssue()?.let { throw PromptFileError(it) }
}

internal data class PromptExportEligibility(
    val availableIds: Set<String>,
    val issues: Map<String, PromptTransferIssue>,
)

// Check individual fields only. The count and encoded size depend on the chosen batch.
internal fun promptExportEligibility(current: List<StudioSavedPrompt>): PromptExportEligibility {
    val available = mutableSetOf<String>()
    val issues = mutableMapOf<String, PromptTransferIssue>()
    for (prompt in current) {
        val issue = prompt.transferIssue()
        if (issue == null) available += prompt.id else issues[prompt.id] = issue
    }
    return PromptExportEligibility(available, issues)
}

// A portable file contains only the fields the user can edit, never local identifiers.
internal fun exportPrompts(selected: List<StudioSavedPrompt>): ByteArray {
    checkCount(selected.size)
    val output = ByteArrayOutputStream()
    output.write("""{"format":"$FORMAT","prompts":[""".encodeToByteArray())
    selected.forEachIndexed { index, item ->
        item.validateForTransfer()
        if (index > 0) output.write(','.code)
        val bytes = buildJsonObject {
            put("title", item.title)
            put("category", item.category)
            put("body", item.body)
            put("starred", item.starred)
        }.toString().encodeToByteArray(throwOnInvalidSequence = true)
        checkSize(output.size() + bytes.size + 2)
        output.write(bytes)
    }
    output.write("]}".encodeToByteArray())
    return output.toByteArray()
}

internal data class PromptImport(val additions: List<StudioSavedPrompt>, val skipped: Int)

internal fun importPrompts(input: InputStream, current: List<StudioSavedPrompt>): PromptImport {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        checkSize(output.size() + count)
        output.write(buffer, 0, count)
    }
    val raw = output.toByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    val file = Json.parseToJsonElement(raw).jsonObject
    if (file["format"] != JsonPrimitive(FORMAT)) throw PromptFileError(PromptTransferIssue.FORMAT)
    val rows = file.getValue("prompts").jsonArray
    checkCount(rows.size)

    // Ignore star changes when comparing. A re-import must not undo local edits.
    val seen = current.mapTo(hashSetOf()) { Triple(it.title, it.category, it.body) }
    val additions = rows.mapNotNull { row ->
        val obj = row.jsonObject
        fun field(key: String): String {
            val value = obj.getValue(key).jsonPrimitive.also { require(it.isString) }.content
            // JSON escapes can still introduce unpaired surrogates after strict UTF-8 decoding.
            value.encodeToByteArray(throwOnInvalidSequence = true)
            return value
        }
        val title = field("title").trim()
        val category = field("category").trim()
        val body = field("body")
        val starred = obj.getValue("starred").jsonPrimitive.also { require(!it.isString) }.boolean
        val prompt = StudioSavedPrompt(UUID.randomUUID().toString(), title, category, body, starred)
        prompt.validateForTransfer()
        prompt.takeIf { seen.add(Triple(title, category, body)) }
    }
    return PromptImport(additions, rows.size - additions.size)
}
