package dev.aah.lab

/** Keep the continuation cursor and all preceding source text together in a workflow result. */
internal fun ProjectTextPage.projectTextReceipt(first: ProjectTextPosition, numbered: Boolean, workflow: Boolean): String {
    fun render(text: String, cursor: ProjectTextPosition?): String = buildString {
        if (!numbered) {
            append(text)
            cursor?.let { append("\n[Continues. Use read_project_lines with first_line=${it.line} and first_column=${it.column}]") }
        } else {
            if (text.isNotEmpty()) {
                val lines = text.lines()
                for (index in 0 until if (text.last() in "\r\n") lines.lastIndex else lines.size) {
                    append(first.line + index)
                    if (index == 0 && first.column != 1) append(':').append(first.column)
                    append(' ').appendLine(lines[index])
                }
            }
            cursor?.let { append("[Continues. Use first_line=${it.line} and first_column=${it.column}]") }
        }
    }
    return if (workflow) fitWorkflowTextPage(first, ::render) else render(content, next)
}

internal fun ProjectTextPage.fitWorkflowTextPage(
    start: ProjectTextPosition, encode: (String, ProjectTextPosition?) -> String,
): String {
    val full = encode(content, next)
    if (full.workflowResultText().length == full.length) return full

    // Fit the entire nested JSON, including the new cursor. Re-page the same bytes in memory,
    // using the original reader's CRLF, surrogate pair and UTF-16 column rules without another SAF read.
    val bytes = content.toByteArray()
    var low = 1
    var high = content.lastIndex
    var best: String? = null
    while (low <= high) {
        val limit = (low + high) / 2
        val prefix = ProjectTextReader(bytes.inputStream()).use { it.readPage(ProjectTextPosition(), limit, Int.MAX_VALUE) }
        val cursor = prefix.next?.let {
            ProjectTextPosition(start.line + it.line - 1, if (it.line == 1) start.column + it.column - 1 else it.column)
        } ?: next
        val result = encode(prefix.content, cursor)
        if (result.workflowResultText().length == result.length) {
            best = result
            low = limit + 1
        } else high = limit - 1
    }
    return checkNotNull(best) { "文本超过工具回执上限" }
}
