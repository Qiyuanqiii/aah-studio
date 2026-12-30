package dev.aah.lab

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ChatGptProfileConcurrencyTest {
    private class Store(fresh: Boolean) : PlanStore {
        private var value = buildJsonObject {
            put("host", "test-installation")
            put("source", "B")
            put("welcomed", true)
            put("profiles", buildJsonArray {
                for (id in listOf("A", "B")) addJsonObject {
                    put("id", id); put("client", "client-$id"); put("subject", id); put("model", "fixture")
                    put("access", "access-$id"); put("refresh", "refresh-$id")
                    put("expires", if (fresh) 3600 else 1)
                    put("scope", "$PLAN_SCOPE resource.invoke")
                }
            })
        }
        override fun read() = value
        override fun write(state: JsonObject) { value = state }
    }

    private fun plans(store: Store, reply: (String) -> String): ChatGptAccounts {
        // Intercept at application level: no DNS, real accounts, or provider inference.
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val body = reply(chain.request().url.encodedPath)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("ok").body(body.toResponseBody()).build()
        }.build()
        return ChatGptAccounts(store, { 100L }, ChatGptOAuth(http) { 100L })
    }

    private fun active(plans: ChatGptAccounts): String {
        val provider = requireNotNull(plans.load(true) { error("No BYOK fallback") })
        return requireNotNull(provider.chatGpt).authorization(provider.responsesUrl)
    }

    @Test fun slowRevocationOfInactiveAccountCannotBlockAFreshSelectedAccount() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = Store(fresh = true)
        val revoking = plans(store) { path ->
            assertTrue(path.endsWith("/revoke"))
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            ""
        }
        val engine = plans(store) { error("Fresh active profile needs no network: $it") }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val logout = workers.submit<Boolean> { revoking.signOut("A") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val read = workers.submit<String> { active(engine) }
            assertEquals("access-B", read.get(2, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(logout.get(5, TimeUnit.SECONDS))
            assertFalse(revoking.accounts().first { it.id == "A" }.signedIn)
            assertTrue(engine.accounts().first { it.id == "B" }.active)
        } finally { release.countDown(); workers.shutdownNow() }
    }

    @Test fun concurrentRenewalsAcrossStoreFacadesStillRotateOneProfileOnlyOnce() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val refreshed = AtomicInteger()
        val store = Store(fresh = false)
        fun reply(path: String): String {
            assertTrue(path.endsWith("/token")); refreshed.incrementAndGet()
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            return """{"token_type":"Bearer","access_token":"rotated","refresh_token":"next","expires_in":3600}"""
        }
        val first = plans(store, ::reply)
        val second = plans(store, ::reply)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val a = workers.submit<String> { active(first) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val started = CountDownLatch(1)
            val b = workers.submit<String> { started.countDown(); active(second) }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            release.countDown()
            assertEquals("rotated", a.get(5, TimeUnit.SECONDS))
            assertEquals("rotated", b.get(5, TimeUnit.SECONDS))
            assertEquals(1, refreshed.get())
        } finally { release.countDown(); workers.shutdownNow() }
    }
}
