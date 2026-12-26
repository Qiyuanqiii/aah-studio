package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProjectWorkflowTextReceiptTest {
    private val source = "开始\r\n" + "中文\\\"\t🦉".repeat(1234) + "\r断行\r\n" + "资料✨".repeat(2500) + "\n末尾"
    private val cursor = Regex("""\[Continues\. Use (?:read_project_lines with )?first_line=(\d+) and first_column=(\d+)\]$""")

    // The cursor is expressed as physical lines and UTF-16 columns, not indices into the numbered receipt.
    private fun offset(text: String, position: ProjectTextPosition): Int {
        val breaks = Regex("""\r\n|\r|\n""").findAll(text).map { it.range.last + 1 }.toList()
        return (if (position.line == 1) 0 else breaks[position.line - 2]) + position.column - 1
    }

    private fun verifyWorkflow(initialTool: String) = runBlocking {
        var first = ProjectTextPosition()
        var name = initialTool
        var calls = 0
        var reconstructedUnits = 0
        val answer = runStudioWorkflow("fixture", setOf("read_file", "read_project_lines"), { tool, args ->
            calls++
            assertEquals(name, tool)
            assertEquals("notes.md", args.getValue("path").jsonPrimitive.content)
            if (tool == "read_project_lines") {
                assertEquals(first.line, args.getValue("first_line").jsonPrimitive.int)
                assertEquals(first.column, args.getValue("first_column").jsonPrimitive.int)
            }
            val numbered = tool == "read_project_lines"
            val page = ProjectTextReader(source.byteInputStream()).use {
                it.readPage(first, if (numbered) 10_000 else 12_000, if (numbered) 100 else Int.MAX_VALUE)
            }
            page.projectTextReceipt(first, numbered, workflow = true)
        }) { _, input ->
            val result = input.getValue("results").jsonArray.singleOrNull()?.jsonObject
            if (result != null) {
                assertTrue(result.getValue("success").jsonPrimitive.boolean)
                assertFalse("workflow trimmed a cursor or its source text", result.getValue("truncated").jsonPrimitive.boolean)
                val text = result.getValue("text").jsonPrimitive.content
                val nestedBytes = JsonPrimitive(text).toString().toByteArray().size - 2
                assertTrue("encoded bytes=$nestedBytes", nestedBytes <= 12 * 1024)
                val marker = cursor.find(text)
                val next = marker?.let { ProjectTextPosition(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
                val start = offset(source, first)
                val end = next?.let { offset(source, it) } ?: source.length
                assertEquals(reconstructedUnits, start)
                assertTrue(end > start)
                assertFalse(source.getOrNull(end)?.isLowSurrogate() == true)
                assertFalse(end < source.length && source[end] == '\n' && source[end - 1] == '\r')
                val fragment = source.substring(start, end)
                if (name == "read_file") {
                    assertEquals(fragment, if (marker == null) text else text.substring(0, marker.range.first).removeSuffix("\n"))
                } else {
                    val actual = if (marker == null) text else text.substring(0, marker.range.first)
                    val lines = fragment.split(Regex("""\r\n|\r|\n""")).let { if (fragment.last() in "\r\n") it.dropLast(1) else it }
                    assertEquals(lines.mapIndexed { idx, line ->
                        val col = if (idx == 0 && first.column > 1) ":${first.column}" else ""
                        "${first.line + idx}$col $line\n"
                    }.joinToString(""), actual)
                }
                reconstructedUnits = end
                if (next == null) return@runStudioWorkflow """{"done":true}"""
                first = next
                name = "read_project_lines"
            }
            val args = buildJsonObject {
                put("path", "notes.md")
                if (name == "read_project_lines") {
                    put("first_line", first.line); put("first_column", first.column)
                }
            }
            """{"calls":[{"name":"$name","arguments":$args}]}"""
        }
        assertEquals("true", answer)
        assertEquals(source.length, reconstructedUnits)
        assertTrue(calls in 2..12)
    }

    @Test fun workflowStartingWithUnnumberedReadSurvivesActualJsonBudget() = verifyWorkflow("read_file")

    @Test fun workflowStartingWithNumberedReadSurvivesActualJsonBudget() = verifyWorkflow("read_project_lines")

    @Test fun directReadsKeepOriginalPagesAndSmallNestedReadsDoNotSplitPairs() {
        for (numbered in listOf(false, true)) {
            val limit = if (numbered) 10_000 else 12_000
            val first = ProjectTextPosition()
            val page = ProjectTextReader(source.byteInputStream()).use { it.readPage(first, limit, 100) }
            val direct = page.projectTextReceipt(first, numbered, workflow = false)
            assertEquals(limit, offset(source, requireNotNull(page.next)))
            assertTrue(direct.endsWith("first_line=${page.next.line} and first_column=${page.next.column}]"))
            assertNotEquals(direct, page.projectTextReceipt(first, numbered, workflow = true))
            for (small in listOf("🦉", "\r\n", "\"", "文")) {
                val fragment = ProjectTextReader(small.byteInputStream()).use { it.readPage(first, 1, 1) }
                assertNull(fragment.next)
                assertEquals(small, fragment.content)
                assertEquals(fragment.projectTextReceipt(first, numbered, false), fragment.projectTextReceipt(first, numbered, true))
            }
        }
    }
}
