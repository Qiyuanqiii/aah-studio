package dev.aah.lab

import org.json.JSONObject

/** One explicit transport. A missing legacy toggle means off; an unknown new value never means paid. */
internal enum class StudioWebMode(val wire: String) {
    OFF("off"), DIRECT("direct"), HOSTED("hosted");

    companion object {
        fun legacy(enabled: Boolean) = if (enabled) DIRECT else OFF

        fun read(json: JSONObject): StudioWebMode = if (json.has("webMode")) {
            entries.firstOrNull { it.wire == json.opt("webMode") } ?: OFF
        } else legacy(json.opt("web") == true)
    }

    fun write(json: JSONObject) {
        json.put("webMode", wire)
        // On downgrade an old client must never substitute separately billed search/fetch for HOSTED.
        json.put("web", this == DIRECT)
    }
}

internal fun ProviderSettings?.supportsHostedStudioSearch() = this != null && chatGpt == null &&
    key.isNotEmpty() && responsesUrl.isOfficialDeepSeek &&
    responsesUrl.encodedPath in setOf("/responses", "/v1/responses")
