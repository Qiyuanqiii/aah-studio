package dev.aah.lab

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatGptRecoveryTest {
    @get:Rule val files = TemporaryFolder()

    private val key = ProviderSettings("https://example.invalid/custom", "fixture", "test-only")
    private fun ChatGptFixture.reloadPlan() =
        requireNotNull(reopen().load(true) { error("Unexpected API Key fallback") }?.chatGpt)

    @Test fun quotaHoldsTheCurrentAndQueuedTasksButNotAnotherAccount() = runBlocking {
        val fixture = ChatGptFixture()
        val a = fixture.login()
        val first = fixture.activation(a)
        val earlier = fixture.reloadPlan()
        val plan = requireNotNull(first.chatGpt)
        val requestError = parsePlanError("""{"error":{"code":"$PLAN_USAGE_LIMIT"}}""")
        plan.recordFailure(planResponseFailure(429, requestError))
        val next = fixture.reloadPlan()
        for (current in listOf(plan, next)) {
            assertEquals(RunPhase.PAUSED, assertThrows(TaskHold::class.java) { current.checkTaskUsage() }.phase)
            assertThrows(PlanFailure::class.java) { current.authorization(first.responsesUrl) }
        }
        assertThrows(PlanFailure::class.java) { earlier.authorization(first.responsesUrl) }
        assertThrows(PlanFailure::class.java) { fixture.plans.select(earlier) }
        val paused = fixture.reopen().accounts().single()
        assertTrue(paused.active && paused.authorized && paused.usagePaused)
        assertEquals("fixture", paused.model)
        assertTrue(fixture.localState!!.getValue("profiles").jsonArray.single().jsonObject.getValue("usagePaused").jsonPrimitive.boolean)
        assertEquals(a, fixture.login(a))
        assertTrue(fixture.reloadPlan().usagePaused)

        fixture.issued = "oaiapp_local_B"
        fixture.subject = "opaque-b"
        val b = fixture.login()
        fixture.activation(b)
        val other = fixture.reloadPlan()
        assertEquals(b, other.profileId)
        other.checkTaskUsage()
        fixture.plans.resumeUsage(a)
        assertEquals(b, fixture.reloadPlan().profileId)
        assertFalse(fixture.plans.accounts().single { it.id == a }.usagePaused)
        assertEquals(0, fixture.inferences.get())
        fixture.issued = "oaiapp_local_A"
        fixture.activation(a)
        fixture.reloadPlan().checkTaskUsage()
        assertThrows(PlanFailure::class.java) { plan.authorization(first.responsesUrl) }
        assertEquals(0, fixture.inferences.get())
    }

    @Test fun failedPauseWriteStillHoldsTheQueueUntilAConfirmedResume() = runBlocking {
        val fixture = ChatGptFixture()
        val id = fixture.login()
        fixture.activation(id)
        val before = fixture.localState
        fixture.rejectPlanWrites = true
        fixture.reloadPlan().recordFailure(planResponseFailure(429, PLAN_USAGE_LIMIT))
        assertTrue(fixture.reloadPlan().usagePaused)
        assertThrows(IllegalStateException::class.java) { fixture.plans.resumeUsage(id) }
        assertTrue(fixture.reloadPlan().usagePaused)
        assertEquals(before, fixture.localState)
        fixture.rejectPlanWrites = false
        fixture.plans.resumeUsage(id)
        assertFalse(fixture.reloadPlan().usagePaused)
    }

    @Test fun aGeneric429StopsOnlyItsTaskAndAnExplicitCatalogLimitPausesTheProfile() = runBlocking {
        val fixture = ChatGptFixture()
        val id = fixture.login()
        val provider = fixture.activation(id)
        val connection = requireNotNull(provider.chatGpt)
        connection.recordFailure(planResponseFailure(429, null))
        assertThrows(PlanFailure::class.java) { connection.authorization(provider.responsesUrl) }
        assertFalse(fixture.reloadPlan().usagePaused)
        fixture.catalogError = PLAN_USAGE_LIMIT
        assertThrows(PlanFailure::class.java) { fixture.plans.models(id) }
        assertTrue(fixture.reloadPlan().usagePaused)
        val before = fixture.modelLists.get()
        assertThrows(PlanFailure::class.java) { fixture.plans.models(id) }
        assertEquals(before, fixture.modelLists.get())
        fixture.plans.useApiKey(key)
        fixture.plans.resumeUsage(id)
        assertSame(key, fixture.reopen().load(true) { fixture.selectedKey })
    }

    @Test fun anUnreadablePlanNeverChoosesOrBlocksAnExplicitApiKey() = runBlocking {
        val fixture = ChatGptFixture()
        val id = fixture.login()
        val previous = fixture.activation(id)
        val before = fixture.localState
        fixture.unreadable = true
        fixture.rejectPlanWrites = true
        for (enabled in listOf(true, false)) {
            assertThrows(IllegalStateException::class.java) {
                fixture.reopen().load(enabled) { fail("Never silently switch billing"); key }
            }
        }
        assertNull(fixture.selectedKey)
        fixture.plans.useApiKey(key)
        for (enabled in listOf(true, false)) {
            assertSame(key, fixture.reopen().load(enabled) { fixture.selectedKey })
        }
        fixture.rejectKeyWrites = true
        assertThrows(IllegalStateException::class.java) {
            fixture.plans.useApiKey(ProviderSettings("https://new.invalid", "other", "test-only"))
        }
        assertSame(key, fixture.selectedKey)
        assertEquals(before, fixture.localState)
        fixture.unreadable = false
        assertTrue(fixture.reopen().accounts().single().let { it.signedIn && !it.active })
        assertThrows(PlanFailure::class.java) { previous.chatGpt!!.authorization(previous.responsesUrl) }
        assertThrows(IllegalStateException::class.java) { fixture.plans.select(previous.chatGpt!!) }
        assertSame(key, fixture.reopen().load(true) { fixture.selectedKey })
        fixture.rejectPlanWrites = false
        fixture.plans.select(previous.chatGpt!!)
        assertEquals(id, fixture.reloadPlan().profileId)
        assertNull(fixture.reopen().load(false) { error("Disabled build must not change billing") })
        assertSame(key, fixture.selectedKey)
    }

    @Test fun aMissingReadToolDropsOnlyItsOwnSavedPairBeforeEitherEngine() {
        val file = File(files.root, "store.json")
        val store = StudioTaskStore(file)
        val scope = StudioTaskScope(TaskMode.PROJECT, "content://test/tree", "$PLAN_RESOURCE/responses", "fixture", "local")
        val execution = StudioTaskExecution(store, StudioTaskRecord(scope, "inspect"))
        execution.start()
        val reads = listOf("read_file", "gradle_list_jobs", "git_status")
        for (name in reads) {
            execution.beforeTool(name)
            execution.toolResult(name, buildJsonObject {}, buildJsonObject {
                put("success", true)
                put("contentItems", buildJsonArray { add(buildJsonObject { put("text", "result for $name") }) })
            })
        }
        val record = requireNotNull(StudioTaskStore(file).load()).copy(restarted = true)
        val available = setOf("read_file", "git_status")
        val history = record.modelHistory(available)
        assertEquals(5, history.size)
        assertEquals(1, record.modelHistory(emptySet()).size)
        assertEquals(7, record.modelHistory().size)
        assertEquals(3, store.load()!!.receipts.size)
        assertFalse("gradle_list_jobs" in history.toString())
        val input = buildJsonObject {
            put("model", "fixture")
            put("input", JsonArray(history))
            put("tools", buildJsonArray {
                for (tool in available) add(buildJsonObject { put("type", "function"); put("name", tool) })
            })
        }
        val wire = Json.parseToJsonElement(chatGptRequest(input, "fixture", available)).jsonObject
        val calls = wire.getValue("input").jsonArray.drop(1).chunked(2)
        assertEquals(available.toList(), calls.map { it.first().jsonObject.planText("name") })
        for ((call, output) in calls) {
            assertEquals("aah_studio", call.jsonObject.planText("namespace"))
            assertEquals("function_call_output", output.jsonObject.planText("type"))
            assertEquals(call.jsonObject.getValue("call_id"), output.jsonObject.getValue("call_id"))
        }
        // A non-projected live request with an unauthorized call must still be rejected.
        val unfiltered = JsonObject(input + ("input" to JsonArray(record.modelHistory())))
        assertThrows(IllegalArgumentException::class.java) { chatGptRequest(unfiltered, "fixture", available) }
    }

    @Test fun planFailedEventCountsStructuredUsageOnceAndStopsBeforeRelay() = runBlocking {
        val fixture = ChatGptFixture()
        val id = fixture.login()
        val connection = requireNotNull(fixture.activation(id).chatGpt)
        fun read(status: String, total: String): List<Long> {
            val usage = mutableListOf<Long>()
            val event = """{"type":"response.failed","response":{$status"usage":{"total_tokens":$total},"error":{"code":"$PLAN_USAGE_LIMIT","message":"diagnostic"}}}"""
            val failure = assertThrows(PlanFailure::class.java) {
                readResponsesEvents(Buffer().writeUtf8("data: $event\n\n"), PlanTools(emptySet()), 8192,
                    usage = { usage += it }) { fail("No raw provider failure should be relayed") }
            }
            assertFalse("diagnostic" in failure.message.orEmpty())
            connection.recordFailure(failure)
            return usage
        }
        assertEquals(listOf(35L), read("\"status\":\"failed\",", "35"))
        assertEquals(listOf(54L), read("", "54"))
        assertTrue(read("\"status\":\"completed\",", "21").isEmpty())
        assertTrue(read("", "-1").isEmpty())
        assertTrue(fixture.reloadPlan().usagePaused)
    }

    @Test fun theFinalNamespaceByteCostIsAvailableBeforeAnyRequest() {
        val settings = ProviderSettings(ChatGptConnection("profile", "fixture") { error("No authorization") })
        val names = setOf("read_file")
        val skeleton = Json.parseToJsonElement("""{"model":"fixture","input":[],"instructions":"中文","tools":[{"type":"function","name":"read_file"}]}""").jsonObject
        val maxWire = 512 * 1024
        val padding = maxWire - skeleton.toString().toByteArray().size - 8
        val request = JsonObject(skeleton + ("instructions" to JsonPrimitive("中文" + "a".repeat(padding))))
        val input = request.toString().toByteArray()
        val expected = chatGptRequest(request, settings.model, names).toByteArray().size
        assertTrue(input.size < maxWire)
        assertTrue(expected > maxWire)
        val failure = assertThrows(PlanFailure::class.java) {
            Request.Builder().configureModelRequest(settings, input, names)
        }
        assertEquals(expected, failure.actualBytes)
        assertFalse(planResponseFailure(413, null).tooLarge)
    }
}
