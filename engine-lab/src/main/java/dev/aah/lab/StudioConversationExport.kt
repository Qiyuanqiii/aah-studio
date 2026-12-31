package dev.aah.lab

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class StudioExportFormat(val label: String, val extension: String, val mime: String) {
    MARKDOWN("Markdown", "md", "text/markdown"),
    TEXT("纯文本", "txt", "text/plain"),
}

private val unsafeFileChars = Regex("""[\\/:*?"<>|\p{Cc}\p{Cf}]+""")

internal fun conversationFileName(title: String, format: StudioExportFormat): String {
    val stem = unsafeFileChars.replace(redactTaskText(title), "_").trim(' ', '.', '_')
        .take(64).trimEnd { it.isHighSurrogate() || it == ' ' || it == '.' }.ifBlank { "AAH 对话" }
    return "$stem.${format.extension}"
}

// A reply can finish without changing its turn ID. Pin the exported fields and the
// link to the preceding page without keeping the whole conversation in memory.
internal data class StudioExportPage(val newest: String, val digest: String)

private fun StudioConversationPage.exportDigest() = studioDigest(buildString {
    appendLine(before?.let(::studioDigest))
    for (turn in turns) {
        appendLine(studioDigest(turn.changeId))
        appendLine(studioDigest(turn.task))
        appendLine(turn.status.name)
        appendLine(turn.reply?.let(::studioDigest))
    }
})

internal class StudioConversationExport(
    val title: String,
    val turns: Int,
    val missingReplies: Int,
    private val pages: List<StudioExportPage>,
    val updatedAtMillis: Long,
    private val read: (String) -> StudioConversationPage,
) {
    val head get() = pages.first().newest
    val revision = studioDigest(studioDigest(title) + pages.joinToString("") { it.digest })

    suspend fun writeTo(output: Appendable, format: StudioExportFormat) {
        val markdown = format == StudioExportFormat.MARKDOWN
        output.append(if (markdown) "# " else "").appendLine(title)
        var number = 0
        for (ref in pages.asReversed()) {
            currentCoroutineContext().ensureActive()
            val page = read(ref.newest)
            check(page.exportDigest() == ref.digest) { "对话记录已变化，请重新导出" }
            for (turn in page.turns) {
                currentCoroutineContext().ensureActive()
                number++
                if (number > 1) output.appendLine().appendLine(if (markdown) "---" else "────────────")
                output.appendLine().appendLine(if (markdown) "## $number · 我" else "[$number] 我")
                output.appendLine().appendLine(redactTaskText(turn.task))
                output.appendLine().appendLine(if (markdown) "## AAH" else "AAH")
                val body = turn.reply?.let { redactTaskText(it) } ?: when (turn.status) {
                    StudioTaskStatus.RUNNING -> "（回复尚未完成）"
                    StudioTaskStatus.CANCELLED -> "（任务已取消）"
                    StudioTaskStatus.FAILED -> "（任务失败）"
                    StudioTaskStatus.INTERRUPTED -> "（任务已中断）"
                    StudioTaskStatus.COMPLETED -> "（未找到已保存的回复）"
                }
                output.appendLine().appendLine(body)
            }
        }
    }
}

internal suspend fun StudioTaskStore.conversationExport(
    scope: StudioTaskScope, session: StudioTaskSummary,
): StudioConversationExport {
    val id = session.sessionId
    // Never use model context, task logs, attachment data or live draft text as a fallback.
    val head = checkNotNull(conversationHead(scope, id)) { "找不到这段对话" }
    fun read(cursor: String) = conversationPage(scope, id, before = cursor).also { page ->
        check(!page.incomplete && page.turns.lastOrNull()?.changeId == cursor) { "无法完整读取对话，请稍后重试" }
    }
    var cursor: String? = head.changeId
    val pages = mutableListOf<StudioExportPage>()
    val seen = mutableSetOf<String>()
    var missing = 0
    while (cursor != null) {
        currentCoroutineContext().ensureActive()
        val page = read(cursor)
        check(page.turns.all { seen.add(it.changeId) }) { "无法完整读取对话，请稍后重试" }
        pages += StudioExportPage(cursor, page.exportDigest())
        missing += page.turns.count { it.reply == null }
        cursor = page.before
    }
    return StudioConversationExport(redactTaskText(head.title), seen.size, missing, pages,
        updatedAtMillis = head.updatedAtMillis, read = ::read)
}
