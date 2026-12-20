package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.VisualTransformation
import org.junit.Assert.*
import org.junit.Test

class EditorBlockHighlightTest {
    private val keyword = Color.Blue
    private val string = Color.Red
    private val comment = Color.Gray
    private fun highlight(extension: String) = editorHighlightForExtension(extension, keyword, string, comment)
    private fun tokens(extension: String, source: String): List<Pair<String, Color>> {
        val transformed = highlight(extension).filter(AnnotatedString(source))
        assertSame(source, transformed.text.text)
        for (offset in 0..source.length) {
            assertEquals(offset, transformed.offsetMapping.originalToTransformed(offset))
            assertEquals(offset, transformed.offsetMapping.transformedToOriginal(offset))
        }
        return transformed.text.spanStyles.map { source.substring(it.start, it.end) to it.item.color }
    }

    @Test fun kotlinAndJavaHaveDifferentCommentBoundaries() {
        val outside = "/* outer 🚲\r\n/* inner */ return */"
        val source = "$outside class End"
        for (ext in listOf("kt", "kts")) assertEquals(listOf(outside to comment, "class" to keyword), tokens(ext, source))
        assertEquals(listOf(outside.substringBefore(" return") to comment, "return" to keyword, "class" to keyword),
            tokens("java", source))
        for (ext in listOf("java", "kt", "kts")) {
            val open = "/** docs \n class 'not a string' // TODO"
            assertEquals(listOf("val" to keyword, open to comment), tokens(ext, "val x; $open"))
            val mixed = "/*a*//**b*/fun()"
            assertEquals(listOf("/*a*/" to comment, "/**b*/" to comment, "fun" to keyword), tokens(ext, mixed))
        }
    }

    @Test fun literalAndLineCommentDelimitersDoNotConsumeRealCode() {
        val quoted = "\"escaped \\\" /* not a comment */\""
        val char = "'\\''"
        val line = "// /* stays on this line"
        val raw = "\"\"\"\n/* still literal */\n\"\"\""
        val block = "/* \"quote\"\n class */"
        for (ext in listOf("java", "kt", "kts")) {
            assertEquals(listOf(quoted to string, char to string, line to comment, "return" to keyword,
                raw to string, block to comment, "42" to keyword),
                tokens(ext, "$quoted $char $line\rreturn $raw $block 42"))
        }
        val nested = "\"hello \${f(\"/*\", { /* } */ \"\${g(\"}\")}\" })}\""
        val rawEndingInQuote = "\"\"\"value\"\"\"\""
        for (raw in listOf(rawEndingInQuote, rawEndingInQuote + "\"")) {
            assertEquals(listOf(nested to string, raw to string, "/* real */" to comment, "return" to keyword),
                tokens("kt", "$nested $raw /* real */ return"))
        }
        val javaEscaped = "\"\"\"\ntext \\\"\"\" /*inside*/\n\"\"\""
        assertEquals(listOf(javaEscaped to string, "class" to keyword), tokens("java", "$javaEscaped class"))
    }

    @Test fun pageAndEditNeverInheritAnUnclosedCommentOrExceedHighlightLimit() {
        val transform = highlight("kt")
        val partial = AnnotatedString("/* still on previous page")
        val first = transform.filter(partial)
        assertSame(first, transform.filter(partial))
        assertEquals(comment, first.text.spanStyles.single().item.color)
        val next = transform.filter(AnnotatedString("return x"))
        assertEquals(keyword, next.text.spanStyles.single().item.color)
        val atLimit = "/*".repeat(32_768)
        assertEquals(listOf(atLimit to comment), tokens("kt", atLimit))
        assertTrue(tokens("kt", atLimit + "x").isEmpty())
    }

    @Test fun otherFileModesDoNotStartUsingKotlinCommentRules() {
        for (ext in listOf("json", "gradle"))
            assertEquals(listOf("class" to keyword), tokens(ext, "/* class */"))
        val xml = "<root><!-- /* -->"
        for (ext in listOf("xml", "svg")) assertEquals(listOf("<root" to keyword, "<!-- /* -->" to comment), tokens(ext, xml))
        assertSame(VisualTransformation.None, highlight("txt"))
    }
}
