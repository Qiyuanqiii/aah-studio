package dev.aah.lab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class DraftBoxEntry(
    val key: String, val sessionId: String?, val title: String, val text: String, val quote: StudioMessage?,
) {
    fun matches(term: String) = title.contains(term, ignoreCase = true) || text.contains(term, ignoreCase = true) ||
        quote?.text?.contains(term, ignoreCase = true) == true
}

// Task rows are only candidates. Resolve each draft's current owner before showing it outside recent history.
internal suspend fun StudioDrafts.draftSessions(
    scope: StudioTaskScope, recent: List<StudioTaskSummary>, records: List<StudioTaskRecord>,
    onReadError: (Exception) -> Unit = { throw it }, resolve: (String) -> StudioTaskSummary?,
): List<StudioTaskSummary> {
    val namespace = scope.draftNamespace()
    val seen = recent.mapTo(hashSetOf()) { it.sessionId }
    val archived = mutableListOf<StudioTaskSummary>()
    val context = currentCoroutineContext()
    for (record in records) {
        context.ensureActive()
        val id = record.sessionId
        if (record.scope != scope || !seen.add(id)) continue
        try {
            val key = draftKey(namespace, id)
            if (has(key) && !this[key].empty) resolve(id)?.let { archived += it }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { onReadError(failure) }
    }
    context.ensureActive()
    return recent + archived.sortedByDescending { it.updatedAtMillis }
}

// Only enumerate resumable sessions from this history, plus its unsent new conversation.
// The inbox has no separate index or persisted copies of the draft bodies.
internal fun StudioDrafts.entriesFor(
    namespace: String, sessions: List<StudioTaskSummary>, onReadError: (Exception) -> Unit = { throw it },
): List<DraftBoxEntry> {
    fun entry(id: String?, title: String): DraftBoxEntry? {
        val key = draftKey(namespace, id)
        val draft = try {
            this[key]
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { onReadError(failure); return null }
        if (draft.empty) return null
        val quote = draft.quote?.let { it.copy(text = redactTaskText(it.text)) }
        return DraftBoxEntry(key, id, redactTaskText(title), redactTaskText(draft.text), quote)
    }
    return buildList {
        entry(null, "新对话")?.let { add(it) }
        sessions.forEach { session -> entry(session.sessionId, session.task)?.let { add(it) } }
    }
}

// The badge, new-conversation action, history row markers and inbox all describe this same read.
internal data class DraftBoxSnapshot(val entries: List<DraftBoxEntry>, val readFailure: Exception?) {
    val count get() = entries.size
    private val sessionIds = entries.mapTo(hashSetOf()) { it.sessionId }
    fun hasDraft(id: String?) = id in sessionIds
    fun without(key: String) = copy(entries = entries.filterNot { it.key == key })
}

internal suspend fun StudioDrafts.loadDraftBox(
    scope: StudioTaskScope, recent: List<StudioTaskSummary>, records: List<StudioTaskRecord>,
    resolve: (String) -> StudioTaskSummary?,
): DraftBoxSnapshot {
    var problem: Exception? = null
    fun noteFailure(failure: Exception) { if (problem == null) problem = failure }
    val candidates = try {
        draftSessions(scope, recent, records, ::noteFailure, resolve)
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Exception) {
        // A failure enumerating the archive as a whole must not hide the new or recent drafts.
        noteFailure(failure)
        recent
    }
    val entries = entriesFor(scope.draftNamespace(), candidates, ::noteFailure)
    return DraftBoxSnapshot(entries, problem)
}

internal fun StudioDrafts.restoreIfEmpty(key: String, draft: StudioDraft): Boolean {
    if (has(key)) return false
    this[key] = draft
    flush()
    return true
}
