package dev.aah.lab

import java.net.Socket
import java.net.URI
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ChatGptAccountsTest {
    private val keySettings = ProviderSettings(PLAN_RESOURCE, "fixture", "independent-api-key")
    private fun activate(fixture: ChatGptFixture, account: String) = fixture.activation(account)

    @Test fun realLoopbackAndPkceSignInThenTwoTurnLocalToolCallAndLogout() = runBlocking {
        val local = ChatGptFixture()
        val id = local.login()
        val plans = local.plans
        assertTrue(plans.welcomeNeeded())
        plans.acknowledgeWelcome()
        assertFalse(local.reopen().welcomeNeeded())
        assertSame(keySettings, plans.load(true) { keySettings }) // identity alone never switches billing
        val settings = activate(local, id)
        assertTrue(settings.key.isEmpty())
        assertEquals(id, local.reopen().load(true) { null }?.chatGpt?.profileId)
        assertNull(plans.load(false) { keySettings })
        assertFalse(settings.supportsStudioWebTools())
        val allowed = setOf("read_file")
        var executed = 0
        local.response = { request ->
            val text = Buffer().apply { request.body!!.writeTo(this) }.readUtf8()
            val payload = Json.parseToJsonElement(text).jsonObject
            assertEquals(JsonPrimitive(false), payload["store"])
            assertEquals(JsonPrimitive(true), payload["stream"])
            assertFalse("access-" in text || "renew-" in text || "independent-api-key" in text)
            val namespace = payload.getValue("tools").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("namespace"), namespace["type"])
            assertEquals(JsonPrimitive("aah_studio"), namespace["name"])
            assertEquals(JsonPrimitive("read_file"), namespace.getValue("tools").jsonArray.single().jsonObject["name"])
            val output = if (executed == 0) {
                JsonObject(aahTestCall("one", name = "read_file") + ("namespace" to JsonPrimitive("aah_studio")))
            } else {
                val last = payload.getValue("input").jsonArray.takeLast(2)
                assertEquals(JsonPrimitive("aah_studio"), last.first().jsonObject["namespace"])
                assertEquals(JsonPrimitive("function_call_output"), last.last().jsonObject["type"])
                assertEquals(JsonPrimitive("one"), last.last().jsonObject["call_id"])
                aahTestMessage("done")
            }
            "data: {\"type\":\"response.output_item.done\",\"item\":$output}\n\n" +
                "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[$output]}}\n\n"
        }
        val outcome = AahEngine { payload ->
            val request = Request.Builder().apply {
                configureModelRequest(settings, payload.toString().toByteArray(), allowed)
            }.build()
            local.transport.newCall(request).execute().use {
                val flat = mutableListOf<String>()
                val result = readResponsesEvents(requireNotNull(it.body).source(), PlanTools(allowed), 8192) { line -> flat += line }
                assertFalse(flat.any { line -> "namespace" in line })
                result
            }
        }.run(aahTestTurn(toolNames = allowed) { name, _ ->
            assertEquals("read_file", name)
            executed++
            Json.parseToJsonElement("""{"success":true,"contentItems":[{"type":"inputText","text":"read"}]}""").jsonObject
        })
        assertEquals(RunResult("completed", "done"), outcome)
        assertEquals(2, local.inferences.get())
        assertEquals(1, executed)
        assertTrue(plans.signOut(id))
        assertEquals(1, local.revocations.get())
        assertNull(local.reopen().load(true) { keySettings })
        assertFalse("access-oaiapp" in local.localState.toString() || "renew-oaiapp" in local.localState.toString())
        assertThrows(PlanFailure::class.java) { settings.chatGpt!!.authorization(settings.responsesUrl) }
        plans.useApiKey(keySettings)
        assertSame(keySettings, plans.load(true) { keySettings })
    }

    @Test fun ignoreOtherLocalRequestsAndRejectWrongCallbackOrReauthorization() = runBlocking {
        val local = ChatGptFixture()
        val profile = local.login(before = { uri, query ->
            for (bad in listOf(query.replace("state=", "state=wrong"), query + "&state=x",
                    query + "&code=x", query + "&client_id=oaiapp_other")) {
                assertTrue(local.send(uri, bad).startsWith("HTTP/1.1 400"))
            }
            assertTrue(local.send(uri, query, "localhost:${uri.port}").startsWith("HTTP/1.1 400"))
            assertTrue(local.send(uri, query, path = "/callback").startsWith("HTTP/1.1 400"))
        })
        val first = local.authorize
        assertEquals(1, local.exchanges.get())
        assertEquals(profile, local.login(profile))
        val again = local.authorize
        for (field in listOf("nonce", "state", "code_challenge")) assertNotEquals(first.queryParameter(field), again.queryParameter(field))
        assertEquals(first.queryParameter("ext_agent_host_id"), again.queryParameter("ext_agent_host_id"))
        assertNull(again.queryParameter("prompt"))
        expectFailure { local.login(profile, { it + "&client_id=oaiapp_another" }) }
        expectFailure { local.login(null, { it.substringBefore("&client_id=") }) }
        expectFailure { local.login(null, { it + "&error=access_denied" }) }
        expectFailure { local.login(null, { it + "&iss=https://example.invalid" }) }
        assertEquals(2, local.exchanges.get())
        assertEquals(1, local.plans.accounts().size)
    }

    @Test fun expiredCodeGetsOneFreshAuthorizationWithTheIssuedClientAndNoReplay() = runBlocking {
        val local = ChatGptFixture()
        local.rejectedCodes = 1
        val id = local.login()
        assertEquals(id, local.plans.accounts().single().id)
        assertEquals(2, local.exchanges.get())
        val (first, second) = local.launches
        assertEquals("dynamic_agent_client", first.queryParameter("client_id"))
        assertEquals(local.issued, second.queryParameter("client_id"))
        assertEquals(first.queryParameter("ext_agent_host_id"), second.queryParameter("ext_agent_host_id"))
        for (field in listOf("nonce", "state", "code_challenge"))
            assertNotEquals(first.queryParameter(field), second.queryParameter(field))
        val stale = ChatGptFixture()
        stale.rejectedCodes = 3
        expectFailure { stale.login() }
        assertEquals(2, stale.exchanges.get())
        assertTrue(stale.plans.accounts().isEmpty())
    }

    @Test fun aCancelledBrowserAttemptStopsListeningAndDoesNotExchange() = runBlocking {
        val local = ChatGptFixture()
        val target = CompletableDeferred<URI>()
        val job = launch { local.plans.signIn(null) { target.complete(URI(it.queryParameter("redirect_uri"))) } }
        val callback = target.await()
        job.cancelAndJoin()
        assertThrows(java.io.IOException::class.java) { Socket(callback.host, callback.port).close() }
        assertEquals(0, local.exchanges.get())
        assertTrue(local.plans.accounts().isEmpty())
    }

    @Test fun badSignatureIssuerAudienceExpiryNonceOrSubjectNeverReplacesARegistration() = runBlocking {
        val local = ChatGptFixture()
        val id = local.login()
        activate(local, id)
        val before = local.localState
        for ((field, value) in listOf("iss" to "https://not.openai.invalid", "aud" to "another",
            "azp" to "wrong-client", "nonce" to "ignored", "sub" to "different", "at_hash" to "mismatch")) {
            local.mutate = { JsonObject(it + (field to JsonPrimitive(value))) }
            expectFailure { local.login(id) }
        }
        for (field in listOf("exp", "iat", "nbf")) {
            local.mutate = { JsonObject(it + (field to JsonPrimitive(local.time + if (field == "exp") -10 else 60))) }
            expectFailure { local.login(id) }
        }
        local.mutate = { it }
        local.corruptSignature = true
        expectFailure { local.login(id) }
        local.tokenStatus = 302
        val message = expectFailure { local.login(id) }.message.orEmpty()
        assertFalse("private-diagnostic" in message || "single-use" in message)
        assertEquals(before, local.localState)
    }

    @Test fun identityOrMissingInvokeScopeCannotPowerInferenceAndNeverConsumesTheKey() = runBlocking {
        val local = ChatGptFixture()
        local.scopes = "openid profile email"
        local.mutate = { JsonObject(it + ("email_verified" to JsonPrimitive(false))) }
        val id = local.login()
        val account = local.plans.accounts().single()
        assertTrue(account.signedIn)
        assertFalse(account.authorized)
        assertFalse("example.invalid" in account.label)
        assertThrows(PlanFailure::class.java) { local.plans.models(id) }
        local.scopes += " chatgpt.tokens.use.direct"
        assertEquals(id, local.login(id))
        assertEquals("consent", local.authorize.queryParameter("prompt"))
        assertThrows(PlanFailure::class.java) { local.plans.models(id) }
        assertEquals(0, local.modelLists.get())
        assertFalse(local.plans.welcomeNeeded())
        assertSame(keySettings, local.plans.load(true) { keySettings })
    }

    @Test fun sameEmailAndSameModelDoNotJoinBillingOrHistory() = runBlocking {
        val local = ChatGptFixture()
        val a = local.login()
        val first = activate(local, a)
        local.issued = "oaiapp_local_B"
        local.subject = "opaque-b"
        val b = local.login()
        assertNotEquals(a, b)
        assertEquals(2, local.plans.accounts().distinctBy { it.label }.size)
        val second = activate(local, b)
        val original = StudioTaskScope(TaskMode.CODE, null, first.responsesUrl.toString(), first.model, a)
        assertTrue(original.matches(first))
        assertFalse(original.matches(second))
        assertFalse(original.matches(keySettings))
        assertFalse(original.copy(planProfile = null).matches(first))
        assertTrue(original.copy(planProfile = null).matches(keySettings))
        assertThrows(PlanFailure::class.java) { first.chatGpt!!.authorization(first.responsesUrl) }
        assertThrows(IllegalArgumentException::class.java) {
            second.chatGpt!!.authorization("https://api.openai.com.example.invalid/v1/responses".toHttpUrl())
        }
        assertThrows(IllegalArgumentException::class.java) {
            second.chatGpt!!.authorization("https://api.openai.com/v1/responses?elsewhere=true".toHttpUrl())
        }
        local.plans.useApiKey(keySettings)
        assertThrows(PlanFailure::class.java) { second.chatGpt!!.authorization(second.responsesUrl) }
        assertSame(keySettings, local.plans.load(true) { keySettings })
    }

    @Test fun concurrentRenewalIsSerializedAcrossVaultInstancesAndInvalidGrantStops() = runBlocking {
        val local = ChatGptFixture()
        val id = local.login()
        activate(local, id)
        local.time += 3580
        val attempts = List(6) {
            async(Dispatchers.IO) {
                val stored = requireNotNull(local.reopen().load(true) { null })
                stored.chatGpt!!.authorization(stored.responsesUrl)
            }
        }.awaitAll()
        assertEquals(1, local.refreshes.get())
        assertEquals(setOf("access-oaiapp_local_A-1"), attempts.toSet())
        local.time += 3580
        local.plans.models(id)
        assertEquals(2, local.refreshes.get())
        local.time += 3580
        local.refreshError = "invalid_grant"
        assertThrows(PlanFailure::class.java) { local.plans.models(id) }
        assertNull(local.reopen().load(true) { keySettings })
        assertFalse(local.plans.accounts().single().signedIn)
        assertEquals(3, local.refreshes.get())
        assertFalse("renew-oaiapp" in local.localState.toString())
    }

    @Test fun signOutOfAnInactivePlanDoesNotChangeTheSelectedApiKeyOrAnotherRegistration() = runBlocking {
        val local = ChatGptFixture()
        val first = local.login()
        val original = activate(local, first)
        local.issued = "oaiapp_local_B"
        local.subject = "opaque-b"
        val second = local.login()
        assertTrue(local.plans.signOut(second))
        val current = requireNotNull(local.plans.load(true) { error("Do not switch to API Key") })
        assertEquals(original.chatGpt!!.profileId, current.chatGpt!!.profileId)
        local.plans.useApiKey(keySettings)
        local.issued = "oaiapp_local_A"
        assertTrue(local.plans.signOut(first))
        assertSame(keySettings, local.plans.load(true) { keySettings })
        assertEquals(2, local.revocations.get())
        assertTrue(local.plans.accounts().none { it.signedIn })
    }

    @Test fun temporaryRefreshFailurePreservesCredentialsAndFailedRevocationStillDeletesThem() = runBlocking {
        val local = ChatGptFixture()
        val id = local.login()
        activate(local, id)
        val before = local.localState
        local.time += 3580
        local.refreshError = "temporarily_unavailable"
        assertThrows(PlanFailure::class.java) { local.plans.models(id) }
        assertEquals(before, local.localState)
        local.refreshes.set(0) // the rejected refresh never rotated this test account
        local.revokeStatus = 503
        assertFalse(local.plans.signOut(id))
        assertEquals(2, local.revocations.get())
        assertTrue(local.plans.accounts().none { it.signedIn })
        assertNull(local.plans.load(true) { keySettings })
        assertEquals(id, local.login(id))
        assertNull(local.plans.load(true) { keySettings })
    }

    private suspend fun expectFailure(action: suspend () -> Unit): PlanFailure {
        try { action() } catch (failure: PlanFailure) { return failure }
        throw AssertionError("Expected the sign-in to stop")
    }
}
