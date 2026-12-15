package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A null expected value creates the file if it is absent. */
data class ProjectPatchEdit(val path: String, val expected: String?, val content: String)

internal data class ProjectPatchFailure(
    val path: String?,
    val message: String,
    val conflict: Boolean,
    val mayHaveChanged: Boolean = false,
)

internal data class ProjectPatchResult(
    val changed: List<String> = emptyList(),
    val unchanged: List<String> = emptyList(),
    val failure: ProjectPatchFailure? = null,
    val remaining: List<String> = emptyList(),
) {
    val status: String
        get() = when {
            failure == null -> "applied"
            changed.isNotEmpty() || failure.mayHaveChanged -> "partial"
            failure.conflict -> "conflict"
            else -> "failed"
        }

    fun encode(): String = buildJsonObject {
        put("status", status)
        put("changed", JsonArray(changed.map(::JsonPrimitive)))
        put("unchanged", JsonArray(unchanged.map(::JsonPrimitive)))
        if (failure != null) {
            put("failure", buildJsonObject {
                failure.path?.let { put("path", it) }
                put("kind", if (failure.conflict) "conflict" else "error")
                put("message", failure.message.take(512))
                put("may_have_changed", failure.mayHaveChanged)
            })
            put("remaining", JsonArray(remaining.map(::JsonPrimitive)))
            if (status == "partial") put("next_step", "先回读已写入和可能变化的文件，只重试未完成的改动，然后重新验证。")
        }
    }.toString()
}
