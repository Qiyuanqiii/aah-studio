package dev.aah.lab

// The directory and search tools have distinct cursor contracts: listings resume *after*
// a path, while searches resume *at* a position. A clipped display line is not a cursor.
internal fun ProjectFilePage.fileListReceipt(glob: String, workflow: Boolean): String =
    fitProjectIndexReceipt(files.size, workflow) { count ->
        val next = if (count == files.size) after else files[count - 1].path
        buildString {
            for (i in 0 until count) appendLine(files[i].path)
            if (next != null) append("[Continues. Use list_project_files with the same directory and glob and after=$next]")
            else if (glob.isNotEmpty() && files.isEmpty()) append("No matching files.")
        }
    }

internal fun ProjectSearchPage.searchReceipt(workflow: Boolean): String =
    fitProjectIndexReceipt(matches.size, workflow) { count ->
        // Resume at the first unreported matching line, not at the end of the storage scan.
        // Skips before it belong on this page; later skips will be observed after resumption.
        val omitted = matches.getOrNull(count)
        val cursor = if (omitted == null) next else ProjectSearchCursor(omitted.path, ProjectTextPosition(omitted.line))
        val skipped = omitted?.skippedBefore ?: skippedLongLines
        buildString {
            for (i in 0 until count) {
                val match = matches[i]
                appendLine("${match.path}:${match.line} ${match.preview}${match.columnHint}")
            }
            if (skipped > 0) appendLine("[Regex search skipped $skipped lines longer than 16384 characters on this page.]")
            if (cursor != null) append("[Continues. Use search_project with the same query, directory, regex, and glob and after=${cursor.encode()}]")
            else if (matches.isEmpty()) append("No matching lines.")
        }
    }

private inline fun fitProjectIndexReceipt(size: Int, workflow: Boolean, render: (Int) -> String): String {
    val full = render(size)
    if (!workflow || full.workflowResultText().length == full.length) return full
    // A legal 1024-character path, one bounded match preview and its complete cursor fit.
    // Include at least one entire row so following a cursor always advances.
    var low = 1
    var high = size - 1
    var best: String? = null
    while (low <= high) {
        val n = (low + high) / 2
        val page = render(n)
        if (page.workflowResultText().length == page.length) {
            best = page
            low = n + 1
        } else high = n - 1
    }
    return checkNotNull(best) { "工程索引记录超过工作流回执上限" }
}
