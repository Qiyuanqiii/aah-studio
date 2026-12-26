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

    fun displayLine(index: Int): String {
        val start = starts.get(index)
        val end = starts.get(index + 1)
        return when (text[end - 1]) {
            '\r' -> text.substring(start, end - 1) + "␍"
            '\n' -> if (end - start >= 2 && text[end - 2] == '\r') text.substring(start, end - 2) + "␍␊"
                else text.substring(start, end - 1)
            else -> text.substring(start, end) + " ⟨无行尾换行⟩"
        }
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
