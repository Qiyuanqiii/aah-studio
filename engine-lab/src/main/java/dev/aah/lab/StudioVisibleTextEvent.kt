package dev.aah.lab

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Transient display observations, never model history, tool admission, or completion evidence. */
internal sealed interface StudioVisibleTextEvent {
    val requestId: Long
    data class Started(override val requestId: Long) : StudioVisibleTextEvent
    /** A fully redacted replacement snapshot, not an append-only delta. */
    data class Text(override val requestId: Long, val text: String) : StudioVisibleTextEvent
    data class Finished(override val requestId: Long, val accepted: Boolean) : StudioVisibleTextEvent
}

internal const val MAX_VISIBLE_TEXT_CHARS = 8_000
private const val VISIBLE_UPDATE_NANOS = 32_000_000L

/**
 * A lossy viewer beside the normal Responses parser. It only observes an explicitly opened
 * assistant/output_text part with consistent response and item identities. Unsupported or
 * malformed presentation fields cannot change what either engine receives or executes.
 */
internal class StudioVisibleTextPreview(
    private val requestId: Long,
    secrets: List<String>,
    private val emit: (StudioVisibleTextEvent) -> Unit,
    private val capturePublicSummary: Boolean = false,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private data class Item(val index: Long, val id: String)
    private val exact = secrets.filter(String::isNotEmpty).distinct().map { CredentialPrefix(it.take(MAX_VISIBLE_TEXT_CHARS)) }
    private val generic = listOf(CredentialPrefix("bearer ", ignoreCase = true), CredentialPrefix("sk-", ignoreCase = true))
    private val raw = StringBuilder()
    private var responseId: String? = null
    private var lastSequence = -1L
    private var highestItem = -1L
    private var current: Item? = null
    private var highestPart = -1L
    private var currentPart: Long? = null
    private var invalid = false
    private var started = false
    private var finished = false
    private var lastAttempt: Long? = null
    private var displayed = ""
    private var finalPublicSummary: String? = null

    fun start() {
        if (started) return
        started = true
        send(StudioVisibleTextEvent.Started(requestId))
    }

    fun observe(event: JsonObject, type: String) {
        if (!started || finished || invalid) return
        val seq = event.number("sequence_number") ?: return
        if (seq <= lastSequence) return
        lastSequence = seq

        if (type in responseIdentityEvents) {
            val response = event["response"] as? JsonObject ?: return
            val id = response.identifier("id") ?: return
            if (type == "response.created" && responseId == null) responseId = id
            else if (responseId != null && responseId != id) discard()
            else if (type == "response.completed" && responseId == id && capturePublicSummary) {
                finalPublicSummary = completedProviderSummary(response)
            }
            return
        }
        val response = responseId ?: return
        if ("response_id" in event && event.identifier("response_id") != response) return
        val index = event.number("output_index") ?: return
        when (type) {
            "response.output_item.added" -> {
                if (index <= highestItem) return
                highestItem = index
                val item = event["item"] as? JsonObject ?: return
                val id = item.identifier("id") ?: return
                val phase = item["phase"]
                // Tool JSON and model reasoning aren't user-facing text. Commentary and
                // partial-answer phases are also not this final-answer preview.
                val plain = item.text("type") == "message" && item.text("role") == "assistant" &&
                    (phase == null || phase == JsonNull || phase == JsonPrimitive("final_answer"))
                current = if (plain) Item(index, id) else null
                highestPart = -1L
                currentPart = null
                // One response can contain several final message items. Retain its validated
                // text across items; a new request already gets its own preview instance.
            }
            "response.output_item.done" -> {
                val item = event["item"] as? JsonObject ?: return
                if (current == Item(index, item.identifier("id") ?: return)) {
                    current = null
                    currentPart = null
                }
            }
            "response.content_part.added" -> {
                if (!matches(event, index)) return
                val part = event.number("content_index") ?: return
                if (part <= highestPart) return
                highestPart = part
                currentPart = part.takeIf { (event["part"] as? JsonObject)?.text("type") == "output_text" }
            }
            "response.output_text.done", "response.content_part.done" -> {
                if (matches(event, index) && event.number("content_index") == currentPart) currentPart = null
            }
            "response.output_text.delta" -> {
                val part = event.number("content_index") ?: return
                if (!matches(event, index) || part != currentPart) return
                val delta = event.text("delta")?.takeIf(String::isNotEmpty) ?: return
                if (raw.length >= MAX_VISIBLE_TEXT_CHARS) return
                val count = minOf(delta.length, MAX_VISIBLE_TEXT_CHARS - raw.length)
                raw.append(delta, 0, count)
                val now = clockNanos()
                if (lastAttempt?.let { now - it < VISIBLE_UPDATE_NANOS } != true) {
                    lastAttempt = now
                    flush()
                }
            }
        }
    }

    fun finish(accepted: Boolean): StudioPendingProviderSummary? {
        if (!started || finished) return null
        finished = true
        val pending = if (accepted && !invalid) {
            flush()
            finalPublicSummary?.let { summary ->
                val cleaned = cleanPublishedText(summary.filterNot { Character.getType(it) == Character.FORMAT.toInt() },
                    MAX_PROVIDER_SUMMARY_CHARS, holdIncompleteMarker = false)
                cleaned.takeUnless(String::isBlank)?.let { StudioPendingProviderSummary(requestId, it) }
            }
        } else null
        finalPublicSummary = null
        raw.clear()
        send(StudioVisibleTextEvent.Finished(requestId, accepted))
        // A successful transport is necessary, but only the Kotlin engine can accept the batch.
        return pending
    }

    private fun matches(event: JsonObject, index: Long) = current?.let {
        it.index == index && it.id == event.identifier("item_id")
    } == true

    private fun discard() {
        invalid = true
        current = null
        currentPart = null
        raw.clear()
        finalPublicSummary = null
        publish("")
    }

    private fun flush() {
        // Never redact independently per frame: a credential may straddle many deltas.
        publish(cleanPublishedText(raw, MAX_VISIBLE_TEXT_CHARS))
    }

    private fun cleanPublishedText(source: CharSequence, limit: Int, holdIncompleteMarker: Boolean = true): String {
        val compact = source.filter { !it.isISOControl() || it in "\t\r\n" }.toString()
        val scrubbed = redactTaskText(scrubExact(compact, holdIncompleteMarker))
        val hold = if (holdIncompleteMarker) generic.maxOf { it.suffixLength(scrubbed) } else 0
        return scrubbed.dropLast(hold).take(limit).dropLastWhile(Char::isHighSurrogate)
    }

    private fun scrubExact(text: String, holdIncompleteMarker: Boolean): String {
        if (exact.isEmpty()) return text
        val marks = IntArray(text.length + 1)
        var hold = 0
        for (pattern in exact) {
            // Mark the full extents in the original text, even where two credentials overlap.
            val suffix = pattern.markMatches(text, marks)
            if (holdIncompleteMarker) hold = maxOf(hold, suffix)
        }
        return buildString(text.length) {
            var covered = 0
            for (i in 0 until (text.length - hold)) {
                val last = covered
                covered += marks[i]
                if (covered == 0) append(text[i])
                else if (last == 0) append("[credential]")
            }
        }
    }

    private fun publish(text: String) {
        if (text == displayed) return
        displayed = text
        send(StudioVisibleTextEvent.Text(requestId, text))
    }

    private fun send(event: StudioVisibleTextEvent) {
        // A presentation callback can't fail the model request or the Rust relay.
        runCatching { emit(event) }
    }

    private fun JsonObject.text(name: String): String? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.identifier(name: String): String? =
        text(name)?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }

    private fun JsonObject.number(name: String): Long? =
        (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()?.takeIf { it >= 0 }

    private companion object {
        val responseIdentityEvents = setOf("response.created", "response.in_progress", "response.completed")
    }
}

/** Longest credential prefix at the visible boundary, including an unfinished generic marker. */
private class CredentialPrefix(text: String, private val ignoreCase: Boolean = false) {
    private val pattern = if (ignoreCase) text.lowercase() else text
    private val border = IntArray(pattern.length).also { points ->
        var n = 0
        for (i in 1 until pattern.length) {
            while (n > 0 && pattern[n] != pattern[i]) n = points[n - 1]
            if (pattern[n] == pattern[i]) n++
            points[i] = n
        }
    }

    fun markMatches(value: String, marks: IntArray): Int {
        var n = 0
        for (i in value.indices) {
            while (n > 0 && pattern[n] != value[i]) n = border[n - 1]
            if (pattern[n] != value[i]) continue
            if (++n == pattern.length) {
                marks[i + 1 - n]++
                marks[i + 1]--
                n = border[n - 1]
            }
        }
        return n
    }

    fun suffixLength(value: String): Int {
        var n = 0
        // Only a suffix as long as the pattern can match; never scan the rest of the response.
        for (i in (value.length - pattern.length).coerceAtLeast(0) until value.length) {
            val ch = if (ignoreCase) value[i].lowercaseChar() else value[i]
            while (n > 0 && (n == pattern.length || pattern[n] != ch)) n = border[n - 1]
            if (pattern[n] == ch) n++
        }
        return n
    }
}
