package dev.aah.lab

internal data class DraftBoxEntry(
    val key: String, val sessionId: String?, val title: String, val text: String, val quote: StudioMessage?,
) {
    fun matches(term: String) = title.contains(term, ignoreCase = true) || text.contains(term, ignoreCase = true) ||
        quote?.text?.contains(term, ignoreCase = true) == true
}

// Only enumerate resumable sessions from this history, plus its unsent new conversation.
// The inbox has no separate index or persisted copies of the draft bodies.
internal fun StudioDrafts.entriesFor(
    namespace: String, sessions: List<StudioTaskSummary>,
): List<DraftBoxEntry> {
    fun entry(id: String?, title: String): DraftBoxEntry? {
        val key = draftKey(namespace, id)
        val draft = this[key]
        if (draft.empty) return null
        val quote = draft.quote?.let { it.copy(text = redactTaskText(it.text)) }
        return DraftBoxEntry(key, id, redactTaskText(title), redactTaskText(draft.text), quote)
    }
    return buildList {
        entry(null, "新对话")?.let { add(it) }
        sessions.forEach { session -> entry(session.sessionId, session.task)?.let { add(it) } }
    }
}

internal fun StudioDrafts.restoreIfEmpty(key: String, draft: StudioDraft): Boolean {
    if (has(key)) return false
    this[key] = draft
    flush()
    return true
}
