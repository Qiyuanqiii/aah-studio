package dev.aah.lab

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class StudioProviderSummaryTest {
    private fun event(input: String): JsonObject = Json.parseToJsonElement(input).jsonObject

    @Test fun gateRequiresTheOfficialEndpointExplicitModelAndOptIn() {
        val endpoint = "https://api.openai.com/v1"
        val model = "gpt-6.3-astra"
        assertTrue(supportsProviderSummary(endpoint, model))
        for (base in listOf(
            "https://api.openai.com.attacker.invalid/v1",
            "https://api.deepseek.com", "https://proxy.invalid/v1",
            "http://api.openai.com/v1", "https://api.openai.com:444/v1",
            "https://user@api.openai.com/v1", "https://api.openai.com/v1?extra=1",
        )) assertFalse(base, supportsProviderSummary(base, model))
        assertFalse(supportsProviderSummary(endpoint, "unknown-model"))
        assertFalse(ProviderSettings(endpoint, model, "local-test-token").publicReasoningSummary)
        assertTrue(ProviderSettings(endpoint, model, "local-test-token", publicReasoningSummary = true).publicReasoningSummary)
        assertFalse(ProviderSettings(endpoint, model, "local-test-token", ModelReasoningEffort.OFF,
            publicReasoningSummary = true).publicReasoningSummary)
    }

    @Test fun readsOnlyCompletedPublicSummaryParts() {
        val reply = event(
            """{"id":"r", "status":"completed", "output":[
                {"type":"message", "summary":[{"type":"summary_text","text":"wrong item"}]},
                {"type":"reasoning", "content":[{"type":"reasoning_text","text":"private"}],
                 "encrypted_content":"opaque",
                 "summary":[{"type":"reasoning_text","text":"wrong part"},
                    {"type":"summary_text","text":"Public recap"},
                    {"type":"summary_text","text":5}]}
            ]}"""
        )
        assertEquals("Public recap", completedProviderSummary(reply))
        assertNull(completedProviderSummary(event("""{"id":"r","status":"incomplete","output":[]}""")))
    }

    @Test fun displaysSanitizedSummaryOnlyAfterTheSameAcceptedResponseCompletes() {
        val summaries = mutableListOf<Pair<Long, String>>()
        val visible = mutableListOf<StudioVisibleTextEvent>()
        val observer = StudioVisibleTextPreview(42, listOf("local-test-token"), { visible.add(it) },
            publicSummary = { id, value -> summaries.add(id to value) })
        observer.start()
        observer.observe(event("""{"sequence_number":0,"response":{"id":"r"}}"""), "response.created")
        observer.observe(event("""{"sequence_number":1,"text":"private marker"}"""), "response.reasoning_text.done")
        observer.observe(event("""{"sequence_number":2,"text":"incomplete public delta"}"""), "response.reasoning_summary_text.done")
        assertTrue(summaries.isEmpty())
        observer.observe(event(completedFrame("r", 3)), "response.completed")
        assertTrue(summaries.isEmpty())
        observer.finish(accepted = true)
        assertEquals(listOf(42L to "Public [credential] recap"), summaries)
        assertTrue(visible.none { it is StudioVisibleTextEvent.Text })
    }

    @Test fun disabledAbortedOrMismatchedResponsesPublishNothing() {
        for ((enabled, accepted, responseId) in listOf(Triple(false, true, "r"), Triple(true, false, "r"), Triple(true, true, "wrong"))) {
            val summaries = mutableListOf<String>()
            val callback: ((Long, String) -> Unit)? = if (enabled) ({ _, value -> summaries.add(value) }) else null
            val observer = StudioVisibleTextPreview(1, emptyList(), {}, publicSummary = callback)
            observer.start()
            observer.observe(event("""{"sequence_number":0,"response":{"id":"r"}}"""), "response.created")
            observer.observe(event(completedFrame(responseId, 1)), "response.completed")
            observer.finish(accepted)
            assertTrue(summaries.isEmpty())
        }
    }

    @Test fun displayIsScopedAndClosingTheOptInClearsTheExistingEntry() {
        val endpoint = "https://api.openai.com/v1"
        val model = "gpt-6.3-astra"
        val enabled = ProviderSettings(endpoint, model, "local-test-token", publicReasoningSummary = true)
        val disabled = ProviderSettings(endpoint, model, "local-test-token")
        val scope = StudioTaskScope(TaskMode.CODE, null, enabled.responsesUrl.toString(), model)
        val run = StudioRun(RunKind.MODEL, "fixture", ApprovalMode.REQUEST, phase = RunPhase.ACTIVE, attempt = 1,
            engine = AgentEngineKind.KOTLIN)
        val record = StudioTaskRecord(scope, "Synthetic turn", run = run)
        try {
            StudioProviderSummaryPresentation.begin(record, 91L)
            StudioProviderSummaryPresentation.publish(record, 91L, "Public recap")
            val presentation = requireNotNull(StudioProviderSummaryPresentation.current.value)
            assertEquals("Public recap", presentation.forConversation(record, enabled))
            assertEquals(91L, presentation.requestId)
            assertNull(presentation.forConversation(record, disabled))
            assertNull(presentation.forConversation(record.copy(changeId = "other"), enabled))
            assertNull(presentation.forConversation(record.copy(run = run.copy(attempt = 2)), enabled))
            assertNull(presentation.forConversation(record.copy(run = run.copy(testsOnly = true)), enabled))
            assertNull(presentation.forConversation(record.copy(scope = scope.copy(model = "other")), enabled))
            StudioProviderSummaryPresentation.begin(record, 92L)
            assertNull("New request must not show the old summary", StudioProviderSummaryPresentation.current.value)
            StudioProviderSummaryPresentation.publish(record, 91L, "stale old summary")
            assertNull(StudioProviderSummaryPresentation.current.value)
            StudioProviderSummaryPresentation.publish(record, 92L, "new summary")
            StudioProviderSummaryPresentation.reject(record, 91L)
            assertEquals("new summary", StudioProviderSummaryPresentation.current.value?.text)
            StudioProviderSummaryPresentation.reject(record, 92L)
            assertNull(StudioProviderSummaryPresentation.current.value)
            StudioProviderSummaryPresentation.clear()
            assertNull(StudioProviderSummaryPresentation.current.value)
        } finally {
            StudioProviderSummaryPresentation.clear()
        }
    }

    @Test fun displayOnlySummaryIsNotReplayedInTheNextKotlinRequest() {
        val output = Json.parseToJsonElement("""
            [{"type":"reasoning","id":"rs1","encrypted_content":"opaque-continuation",
                "summary":[{"type":"summary_text","text":"PUBLIC_SUMMARY_FIXTURE_DO_NOT_REPLAY"}]},
             {"type":"message","id":"m1","role":"assistant","content":[{"type":"output_text","text":"Done."}]}]
        """.trimIndent()) as JsonArray
        val state = AahResponses(aahTestTurn(mode = TaskMode.CODE, toolNames = emptySet()) { _, _ ->
            error("Synthetic fixture performs no tool call")
        })
        assertEquals("Done.", state.accept(output.withoutPublishedSummaries()).answer)
        state.addUserInput("continue")
        val next = state.request().toString()
        assertFalse(next.contains("PUBLIC_SUMMARY_FIXTURE_DO_NOT_REPLAY"))
        assertTrue(next.contains("opaque-continuation"))
        assertTrue(next.contains("rs1"))
        assertTrue(next.contains("\"summary\":[]"))
    }

    private fun completedFrame(id: String, sequence: Int): String =
        """{"sequence_number":$sequence,"response":{"id":"$id","status":"completed","output":[
            {"type":"reasoning","summary":[{"type":"summary_text","text":"Public local-test-token recap"}],
             "content":[{"type":"reasoning_text","text":"private text"}]}
        ]}}"""
}
