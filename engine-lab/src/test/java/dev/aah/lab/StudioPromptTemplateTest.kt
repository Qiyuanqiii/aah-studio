package dev.aah.lab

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
