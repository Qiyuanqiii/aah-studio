package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioCodeFieldTest {
    @Test fun outdentKeepsEndInItsLineInEitherSelectionDirection() {
        val text = "header\n    A🚀\n    B\nfooter"
        val unindented = "header\nA🚀\nB\nfooter"
        val ranges = listOf(
            TextRange(11, 17) to TextRange(7, 11),
            TextRange(17, 11) to TextRange(11, 7),
        )
        for ((before, after) in ranges) {
            assertEquals(TextFieldValue(unindented, after), indentCode(TextFieldValue(text, before), remove = true))
        }
    }

    @Test fun outdentPreservesHalfOpenLineBoundaries() {
        val text = "    A\n    B"
        assertEquals(TextFieldValue("A\n    B", TextRange(0, 2)),
            indentCode(TextFieldValue(text, TextRange(4, 6)), remove = true))
        assertEquals(TextFieldValue("A\nB", TextRange(0, 2)),
            indentCode(TextFieldValue(text, TextRange(4, 10)), remove = true))
        assertEquals(TextFieldValue("A\nB", TextRange(0, 3)),
            indentCode(TextFieldValue(text, TextRange(4, 11)), remove = true))
    }

    @Test fun sparseIndexPreservesUtf16PositionsAtBlockAndNewlineBoundaries() {
        val testTexts = listOf("", "字🚀\r\n\r\n\n\tmore\r",
            ("x".repeat(511) + "\n").repeat(4), "x".repeat(510) + "🚀\r\n" + "\n".repeat(1024),
            "x".repeat(1930) + "终")
        for (text in testTexts) {
            val index = StudioCodeLines(text)
            assertEquals(text.count { it == '\n' }, index.lineBreaks)
            for (offset in 0..text.length) {
                assertEquals(StudioCodePosition(text.take(offset).count { it == '\n' },
                    offset - text.lastIndexOf('\n', offset - 1)), index.cursorAt(offset))
            }
        }
    }

    @Test fun gutterSkipsWrappedRowsButNumbersEmptyAndTrailingLines() {
        val text = "long line\r\n\n字🚀\n"
        val starts = intArrayOf(0, 2, 7, 11, 12, 15, text.length)
        val baselines = floatArrayOf(12f, 24f, 36f, 48f, 60f, 72f, 84f)
        val index = StudioCodeLines(text)
        fun actual(top: Float, bottom: Float) = buildList {
            forEachStudioGutterLabel(index, starts.size, 100, top, bottom, { baselines[it] }, { starts[it] }) { n, y ->
                add(n to y)
            }
        }
        for (top in -2..90) for (bottom in top..91 step 5) {
            val expected = buildList {
                var logical = 100
                for (i in starts.indices) {
                    if (baselines[i] > bottom) break
                    if (starts[i] > 0 && text[starts[i] - 1] != '\n') continue
                    if (baselines[i] >= top) add(logical to baselines[i])
                    logical++
                }
            }
            assertEquals("viewport $top–$bottom", expected, actual(top.toFloat(), bottom.toFloat()))
        }
        assertEquals(listOf(100 to 12f, 101 to 48f, 102 to 60f, 103 to 84f), actual(0f, 99f))
    }

    @Test fun bottomOfLargeGutterVisitsOnlyVisibleRowsPlusBinarySearch() {
        val index = StudioCodeLines("a\n".repeat(32_768))
        var baselines = 0
        var starts = 0
        val actual = buildList {
            forEachStudioGutterLabel(index, 32_769, 1, 32_760f, 32_768f,
                { baselines++; it.toFloat() }, { starts++; it * 2 }) { line, _ -> add(line) }
        }
        assertEquals((32_761..32_769).toList(), actual)
        assertTrue(baselines <= 26)
        assertEquals(9, starts)
    }

    @Test fun markupAndCodeColorsKeepOffsetsAndCutoff() {
        val code = "val name = \"🚀\" // guide\r\nfun q() = '字'"
        val markup = "<svg title=\"🚀\"><!-- note\nnext --></svg>"
        fun assertTokens(text: String, isMarkup: Boolean, expected: List<Pair<String, Color>>) {
            val annotated = highlightedCode(text, Color.Blue, Color.Red, Color.Gray, isMarkup)
            assertSame(text, annotated.text)
            assertEquals(expected, annotated.spanStyles.map { text.substring(it.start, it.end) to it.item.color })
        }
        assertTokens(code, false, listOf("val" to Color.Blue, "\"🚀\"" to Color.Red, "// guide\r" to Color.Gray,
            "fun" to Color.Blue, "'字'" to Color.Red))
        assertTokens(markup, true, listOf("<svg" to Color.Blue, "\"🚀\"" to Color.Red,
            "<!-- note\nnext -->" to Color.Gray, "</svg" to Color.Blue))
        assertEquals(1, highlightedCode("val " + "x".repeat(65_532), Color.Blue, Color.Red, Color.Gray).spanStyles.size)
        assertTrue(highlightedCode("val " + "x".repeat(65_533), Color.Blue, Color.Red, Color.Gray).spanStyles.isEmpty())
    }

    @Test fun transformationReusesCurrentTextButNotAnEditedOrLargeDocument() {
        val transform = studioCodeTransformation(Color.Blue, Color.Red, Color.Gray, markup = false)
        val text = AnnotatedString("val editable = 42")
        val original = transform.filter(text)
        assertSame(original, transform.filter(text))
        assertEquals(text.length, original.offsetMapping.transformedToOriginal(text.length))
        val edited = transform.filter(AnnotatedString("var editable = 7"))
        assertNotSame(original, edited)
        assertEquals("var editable = 7", edited.text.text)
        val long = AnnotatedString("var " + "x".repeat(65_537))
        val longView = transform.filter(long)
        assertTrue(longView.text.spanStyles.isEmpty())
        assertNotSame(longView, transform.filter(long))
        assertNotSame(original, transform.filter(text))
    }
}
