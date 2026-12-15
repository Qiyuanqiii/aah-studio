package dev.aah.lab

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuLogcatTest {
    @Test fun parsesThreadTimeRecordsAndIgnoresOtherLines() {
        val record = ShizukuLogScope.parse("12-31 23:59:58.123  4321  8765 E MyTag: boom happened")
        assertEquals(4321, record?.pid)
        assertEquals(ShizukuLogEntry("12-31 23:59:58.123", "E", "MyTag", "boom happened"), record?.entry)
        assertNull(ShizukuLogScope.parse("--------- beginning of main"))
        assertNull(ShizukuLogScope.parse("    at com.example.Main.run(Main.kt:10)"))
    }

    @Test fun keepsOnlyTheTargetProcess() {
        val window = ShizukuLogWindow(4321, 10, SHIZUKU_LOG_MAX_BYTES)
        window.add(line(1234, "System", "unrelated system log"))
        window.add(line(4321, "Mine", "first"))
        window.add(line(4321, "Mine", "second"))
        val page = window.page()
        assertEquals(4321, page.pid)
        assertEquals(listOf("first", "second"), page.entries.map(ShizukuLogEntry::message))
        assertFalse(page.truncated)
    }

    @Test fun appendsContinuationLinesToTheirOwnRecordOnly() {
        val window = ShizukuLogWindow(7, 10, SHIZUKU_LOG_MAX_BYTES)
        window.add(line(7, "Mine", "java.lang.IllegalStateException: boom"))
        window.add("    at com.example.Main.run(Main.kt:10)")
        window.add(line(1234, "System", "unrelated"))
        window.add("    at com.example.Other.run(Other.kt:1)")
        val page = window.page()
        assertEquals(1, page.entries.size)
        assertEquals(
            "java.lang.IllegalStateException: boom\n    at com.example.Main.run(Main.kt:10)",
            page.entries.single().message,
        )
        assertFalse(page.truncated)
    }

    @Test fun keepsTheNewestLinesInsideTheLineBudget() {
        val window = ShizukuLogWindow(7, 3, SHIZUKU_LOG_MAX_BYTES)
        for (index in 1..5) window.add(line(7, "Mine", "message $index"))
        val page = window.page()
        assertEquals(listOf("message 3", "message 4", "message 5"), page.entries.map(ShizukuLogEntry::message))
        assertTrue(page.truncated)
    }

    @Test fun keepsTheNewestLinesInsideTheByteBudget() {
        val window = ShizukuLogWindow(7, SHIZUKU_LOG_MAX_LINES, 200)
        for (index in 1..10) window.add(line(7, "Tag", "message %02d".format(index)))
        val page = window.page()
        // Every record costs 18 time + 1 level + 3 tag + 10 message bytes, so six fit into 200.
        assertEquals((5..10).map { "message %02d".format(it) }, page.entries.map(ShizukuLogEntry::message))
        assertTrue(page.truncated)
    }

    @Test fun marksASingleOversizedRecordAsTruncated() {
        val window = ShizukuLogWindow(7, SHIZUKU_LOG_MAX_LINES, 1)
        window.add(line(7, "Tag", "first"))
        window.add(line(7, "Tag", "second"))
        val page = window.page()
        assertEquals(listOf("second"), page.entries.map(ShizukuLogEntry::message))
        assertTrue(page.truncated)
    }

    @Test fun rejectsInvalidPackagesAndLimits() {
        assertEquals("dev.example.qa", ShizukuFileScope.targetPackage("dev.example.qa"))
        for (rejected in listOf("com", "../dev.example.qa", "dev.example.qa;logcat", "dev.example.qa\n", "")) {
            assertThrows(rejected, IllegalArgumentException::class.java) { ShizukuFileScope.targetPackage(rejected) }
        }
        assertThrows(IllegalArgumentException::class.java) { ShizukuLogScope.maxLines(0) }
        assertThrows(IllegalArgumentException::class.java) { ShizukuLogScope.maxLines(SHIZUKU_LOG_MAX_LINES + 1) }
        assertThrows(IllegalArgumentException::class.java) { ShizukuLogScope.maxBytes(0) }
        assertThrows(IllegalArgumentException::class.java) { ShizukuLogScope.maxBytes(SHIZUKU_LOG_MAX_BYTES + 1) }
    }

    @Test fun explainsHowToEnableLogReadingInsteadOfFailingSilently() {
        for (status in ShizukuFilesStatus.entries) {
            val guidance = shizukuLogGuidance(status)
            if (status == ShizukuFilesStatus.READY) assertEquals("", guidance)
            else assertTrue(status.name, guidance.isNotBlank() && "Shizuku" in guidance)
        }
    }

    @Test fun logRequestSurvivesTheCompatibilityTransport() {
        val request = ShizukuFileRequest(
            ShizukuFileAction.LOGCAT, "dev.example.qa", "", pid = 4321, maxLines = 120, maxBytes = 4096,
        )
        val packet = ByteArrayOutputStream()
        DataOutputStream(packet).use(request::send)
        val decoded = DataInputStream(ByteArrayInputStream(packet.toByteArray())).use { ShizukuFileRequest.receive(it) }
        assertEquals(request, decoded)
    }

    @Test fun logReadingToolTakesOnePackageAndAnOptionalLineLimit() {
        val tool = EngineSession.targetLogsTool { "[]" }
        assertEquals("read_target_logs", tool.name)
        val schema = tool.inputSchema
        assertEquals(JsonPrimitive("object"), schema["type"])
        assertEquals(setOf("package_name", "max_lines"), (schema["properties"] as JsonObject).keys)
        assertEquals(listOf(JsonPrimitive("package_name")), (schema["required"] as JsonArray).toList())
        assertEquals(JsonPrimitive("string"), (schema["properties"] as JsonObject)["package_name"]?.let { (it as JsonObject)["type"] })
    }

    @Test fun logReadingNeedsApprovalOutsideFullMode() {
        val args = JsonObject(emptyMap())
        for (mode in listOf(ApprovalMode.REQUEST, ApprovalMode.AUTO)) {
            assertEquals(mode.name, ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(mode, "read_target_logs", args))
        }
        assertEquals(ApprovalDecision.ALLOW, ToolApprovalPolicy.evaluate(ApprovalMode.FULL, "read_target_logs", args))
    }

    private fun line(pid: Int, tag: String, message: String) = "12-31 23:59:58.123  $pid  $pid I $tag: $message"
}
