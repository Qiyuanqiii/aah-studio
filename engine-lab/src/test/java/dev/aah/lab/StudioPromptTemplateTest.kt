package dev.aah.lab

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class StudioPromptTemplateTest {
    @Test fun repeatsUseOneFieldAndFirstNonEmptyDefault() {
        val template = StudioPromptTemplate("{{ 名称 }}，用 {{语言| Kotlin }} 写 {{名称|登录页}} 和 {{ 名称|其它 }}")
        assertEquals(listOf("名称", "语言"), template.defaults.keys.toList())
        assertEquals("登录页", template.defaults["名称"])
        val values = template.defaults + ("名称" to "主界面")
        val rendered = template.render(values)!!
        assertEquals("主界面，用 Kotlin 写 主界面 和 主界面", rendered.text)
        assertEquals(listOf("主界面", "Kotlin", "主界面", "主界面"),
            rendered.substitutions.map { rendered.text.substring(it) })
    }

    @Test fun substitutionsStayLiteralAndDoNotReparseUserInput() {
        val template = StudioPromptTemplate("{{path}}\n{{name}}")
        val path = "C:\\code\\$1\\{{name}}"
        assertEquals("$path\n  🧪\n  测试", template.render(mapOf("path" to path, "name" to "  🧪\n  测试"))!!.text)
    }

    @Test fun ordinaryPromptsAndOtherBraceSyntaxAreUntouched() {
        val source = "a {value} {{}} {{   }} {{a:b}} {{x\ny}} {{{name}}} \${{ matrix.os }} {{unfinished"
        val template = StudioPromptTemplate(source)
        assertTrue(template.defaults.isEmpty())
        assertEquals(source, template.render(emptyMap())!!.text)
    }

    @Test fun invalidNamesAndDefaultsCannotMakeBrokenTokens() {
        for (name in listOf(" ", "|", "}}", "a\nb", "x".repeat(41))) assertNull(studioPromptToken(name, ""))
        for (value in listOf("a|b", "{c}", "line\nnext", "x".repeat(129))) assertNull(studioPromptToken("语言", value))
        assertEquals("{{功能 名称}}", studioPromptToken(" 功能 名称 ", ""))
        assertEquals("{{api_version|v2}}", studioPromptToken("api_version", "v2"))
    }

    @Test fun anExistingFieldWithTheSameNameCannotMaskAnInsertionConflict() {
        val token = checkNotNull(studioPromptToken("price", "5"))
        for ((left, right) in listOf("\$" to "", "{" to "", "" to "}")) {
            val prefix = "{{price|1}} $left"
            assertNull(insertStudioPromptToken(prefix + right, TextRange(prefix.length), token))
            val handwritten = StudioPromptTemplate(prefix + token + right)
            assertEquals("1 $left$token$right", handwritten.render(handwritten.defaults)!!.text)
        }
    }

    @Test fun adjacentFieldsCanBeInsertedAtTheCaretOrOverAReversedSelection() {
        val prefix = "🚀{{price|1}}"
        val token = checkNotNull(studioPromptToken("price", "5"))
        val end = prefix.length + token.length
        val expected = TextFieldValue(prefix + token + "!", TextRange(end))
        assertEquals(expected, insertStudioPromptToken(prefix + "!", TextRange(prefix.length), token))
        val body = prefix + "旧字段!"
        val edited = checkNotNull(insertStudioPromptToken(body, TextRange(body.lastIndex, prefix.length), token))
        assertEquals(expected, edited)
        val template = StudioPromptTemplate(edited.text)
        assertEquals(StudioPromptSlot(prefix.length until end, "price", "5"), template.slots.last())
        assertEquals("🚀11!", template.render(template.defaults)!!.text)
    }

    @Test fun formAndHandwrittenFieldsCountSupplementaryCharactersOnce() {
        val name = "𠀀".repeat(40)
        val initial = "🚀".repeat(128)
        val token = "{{$name|$initial}}"
        assertEquals(token, studioPromptToken(name, initial))
        assertEquals(mapOf(name to initial), StudioPromptTemplate(token).defaults)
        for ((key, value) in listOf(name + "𠀀" to initial, name to initial + "🚀")) {
            assertNull(studioPromptToken(key, value))
            assertTrue(StudioPromptTemplate("{{$key|$value}}").slots.isEmpty())
        }
    }

    @Test fun insertionRespectsUtf16BodyAndSelectionBoundaries() {
        val token = "{{a}}"
        val limit = EngineSession.MAX_TASK_TEXT
        val body = "🚀" + "x".repeat(limit - token.length - 1)
        assertNull(insertStudioPromptToken(body, TextRange(body.length), token))
        val replaceLast = TextRange(body.lastIndex, body.length)
        assertEquals(limit, insertStudioPromptToken(body, replaceLast, token)!!.text.length)
        for (range in listOf(TextRange(1), TextRange(1, 2), TextRange(0, 1), TextRange(3))) {
            assertNull(insertStudioPromptToken("🚀", range, token))
        }
    }

    @Test fun lengthLimitIncludesEachRepeatAndThePreviousDraft() {
        val limit = EngineSession.MAX_TASK_TEXT
        val template = StudioPromptTemplate("{{a}}{{a}}")
        val exact = template.render(mapOf("a" to "x".repeat(limit / 2)))!!
        assertEquals(limit, exact.text.length)
        assertNull(appendStudioPrompt("draft", exact.text))
        assertNull(template.render(mapOf("a" to "x".repeat(limit / 2 + 1))))
        assertEquals("草稿\nokok", appendStudioPrompt("草稿", template.render(mapOf("a" to "ok"))!!.text))
    }

    @Test fun editingValuesDoesNotWriteBackToTemplateOrStorage() {
        val item = StudioSavedPrompt("id", "模板", "开发", "使用 {{语言|Kotlin}} 开发 {{功能}}", true)
        val template = StudioPromptTemplate(item.body)
        val values = template.defaults + ("语言" to "Java")
        assertEquals("使用 Java 开发 {{功能}}", template.render(values)!!.text)
        assertEquals("Kotlin", template.defaults["语言"])
        assertEquals(listOf(item), decodeStudioPrompts(encodeStudioPrompts(listOf(item))))
    }
}
