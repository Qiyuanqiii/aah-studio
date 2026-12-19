package dev.aah

import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.AgentEngineKind
import dev.aah.lab.AgentToolGate
import dev.aah.lab.CodingWorkspace
import dev.aah.lab.EngineSession
import dev.aah.lab.ModelVault
import dev.aah.lab.ProviderSettings
import dev.aah.lab.SampleTools
import dev.aah.lab.TaskMode
import dev.aah.lab.ToolApprovalDenied
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Explicit opt-in. Only synthetic private workspaces are used. A scripted protocol replay,
 * a pinned localhost model and the configured HTTPS model are distinct measurement sources.
 */
@RunWith(AndroidJUnit4::class)
class DualEngineDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()

    @Test fun pairedWorkloads() {
        val source = args.getString("aahBench")
        assumeTrue(source in listOf("fixture", "local", "configured"))
        awaitTabletForeground()
        val settings = when (source) {
            "configured" -> requireNotNull(ModelVault(app).load()) { "Save a provider in the test app first" }
            "local" -> ProviderSettings("https://127.0.0.1:39673/v1", requireNotNull(args.getString("aahModel")),
                "local-benchmark", maxOutputTokens = 1024)
            else -> ProviderSettings("https://fixture.invalid/v1", "replay", "protocol-only")
        }
        if (args.getString("aahRequireFlash") == "true") requireFlashSettings(settings)
        val scenarios = (args.getString("aahCases") ?: "read,java,kotlin").split(",").distinct()
        require(scenarios.all { it in setOf("read", "java", "kotlin", "apk", "rebuild") })
        require(scenarios.none { it == "apk" || it == "rebuild" } || args.getString("projectRecovery") == "true") {
            "The APK task requires a disposable workspace and explicit -e projectRecovery true"
        }
        val pairs = (args.getString("aahPairs") ?: "1").toInt().also { require(it in 1..10) }
        val warmups = if (args.getString("aahWarmup") == "true") 1 else 0
        val failures = mutableListOf<String>()
        runBlocking {
            for (pair in (1 - warmups)..pairs) {
                for ((index, scenario) in scenarios.withIndex()) {
                    val first = if ((pair + index) % 2 == 1) AgentEngineKind.CODEX else AgentEngineKind.KOTLIN
                    for (kind in AgentEngineKind.entries.sortedBy { it != first }) {
                        val row = if (scenario == "apk" || scenario == "rebuild") {
                            ProjectRecoveryFixture.open().use { project ->
                                if (scenario == "rebuild") {
                                    project.tools.replaceInFile(RECOVERY_COUNTER_PATH, RECOVERY_BEFORE, RECOVERY_AFTER)
                                }
                                measure(requireNotNull(source), settings, scenario, kind, pair, project.workspace, project)
                            }
                        } else {
                            val root = Files.createTempDirectory(app.filesDir.toPath(), "bench-").toFile()
                            try {
                                measure(requireNotNull(source), settings, scenario, kind, pair, root)
                            } finally {
                                root.deleteRecursively()
                            }
                        }
                        instrumentation.sendStatus(2, Bundle().apply { putString("aahResult", row.toString()) })
                        if (!row.getBoolean("passed")) failures.add("$scenario/$pair/$kind")
                    }
                }
            }
        }
        assertTrue("Failed runs: $failures", failures.isEmpty())
    }

    private suspend fun measure(source: String, settings: ProviderSettings, scenario: String, kind: AgentEngineKind,
        pair: Int, root: File, project: ProjectRecoveryFixture? = null): JSONObject {
        val mode = if (project != null) TaskMode.PROJECT else TaskMode.CODE
        val version = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
        val stages = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Boolean>>()
        if (scenario == "rebuild" && version >= 22L) {
            EnginePerformanceTools.observe(requireNotNull(project).project, null) { stage, hit -> stages.add(stage to hit) }
        }
        val workspace: SampleTools = project?.tools ?: CodingWorkspace(app, root, seedCheckout = scenario == "java") {}
        val marker = digest("build-channel-$pair").take(10)
        val task = when (scenario) {
            "read" -> {
                workspace.writeFile(MAIN, "package lab.sample\nconst val BUILD_CHANNEL = \"$marker\"\n")
                "Read $MAIN with read_file. Reply only with the exact BUILD_CHANNEL value without quotes."
            }
            "rebuild" -> "First run test_project. Wait for its result. If the tests passed, use build_apk to create " +
                "a signed debug APK of the same project. Do not edit any files. Report both results briefly."
            "apk" -> "Read $RECOVERY_COUNTER_PATH and $RECOVERY_TEST_PATH using read_file. " +
                "Our increment function fails the test. Use replace_in_file to fix the implementation. " +
                "Do not edit tests. Run build_apk to test and sign the Android app, then report the result briefly."
            "java" -> "The Checkout discount test is failing. First call read_source to inspect the Java source and tests. " +
                "Fix the implementation with patch_source, then call compile_test. Do not change tests. " +
                "After the checks pass report the outcome briefly."
            else -> {
                workspace.writeFile(MAIN, KOTLIN_SOURCE)
                workspace.writeFile(TEST, KOTLIN_TEST)
                "Read $MAIN and $TEST with read_file. " +
                    "Fix afterPenalty in $MAIN with write_file so all tests pass. Do not edit tests. " +
                    "Use compile_test to check the fix and then report the outcome briefly."
            }
        }
        val enabled = when (scenario) {
            "read" -> setOf("read_file")
            "rebuild" -> setOf("test_project", "build_apk")
            "apk" -> setOf("read_file", "replace_in_file", "build_apk")
            "java" -> setOf("read_source", "patch_source", "compile_test")
            else -> setOf("read_file", "write_file", "compile_test")
        }
        fun snapshot(): Map<String, String> {
            val files = if (project == null) workspace.listFiles().lines() else listOf(RECOVERY_COUNTER_PATH, RECOVERY_TEST_PATH)
            return files.associateWith(workspace::readFile)
        }
        val before = snapshot()
        val readBeforeWrite = mutableSetOf<String>()
        val seen = mutableListOf<String>()
        val checks = mutableListOf<String>()
        val codes = mutableListOf<Int>()
        val events = mutableListOf<String>()
        val connections = AtomicInteger()
        val upstream = AtomicLong()
        val firstRequest = AtomicLong()
        val requestBytes = AtomicLong()
        val tokens = AtomicLong()
        val tokenReports = AtomicInteger()
        var toolsNs = 0L
        val requestSamples = EngineRequestSamples()
        val client = OkHttpClient.Builder().addInterceptor(requestSamples).apply {
            if (source == "local") trustLoopbackCertificate()
            eventListenerFactory {
                object : EventListener() {
                    private var begin = 0L
                    override fun callStart(call: Call) {
                        begin = now()
                        firstRequest.compareAndSet(0, begin)
                        requestBytes.addAndGet(call.request().body?.contentLength() ?: 0L)
                    }
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connections.incrementAndGet()
                    }
                    override fun responseHeadersEnd(call: Call, response: okhttp3.Response) { codes.add(response.code) }
                    override fun callEnd(call: Call) { upstream.addAndGet(now() - begin) }
                    override fun callFailed(call: Call, ioe: IOException) { upstream.addAndGet(now() - begin) }
                }
            }
            if (source == "fixture") addInterceptor(EngineReplay(scenario, marker, enabled))
        }.build()
        var status = "failed"
        var requests = 0
        var detail = ""
        val resources = TurnResources()
        val start = now()
        val result = try {
            ProjectRecoveryTools.measuredProvider(settings, mode, enabled, client, 12, requestSamples) { count ->
                tokens.addAndGet(count)
                tokenReports.incrementAndGet()
            }.use { provider ->
                try {
                    EngineSession(app, kind).run(tools = workspace, workspace = root, provider = provider,
                        model = settings.model, task = task, mode = mode, restrictedTools = enabled, log = events::add,
                        onToolResult = { name, input, result ->
                            val passed = result["success"] == kotlinx.serialization.json.JsonPrimitive(true)
                            if (passed && name == "read_file" && "write_file" !in seen && "replace_in_file" !in seen) {
                                readBeforeWrite.add(input.getValue("path").jsonPrimitive.content)
                            }
                            checks.add(if (passed) name else "!$name")
                        },
                        toolGate = AgentToolGate { name, _, approve, action ->
                            approve()
                            seen.add(name)
                            val begin = now()
                            try { action() } finally { toolsNs += now() - begin }
                        },
                        authorizeTool = { name, input ->
                            val path = input["path"]?.jsonPrimitive?.content
                            if (name !in enabled || (name == "read_file" && path !in before) ||
                                (name == "write_file" && path != MAIN) ||
                                (name == "replace_in_file" && path != RECOVERY_COUNTER_PATH)) {
                                throw ToolApprovalDenied("Benchmark operation outside the seeded workspace")
                            }
                        })
                } finally {
                    requests = provider.requestCount
                }
            }.also { status = it.status }
        } catch (failure: Exception) {
            detail = failure.javaClass.simpleName
            null
        }
        val elapsed = now() - start
        val samples = resources.finish(start, elapsed)
        val engineOk = if (kind == AgentEngineKind.CODEX) events.any { "启动 Codex app-server" in it }
            else events.any { "AAH 回合已开始" in it } && events.none { "启动 Codex" in it }
        val after = snapshot()
        val changed = after.keys.filter { before[it] != after[it] }
        // The independent read-back and JUnit run are excluded from the measured interval.
        val verified = when (scenario) {
            "read" -> before == after && MAIN in readBeforeWrite && result?.message?.trim() == marker
            "rebuild" -> {
                requireNotNull(project)
                changed.isEmpty() && checks == listOf("test_project", "build_apk") &&
                    project.testCalls.get() == 1 && project.buildCalls.get() == 1 &&
                    project.reports.any { "Tests run: 1, Failures: 0" in it } &&
                    runCatching { project.assertSignedApk() }.isSuccess
            }
            "apk" -> {
                requireNotNull(project)
                val validArtifact = runCatching { project.assertSignedApk() }.isSuccess
                validArtifact && changed == listOf(RECOVERY_COUNTER_PATH) && readBeforeWrite == before.keys &&
                    "replace_in_file" in checks && checks.lastIndexOf("build_apk") > checks.indexOfLast {
                        it.removePrefix("!") == "replace_in_file"
                    } && checks.lastOrNull { it.removePrefix("!") == "build_apk" } == "build_apk" &&
                    project.reports.any { "Tests run: 1, Failures: 0" in it }
            }
            else -> {
                val write = if (scenario == "java") "patch_source" else "write_file"
                val checked = runCatching { workspace.compileTest() }.getOrNull()
                val sourcePath = if (scenario == "java") "src/main/java/lab/sample/Checkout.java" else MAIN
                changed == listOf(sourcePath) && before.keys == after.keys && write in seen &&
                    (scenario != "kotlin" || readBeforeWrite == before.keys) &&
                    seen.indexOf(if (scenario == "java") "read_source" else "read_file") in 0 until seen.indexOf(write) &&
                    checks.lastIndexOf("compile_test") > checks.indexOfLast { it.removePrefix("!") == write } &&
                    checks.lastOrNull { it.removePrefix("!") == "compile_test" } == "compile_test" && write in checks &&
                    checked?.contains("Tests run: 2, Failures: 0") == true
            }
        }
        val inputHash = digest(JSONArray().put(task).apply {
            before.toSortedMap().forEach { (path, text) -> put(path).put(text) }
        }.toString())
        return JSONObject().put("source", source).put("scenario", scenario).put("pair", pair)
            .put("version", version)
            .apply {
                if (stages.isNotEmpty()) put("cacheStages", JSONObject().apply {
                    for ((stage, calls) in stages.groupBy { it.first }) put(stage, JSONArray(calls.map { it.second }))
                })
            }
            .put("reasoning", settings.reasoningEffort.name)
            .put("outputLimit", settings.maxOutputTokens ?: JSONObject.NULL)
            .put("requestSamples", requestSamples.json())
            .put("resources", samples)
            .put("model", settings.model).put("engine", kind.name).put("inputSha256", inputHash)
            .put("status", status).put("exception", detail).put("engineConfirmed", engineOk)
            .put("checks", JSONArray(checks)).put("http", JSONArray(codes))
            .put("changed", JSONArray(changed)).put("readsBeforeEdit", JSONArray(readBeforeWrite))
            .put("verified", verified).put("passed", status == "completed" && engineOk && verified)
            .put("wallMs", millis(elapsed)).put("requests", requests)
            .put("connections", connections.get()).put("requestBytes", requestBytes.get())
            .put("firstRequestMs", firstRequest.get().takeIf { it > 0 }?.let { millis(it - start) } ?: JSONObject.NULL)
            .put("tokenReports", tokenReports.get()).put("tokens", tokens.get().takeIf { tokenReports.get() > 0 } ?: JSONObject.NULL)
            .put("tools", JSONArray(seen)).put("toolMs", millis(toolsNs)).put("upstreamMs", millis(upstream.get()))
    }

    private fun OkHttpClient.Builder.trustLoopbackCertificate() {
        val bytes = Base64.decode(requireNotNull(args.getString("aahLocalCertificate")), Base64.DEFAULT)
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(bytes.inputStream())
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("bench", cert)
        }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val trust = tm.trustManagers.filterIsInstance<X509TrustManager>().single()
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        sslSocketFactory(ssl.socketFactory, trust)
    }

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun now() = SystemClock.elapsedRealtimeNanos()
    private fun millis(value: Long) = value / 1_000_000

    companion object {
        const val MAIN = "src/main/kotlin/lab/sample/Score.kt"
        const val TEST = "src/test/kotlin/lab/sample/ScoreTest.kt"
        const val KOTLIN_SOURCE = "package lab.sample\nfun afterPenalty(points: Int, penalty: Int): Int = points + penalty\n"
        private const val KOTLIN_TEST = """package lab.sample
import org.junit.Assert.assertEquals
import org.junit.Test
class ScoreTest {
    @Test fun subtractsPenalty() = assertEquals(9, afterPenalty(13, 4))
    @Test fun cannotGoNegative() = assertEquals(0, afterPenalty(2, 5))
}
"""
    }
}
