package dev.aah.lab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class ProjectTextToolsTest {
    private val args = buildJsonObject { put("path", "app/src/main/assets/demo.html"); put("first_line", 2) }

    @Test fun boundedReadsReachTheOrdinaryDispatcherWithoutChangingLegacyCalls() = runBlocking {
        val approvals = mutableListOf<String>()
        val dispatch = EngineSession.workflowDispatch(TaskMode.PROJECT, object : SampleTools {
            override fun readProjectLines(path: String, firstLine: Int, firstColumn: Int, maxLines: Int, maxChars: Int) =
                "$path:$firstLine:$firstColumn:$maxLines:$maxChars"
        }, false, false, emptyList(), ProjectToolCoordinator().actor(), {}, { _, _, _ -> }, authorize = { name, _ -> approvals += name })

        val tool = "read_project_lines"
        assertEquals("app/src/main/assets/demo.html:2:1:100:10000", dispatch(tool, args))
        val short = buildJsonObject {
            args.forEach { (key, value) -> put(key, value) }
            put("first_column", 7); put("max_lines", 2); put("max_chars", 50)
        }
        assertEquals("app/src/main/assets/demo.html:2:7:2:50", dispatch(tool, short))
        for ((key, value) in listOf("max_lines" to 0, "max_lines" to 101, "max_chars" to -1, "max_chars" to 10001)) {
            val error = runCatching { dispatch(tool, JsonObject(args + (key to JsonPrimitive(value)))) }.exceptionOrNull()
            assertTrue(error is WorkflowToolFailure && key in error.message.orEmpty())
        }
        val wrongType = JsonObject(args + ("max_lines" to JsonPrimitive("1")))
        assertTrue(runCatching { dispatch(tool, wrongType) }.exceptionOrNull() is WorkflowToolFailure)
        assertEquals(listOf(tool, tool), approvals)
    }

    @Test fun omittedLimitsStillCallTheThreeArgumentImplementation() {
        val legacy = object : SampleTools {
            override fun readProjectLines(path: String, firstLine: Int, firstColumn: Int) = "$firstLine:$firstColumn"
        }
        assertEquals("4:2", legacy.readProjectLines("note", 4, 2, PROJECT_PAGE_LINES, PROJECT_PAGE_CHARS))
    }

    @Test fun replacementRequiresOneExactMatchAndExplainsHowToRecover() {
        val text = "private context\r\n🐾aaaa\rnext"
        val duplicate = assertThrows(IllegalArgumentException::class.java) { uniqueProjectMatch("file", text, "aaa") }
        assertTrue(duplicate.message.orEmpty().contains("first_line=2 first_column=3"))
        assertTrue(duplicate.message.orEmpty().contains("first_line=2 first_column=4"))
        assertFalse(duplicate.message.orEmpty().contains("private context"))
        val mismatch = assertThrows(IllegalArgumentException::class.java) { uniqueProjectMatch("file", text, "context\n🐾") }
        assertTrue("未找到" in mismatch.message.orEmpty() && "CRLF" in mismatch.message.orEmpty())
        assertEquals(text.indexOf("aaaa"), uniqueProjectMatch("file", text, "aaaa"))
    }
}
