package dev.aah.lab

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CrossProjectResumeInputTest {
    private val keys = (1..5).flatMap { n ->
        listOf("build_apk", "test_project", "gradle_job_status").map { "p_" + n.toString().padStart(24, '0') + " / $it" }
    }
    private fun checks(vararg pairs: Pair<String, String>) = buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } }
    private fun parsed(prompt: String, label: String) = Json.parseToJsonElement(prompt.lineSequence()
        .single { it.startsWith("$label: ") }.substringAfter(": "))

    @Test fun everyFailingProjectAndOperationSurvivesTheResumeLimitAsParseableJson() {
        val detail = ("error \"\\\t\n🧪" + "𠀀").repeat(72)
        val evidence = checks(*keys.map { it to detail.take(900).trimEnd(Char::isHighSurrogate) }.toTypedArray())
        val answer = "Only check the five projects; don't edit them.\n备注：🧪"
        val prompt = crossProjectResumeInput("APPROVED", answer, evidence, "log".repeat(1000))
        assertTrue(prompt.length <= EngineSession.MAX_TASK_TEXT)
        assertEquals(JsonPrimitive(answer), parsed(prompt, "User answer"))
        val rows = parsed(prompt, "Open checks by project").jsonObject
        assertEquals(keys, rows.keys.toList())
        for (row in rows.values) {
            val text = row.jsonPrimitive.content
            assertTrue(text.isNotBlank() && text.length < detail.length)
            assertTrue(Charsets.UTF_8.newEncoder().canEncode(text))
        }
    }

    @Test fun ordinaryDiagnosticsAndTheLatestLogKeepTheirExactContent() {
        val problems = checks(keys[0] to "line one\nline two 🧪", keys[1] to "assertion: \"expected\"")
        val prompt = crossProjectResumeInput(null, null, problems, "original log\nwith a quote \"")
        assertEquals(problems, parsed(prompt, "Open checks by project"))
        assertFalse("User answer:" in prompt)
        assertEquals(JsonPrimitive("original log\nwith a quote \""), Json.parseToJsonElement(prompt.lineSequence().last()))
    }

    @Test fun trimmingALogNeverLeavesTheLowHalfOfASupplementaryCharacter() {
        val prompt = crossProjectResumeInput(null, null, checks(), "old log 🧪" + "x".repeat(1199))
        val last = Json.parseToJsonElement(prompt.lineSequence().last()).jsonPrimitive.content
        assertTrue(Charsets.UTF_8.newEncoder().canEncode(last))
        assertTrue(last.endsWith("x".repeat(1199)))
    }
    @Test fun escapedAnswerAndBothEndsOfEveryCheckSurvivePressure() {
        val detail = "start " + "🧪\n".repeat(283) + " END"
        val evidence = checks(*keys.map { it to detail }.toTypedArray())
        val answer = "\"".repeat(800)
        val prompt = crossProjectResumeInput("REJECTED", answer, evidence, "🧪\n".repeat(500))
        assertTrue("Plan review: REJECTED" in prompt)
        assertTrue(prompt.length <= EngineSession.MAX_TASK_TEXT)
        assertEquals(JsonPrimitive(answer), parsed(prompt, "User answer"))
        for (value in parsed(prompt, "Open checks by project").jsonObject.values) {
            assertTrue(value.jsonPrimitive.content.startsWith("start "))
            assertTrue(value.jsonPrimitive.content.endsWith(" END"))
        }
        val log = Json.parseToJsonElement(prompt.lineSequence().last()).jsonPrimitive.content
        assertTrue(log.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(log))
    }

    @Test fun neverPresentsPartOfAnOversizedStoredAnswerAsAUserDecision() {
        val answer = "only check; do not edit ".repeat(1500)
        val prompt = crossProjectResumeInput(null, answer, checks(keys[0] to "failed"), "log")
        assertTrue(prompt.length <= EngineSession.MAX_TASK_TEXT)
        assertTrue("full stored user answer" in prompt)
        assertFalse("User answer:" in prompt)
        assertEquals(checks(keys[0] to "failed"), parsed(prompt, "Open checks by project"))
    }
}
