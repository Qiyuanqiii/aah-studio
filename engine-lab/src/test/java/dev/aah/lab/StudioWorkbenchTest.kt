package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class StudioWorkbenchTest {
    private val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree/demo", "https://model.test", "model")

    @Test fun approvalTimeoutKeepsConfirmedSvgAheadOfOtherFiles() {
        val record = StudioTaskRecord(scope, "Animate", status = StudioTaskStatus.CANCELLED)
        val unrelated = (1..9).map { "icon-$it.svg" }
        val files = studioFiles(record, listOf("App.kt", "motion.SVG"), unrelated + "motion.SVG")
        assertEquals("motion.SVG", files.featured)
        assertEquals(listOf("motion.SVG", "App.kt"), files.taskFiles)
        assertEquals(unrelated, files.otherPreviews)
    }

    @Test fun inheritedDeliveryNeverBecomesANewTurnOutput() {
        val first = StudioTaskRecord(scope, "create", changeId = "first", delivery = buildJsonObject {
            put("change_id", "first")
            put("files", JsonArray(listOf(JsonPrimitive("a.svg"))))
        }).complete("ok", scope)
        assertEquals(listOf("a.svg"), studioFiles(first, listOf("a.svg"), listOf("a.svg")).taskFiles)
        assertEquals("a.svg", studioFiles(first, emptyList(), emptyList()).featured)
        val undone = studioFiles(first, null, listOf("a.svg"))
        assertTrue(undone.taskFiles.isEmpty())
        assertEquals(listOf("a.svg"), undone.otherPreviews)
        val next = first.forNext("read", scope, false)
        val files = studioFiles(next, emptyList(), listOf("a.svg"))
        assertNull(files.featured)
        assertEquals(listOf("a.svg"), files.otherPreviews)
        assertTrue(studioFiles(null, emptyList(), listOf("other.svg")).taskFiles.isEmpty())
    }

    @Test fun htmlAndHtmShareThePreviewListWithoutPromotingArbitraryTextOrArchives() {
        val record = StudioTaskRecord(scope, "Animate", status = StudioTaskStatus.CANCELLED)
        val files = studioFiles(record, listOf("Main.kt", "assets/flight.HTML"),
            listOf("support.HTm", "assets/flight.HTML", "fixture.html.zip", "raw.txt", "still.SvG"))
        assertEquals("assets/flight.HTML", files.featured)
        assertEquals(listOf("assets/flight.HTML", "Main.kt"), files.taskFiles)
        assertEquals(listOf("support.HTm", "still.SvG"), files.otherPreviews)
    }

    @Test fun codeBlocksPreserveIndentationAndDoNotInterpretInlineFormatting() {
        val code = "    val name = \"**raw**\""
        assertEquals(listOf(ReplyBlock("示例", false), ReplyBlock(code, true, "kt"), ReplyBlock("完成", false)),
            replyBlocks("示例\n```kt\n$code\n```\n完成"))
        assertEquals(code, replyBlocks("```\n$code").single().content)
    }

    @Test fun highlightingLeavesSourceOffsetsAndCrLfAlone() {
        val source = "val name = \"Studio\" // ok\r\n"
        val result = highlightedCode(source, Color.Blue, Color.Red, Color.Gray)
        assertEquals(source, result.text)
        assertEquals(listOf("val", "\"Studio\"", "// ok\r"), result.spanStyles.map { source.substring(it.start, it.end) })
    }

    @Test fun indentSelectionKeepsDirectionAndExcludesNextLineAtBoundary() {
        val source = TextFieldValue("a\nb\nc", TextRange(4, 0))
        val change = indentCode(source, false)
        assertEquals("    a\n    b\nc", change.text)
        assertTrue(change.selection.reversed)
        assertEquals(source, indentCode(change, true))
        assertEquals("x", indentCode(TextFieldValue("\tx"), true).text)
        assertEquals(TextRange(4), indentCode(TextFieldValue(""), false).selection)
    }
}
