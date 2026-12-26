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

    @Test fun kotlinQuotedNamesDoNotConsumeRealCommentsOrTerminateTemplates() {
        val name = "`user's choice`"
        val source = "fun $name() { /* count the saved files */ return 1 }"
        val template = "\"value \${$name()}\""
        for (ext in listOf("kt", "kts")) {
            assertEquals(listOf("fun" to keyword, "/* count the saved files */" to comment,
                "return" to keyword, "1" to keyword), tokens(ext, source))
            assertEquals(listOf(template to string, "/* real */" to comment),
                tokens(ext, "$template /* real */"))
            assertEquals(listOf("/* next line */" to comment), tokens(ext, "`unfinished's\r\n/* next line */"))
        }
        // Java does not use backticks for identifiers. They stay ordinary literal/comment characters.
        assertEquals(listOf("'`'" to string, "/* real */" to comment),
            tokens("java", "'`' /* real */"))
    }

    @Test fun quotedNamesAreAlsoValidInKotlinShortStringTemplates() {
        val quoted = "`tea\"cup`"
        val rawQuoted = "`tea\"\"\"cup`"
        val ordinary = "\"hello \$" + quoted + "!\""
        val raw = "\"\"\"hello \$" + rawQuoted + "!\"\"\""
        val escaped = "\"literal \\\$`\""
        for (ext in listOf("kt", "kts")) for (body in listOf(ordinary, raw, escaped)) {
            assertEquals(listOf(body to string, "/* real */" to comment),
                tokens(ext, "$body /* real */"))
        }
        val java = "\"literal \$`\""
        assertEquals(listOf(java to string, "/* real */" to comment),
            tokens("java", "$java /* real */"))
    }

    @Test fun kotlinMultiDollarStringUsesItsOwnPrefixWidthEvenInsideTemplates() {
        val quoted = "`tea\"cup`"
        for (width in 1..3) for (delimiter in listOf("\"", "\"\"\"")) {
            val dollars = "$".repeat(width)
            val prefix = if (width == 1) "" else dollars
            for (extra in 0..1) {
                val body = delimiter + "value " + dollars + "$".repeat(extra) + quoted + delimiter
                assertEquals(listOf(body to string, "/* real */" to comment),
                    tokens("kt", "$prefix$body /* real */"))
            }
            for (notAName in listOf("`", "``")) {
                val body = delimiter + "cost " + dollars + notAName + delimiter
                assertEquals(listOf(body to string, "/* real */" to comment),
                    tokens("kt", "$prefix$body /* real */"))
            }
            if (width > 1) {
                for (inactive in listOf("`", "{")) {
                    val body = delimiter + "literal " + "$".repeat(width - 1) + inactive + delimiter
                    assertEquals(listOf(body to string, "/* real */" to comment),
                        tokens("kts", "$prefix$body /* real */"))
                }
            }
        }
        val nested = "\"before \$\${ \"inner \$" + quoted + "\" } after \$` end\""
        assertEquals(listOf(nested to string, "/* real */" to comment),
            tokens("kt", "$$" + nested + " /* real */"))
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
