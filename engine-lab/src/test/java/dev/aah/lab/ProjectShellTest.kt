package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectShellTest {
    @Test fun acceptsTheWholeInputAt48KiBAndRejectsOneExtraByteWithReadAlternatives() {
        val html = "<html>\n" + "中".repeat(16_379) + "\n</html>"
        assertEquals(48 * 1024, html.toByteArray().size)
        requireProjectScriptInput(html)

        val failure = assertThrows(IllegalArgumentException::class.java) { requireProjectScriptInput(html + "\n") }
        val message = failure.message.orEmpty()
        assertTrue("48 KiB" in message && "未运行脚本" in message)
        assertTrue("search_project" in message && "read_project_lines" in message)
        assertTrue("first_line" in message && "first_column" in message)
        assertTrue("<html>" !in message)
    }
}
