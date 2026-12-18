package dev.aah.lab

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Exact model identifiers with documented Responses summary support; never guess a gateway.
private val summaryModels = setOf("gpt-6.3-astra", "o4-mini")
internal const val MAX_PROVIDER_SUMMARY_CHARS = 2_000
private const val MAX_PROVIDER_SUMMARY_INPUT = 12_000

internal fun officialOpenAiResponses(base: String) =
    base.trim().trimEnd('/').toHttpUrlOrNull()?.toString() == "https://api.openai.com/v1"

internal fun supportsProviderSummary(base: String, model: String) =
    officialOpenAiResponses(base) && model in summaryModels

/** Read only the distinct public summary field in completed official Responses output. */
internal fun completedProviderSummary(response: JsonObject): String? {
    if (response["status"] != JsonPrimitive("completed")) return null
    val output = response["output"] as? JsonArray ?: return null
    val parts = ArrayList<String>()
    var chars = 0
    for (value in output) {
        val item = value as? JsonObject ?: continue
        if (item["type"] != JsonPrimitive("reasoning")) continue
        val summary = item["summary"] as? JsonArray ?: continue
        for (element in summary) {
            val part = element as? JsonObject ?: continue
            if (part["type"] != JsonPrimitive("summary_text")) continue
            val text = (part["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            if (text.isBlank()) continue
            chars += text.length + 1
            if (chars > MAX_PROVIDER_SUMMARY_INPUT) return null
            parts.add(text)
        }
    }
    return parts.joinToString("\n").takeUnless { it.isBlank() }
}

/** Keep API continuation identity and encrypted data, but never replay our display-only summary. */
internal fun JsonArray.withoutPublishedSummaries(): JsonArray = JsonArray(map { entry ->
    val item = entry as? JsonObject
    if (item != null && item["type"] == JsonPrimitive("reasoning") && "summary" in item) {
        JsonObject(item + ("summary" to JsonArray(emptyList())))
    } else entry
})
