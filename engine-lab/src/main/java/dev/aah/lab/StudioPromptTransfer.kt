package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import kotlinx.serialization.json.*

private const val MAX_BYTES = 2 * 1024 * 1024
private const val MAX_ENTRIES = 500
private const val FORMAT = "aah-prompts-v1"

internal class PromptFileError(message: String) : IllegalArgumentException(message)

private fun checkCount(size: Int) {
    if (size !in 1..MAX_ENTRIES) throw PromptFileError("每份文件需要包含 1 至 500 条提示词，请分批操作。")
}

private fun checkSize(size: Int) {
    if (size > MAX_BYTES) throw PromptFileError("文件超过 2 MiB，请分批操作。")
}

private fun StudioSavedPrompt.validateForTransfer() {
    if (title.isBlank() || title.length > 256) throw PromptFileError("标题不能为空或超过 256 字。")
    if (category.length > 80) throw PromptFileError("提示词分类不能超过 80 字。")
    if (body.isBlank() || body.length > EngineSession.MAX_TASK_TEXT)
        throw PromptFileError("提示词正文不能为空或超过 ${EngineSession.MAX_TASK_TEXT} 字。")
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
    if (file["format"] != JsonPrimitive(FORMAT)) throw PromptFileError("请选择 AAH 导出的提示词 JSON 文件。")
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
