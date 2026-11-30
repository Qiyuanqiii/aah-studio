package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidProjectTreeTest {
    private val path = "app/src/main/kotlin/example/Greeting.kt"

    @Test
    fun summaryShowsTheChangedLinesAndTheirPosition() {
        val before = "package example\nval text = \"Hello\"\nval id = 7"
        val after = "package example\nval text = \"你好\"\nval id = 7"

        assertEquals(
            "$path · 第 2 行\n- val text = \"Hello\"\n+ val text = \"你好\"",
            ProjectFileChange(path, before, after).summary,
        )
    }

    @Test
    fun summaryIncludesChangesLateInLongLines() {
        val prefix = "0123456789".repeat(30)
        val summary = ProjectFileChange(path, prefix + "original", prefix + "updated").summary

        assertTrue(summary.contains("original"))
        assertTrue(summary.contains("updated"))
        assertFalse(summary.contains(prefix))
    }

    @Test
    fun summaryKeepsTheStartOfShortLinesEvenWhenTheChangeIsAtTheEnd() {
        val prefix = "fun nextCount(current: Int): Int = current + "
        assertEquals(
            "$path · 第 1 行\n- ${prefix}1\n+ ${prefix}2",
            ProjectFileChange(path, "${prefix}1", "${prefix}2").summary,
        )
    }

    @Test
    fun summaryDistinguishesLineEndingChangesFromUnchangedContent() {
        val before = "one\r\ntwo\r\n"
        assertEquals("$path · 内容未变", ProjectFileChange(path, before, before).summary)
        assertEquals("$path · 已更新换行格式", ProjectFileChange(path, before, "one\ntwo\n").summary)
    }
}
