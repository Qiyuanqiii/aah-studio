package dev.aah.lab

import org.eclipse.jgit.diff.HistogramDiff
import org.eclipse.jgit.diff.Sequence
import org.eclipse.jgit.diff.SequenceComparator
import org.eclipse.jgit.util.IntList

internal class LineDiff(old: String, new: String) {
    val before = ProjectDiffLines(old)
    val after = ProjectDiffLines(new)
    val edits = HistogramDiff().apply { setFallbackAlgorithm(null) }.diff(ProjectDiffLines.Comparator, before, after)
}

/** Keep the selectable source intact, including whitespace. Only the hint is abbreviated. */
internal data class ProjectDiffLine(val content: String, val ending: String) {
    val trailingSpaces: Int
    val trailingTabs: Int
    val trailingPreview: String

    init {
        var spaces = 0
        var tabs = 0
        for (i in content.indices.reversed()) {
            when (content[i]) {
                ' ' -> spaces++
                '\t' -> tabs++
                else -> break
            }
        }
        trailingSpaces = spaces
        trailingTabs = tabs
        val count = spaces + tabs
        val start = content.length - count
        val sample = when {
            count == 0 -> ""
            count <= 16 -> content.substring(start)
            else -> content.substring(start, start + 8) + "…" + content.takeLast(8)
        }
        trailingPreview = sample.replace(' ', '·').replace('\t', '→')
    }
}

/** UTF-16 offsets of physical lines. A line includes its terminator, so newline-only edits remain visible. */
internal class ProjectDiffLines(private val text: String) : Sequence() {
    private val starts = IntList().apply {
        add(0)
        var offset = 0
        while (offset < text.length) {
            when (text[offset++]) {
                '\r' -> {
                    if (offset < text.length && text[offset] == '\n') offset++
                    add(offset)
                }
                '\n' -> add(offset)
            }
        }
        if (get(size() - 1) != text.length) add(text.length)
    }

    override fun size() = starts.size() - 1

    fun displayLine(index: Int): ProjectDiffLine {
        val start = starts.get(index)
        val end = starts.get(index + 1)
        val ending = when (text[end - 1]) {
            '\r' -> "\r"
            '\n' -> if (end - start >= 2 && text[end - 2] == '\r') "\r\n" else "\n"
            else -> ""
        }
        return ProjectDiffLine(text.substring(start, end - ending.length), ending)
    }

    companion object Comparator : SequenceComparator<ProjectDiffLines>() {
        override fun equals(a: ProjectDiffLines, ai: Int, b: ProjectDiffLines, bi: Int): Boolean {
            val start = a.starts.get(ai)
            val length = a.starts.get(ai + 1) - start
            val other = b.starts.get(bi)
            return length == b.starts.get(bi + 1) - other && a.text.regionMatches(start, b.text, other, length)
        }

        override fun hash(seq: ProjectDiffLines, ptr: Int): Int {
            var hash = 1
            for (i in seq.starts.get(ptr) until seq.starts.get(ptr + 1)) hash = 31 * hash + seq.text[i].code
            return hash
        }
    }
}
