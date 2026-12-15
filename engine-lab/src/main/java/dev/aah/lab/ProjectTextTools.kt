package dev.aah.lab

internal const val PROJECT_PAGE_LINES = 100
internal const val PROJECT_PAGE_CHARS = 10_000

internal fun checkProjectPageLimits(maxLines: Int, maxChars: Int) {
    require(maxLines in 1..PROJECT_PAGE_LINES) { "max_lines 须在 1 至 $PROJECT_PAGE_LINES 之间" }
    require(maxChars in 1..PROJECT_PAGE_CHARS) { "max_chars 须在 1 至 $PROJECT_PAGE_CHARS 之间" }
}

/** Keep exact, unique matching. Report positions, never an unsolicited copy of the file. */
internal fun uniqueProjectMatch(path: String, text: String, old: String): Int {
    require(old.isNotEmpty()) { "请提供要替换的原文" }
    val first = text.indexOf(old)
    require(first >= 0) {
        val lineBreaks = if ('\n' in old && "\r\n" in text) "文件含 CRLF 换行。" else ""
        "$path 未找到完全匹配的原文，未写入。$lineBreaks" +
            "请重新读取目标片段，核对空白和换行后再替换，勿包含显示行号。"
    }
    // Starting one UTF-16 unit later also detects overlapping matches (e.g. aaa in aaaa).
    val second = text.indexOf(old, first + 1)
    require(second < 0) {
        "$path 原文在 ${text.matchPosition(first)} 和 ${text.matchPosition(second)} 等多处匹配，未写入。" +
            "请用 read_project_lines 核对位置，并加入相邻原文使匹配唯一。"
    }
    return first
}

private fun String.matchPosition(offset: Int): String {
    var line = 1
    var start = 0
    // The LF of CRLF cannot be addressed separately by read_project_lines.
    val target = if (offset > 0 && this[offset] == '\n' && this[offset - 1] == '\r') offset - 1 else offset
    for (i in 0 until target) {
        when (this[i]) {
            '\r' -> { line++; start = i + 1 }
            '\n' -> {
                if (i == 0 || this[i - 1] != '\r') line++
                start = i + 1
            }
        }
    }
    return "first_line=$line first_column=${target - start + 1}"
}
