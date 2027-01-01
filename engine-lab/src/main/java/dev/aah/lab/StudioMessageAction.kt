package dev.aah.lab

internal const val STUDIO_PREVIEW_CHARS = 12_000

// A summary at the activity's cutoff may be truncated. A completed model turn must
// always use its matching display record, even when the checkpoint looks short.
internal fun studioActionMessage(
    preview: String, fromUser: Boolean, fullText: String?, awaitingRecord: Boolean = false,
): StudioMessage? {
    val body = fullText ?: preview.takeUnless { awaitingRecord || it.length >= STUDIO_PREVIEW_CHARS } ?: return null
    return StudioMessage(redactTaskText(body), fromUser)
}

internal data class StudioMessage(
    val text: String, val fromUser: Boolean,
    // Local provenance for a quote draft only. Never append IDs to the model input.
    val sourceTurn: String? = null, val isSelection: Boolean = false,
) {
    val isExcerpt get() = text.length > QUOTE_LIMIT
    // Android clipboard and chooser transactions must never silently receive just the preview.
    val transferText get() = text.takeIf { it.length <= 100_000 }

    // A large response must leave room for the follow-up. The preview shows the exact excerpt.
    fun asQuote(): StudioMessage {
        val safe = redactTaskText(text).ifBlank { "" }
        if (safe.length <= QUOTE_LIMIT) return copy(text = safe)
        val prefix = safe.take(QUOTE_LIMIT).trimEnd { it.isHighSurrogate() }
        return copy(text = prefix + "\n…（仅引用前段）")
    }

    // The caller supplies only the selected, displayed range (already redacted before rendering).
    // Do not trim whitespace/code indentation or silently turn an oversized selection into a different quote.
    fun selectedQuote(selection: String): StudioMessage? = if (selection.length !in 1..QUOTE_LIMIT || selection.isBlank())
        null else redactTaskText(selection).takeIf { it.length <= QUOTE_LIMIT }?.let { copy(text = it, isSelection = true) }

    fun suggestedTitle(): String {
        val first = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
        return first.take(36).trimEnd { it.isHighSurrogate() }
    }
}

internal const val QUOTE_LIMIT = 2048

// Both engines accept a plain text instruction. Keep the user's question first so it also
// remains the title of a new conversation. Mark every quoted line, including embedded blank lines.
internal fun studioInstruction(draft: String, quote: StudioMessage?): String {
    val question = draft.trim()
    if (question.isEmpty() || quote == null) return question
    val author = if (quote.fromUser) "我之前的消息" else " AAH 的回复"
    val block = quote.text.lineSequence().joinToString("\n") { "> $it" }
    return "$question\n\n引用$author（仅作上下文）：\n$block"
}
