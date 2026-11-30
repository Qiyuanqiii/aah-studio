package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.EngineSession
import dev.aah.lab.ModelVault
import dev.aah.lab.SampleTools
import dev.aah.lab.TaskMode
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveProjectRecoveryTest {
    @Test fun resumesARealDeepSeekProjectEditAfterThreeGatewayFailures() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("aahLiveProjectRecovery") == "true")
        runBlocking {
            ProjectRecoveryFixture.open().use { fixture ->
                val settings = requireNotNull(ModelVault(fixture.app).load()) { "请先保存 DeepSeek 模型配置" }
                require(URI(settings.base).host.equals("api.deepseek.com", ignoreCase = true)) {
                    "此实机测试需要 DeepSeek 官方服务"
                }
                val mode = TaskMode.PROJECT
                val originalTest = fixture.tools.readFile(ORIGINAL_TEST_PATH)
                val writeVerified = AtomicBoolean()
                val coverageWrite = AtomicReference(CoverageWrite.NOT_WRITTEN)
                val continuations = AtomicInteger()
                val fault = GatewayFault(writeVerified)
                val client = OkHttpClient.Builder().addInterceptor(fault).build()
                ProjectRecoveryTools.provider(settings, mode, client).use { provider ->
                    provider.start()
                    fun progress() = "firstEdit=${writeVerified.get()}, 502s=${fault.failures.get()}, " +
                        "requests=${provider.requestCount}, forwarded=${fault.forwarded.get()}, continuations=${continuations.get()}, " +
                        "coverage=${coverageWrite.get()}, edits=${fixture.editCalls.get()}, builds=${fixture.buildCalls.get()}"
                    val tools = object : SampleTools by fixture.tools {
                        override fun replaceInFile(path: String, old: String, new: String): String {
                            val result = fixture.tools.replaceInFile(path, old, new)
                            if (path == RECOVERY_COUNTER_PATH &&
                                fixture.tools.readFile(path).lineSequence().any { it == RECOVERY_AFTER }
                            ) writeVerified.set(true)
                            return result
                        }

                        override fun writeFile(path: String, content: String): String {
                            val result = fixture.tools.writeFile(path, content)
                            if (path == COVERAGE_TEST_PATH) {
                                val timing = if (continuations.get() > 0) CoverageWrite.AFTER_CONTINUATION
                                else CoverageWrite.BEFORE_CONTINUATION
                                coverageWrite.compareAndSet(CoverageWrite.NOT_WRITTEN, timing)
                            }
                            return result
                        }
                    }
                    val result = try {
                        EngineSession(fixture.app).run(
                            provider.endpoint, provider.token, tools, fixture.workspace,
                            { line ->
                                if (line.startsWith("模型连接中断，正在原工程自动续作")) continuations.incrementAndGet()
                            },
                            authorizeTool = { _, _ -> },
                            task = TASK, model = settings.model, mode = mode,
                            allowTransportContinuation = provider::canContinueAfterTransportFailure,
                        )
                    } catch (error: Exception) {
                        throw AssertionError("Engine stopped with ${error.javaClass.simpleName}. ${progress()}")
                    }
                    assertEquals("Engine result. ${progress()}", "completed", result.status)
                    assertTrue("First edit must be confirmed on disk before injection", writeVerified.get())
                    assertEquals("The test must inject exactly three gateway failures. ${progress()}", 3, fault.failures.get())
                    assertEquals("Provider must count injected and forwarded requests. ${progress()}",
                        fault.failures.get() + fault.forwarded.get(), provider.requestCount)
                    assertEquals("The engine must resume once. ${progress()}", 1, continuations.get())
                    assertEquals("The new JUnit file must be written after continuation",
                        CoverageWrite.AFTER_CONTINUATION, coverageWrite.get())
                    assertEquals("The first edit must not be replayed", 1, fixture.editCalls.get())
                    assertTrue("The existing JUnit test must be preserved", originalTest == tools.readFile(ORIGINAL_TEST_PATH))
                    assertTrue(tools.readFile(RECOVERY_COUNTER_PATH).lineSequence().any { it == RECOVERY_AFTER })
                    val coverage = tools.readFile(COVERAGE_TEST_PATH)
                    assertTrue("The new test must cover incrementing zero and a negative value", listOf(0, -8).all { input ->
                        Regex("""assertEquals\(\s*${input + 1}\s*,\s*increment\(\s*$input\s*\)\s*\)""")
                            .containsMatchIn(coverage)
                    })
                    assertTrue("Build must run both JUnit tests", fixture.reports.any { "Tests run: 2, Failures: 0" in it })
                    fixture.assertSignedApk()
                }
            }
        }
    }

    private enum class CoverageWrite { NOT_WRITTEN, BEFORE_CONTINUATION, AFTER_CONTINUATION }

    private class GatewayFault(private val editVerified: AtomicBoolean) : Interceptor {
        val failures = AtomicInteger()
        val forwarded = AtomicInteger()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            if (!editVerified.get() || failures.getAndUpdate { if (it < 3) it + 1 else it } >= 3) {
                forwarded.incrementAndGet()
                return chain.proceed(request)
            }
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(502)
                .message("Bad Gateway")
                .body("""{"error":{"type":"server_error","message":"Temporary test gateway failure"}}"""
                    .toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    private companion object {
        const val ORIGINAL_TEST_PATH = "app/src/test/kotlin/dev/aah/recovery/fixture/CounterTest.kt"
        const val COVERAGE_TEST_PATH = "app/src/test/kotlin/dev/aah/recovery/fixture/RecoveryCoverageTest.kt"
        val TASK = """
            Complete these steps in order using the supplied Android project tools.
            First read $RECOVERY_COUNTER_PATH and use replace_in_file to change exactly
            `$RECOVERY_BEFORE` to `$RECOVERY_AFTER`. Wait for that edit's tool result before adding the test.
            Then write $COVERAGE_TEST_PATH with package $RECOVERY_APP_ID, class RecoveryCoverageTest,
            and one JUnit 4 @Test method that calls assertEquals(1, increment(0)) and assertEquals(-7, increment(-8)).
            If resuming, inspect the files and skip edits that were already applied. Keep other files unchanged.
            Finally run build_apk and report the test result.
        """.trimIndent()
    }
}
