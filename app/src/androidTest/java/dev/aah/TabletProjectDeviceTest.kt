package dev.aah

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.AgentEngineKind
import dev.aah.lab.AgentToolGate
import dev.aah.lab.EngineSession
import dev.aah.lab.ModelVault
import dev.aah.lab.ProviderSettings
import dev.aah.lab.TaskMode
import dev.aah.lab.ToolApprovalDenied
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real, opt-in cloud turns. Each generated project is confined to a fresh, disposable SAF child. */
@RunWith(AndroidJUnit4::class)
class TabletProjectDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val app = runner.targetContext
    private val tools = setOf("list_files", "read_file", "read_project_lines", "write_file", "replace_in_file", "build_apk")
    private val tagPattern = Regex("lab14-[a-z0-9-]{1,48}")
    private val records = File(app.filesDir, "tablet-acceptance")

    @Test fun projectTurn() {
        val task = args.getString("aahProject")
        assumeTrue(task in setOf("ledger", "history", "receipt", "budget"))
        val dry = args.getString("aahDryRun") == "true"
        assumeTrue(dry || args.getString("aahLiveProject") == "true")
        val which = requireNotNull(task)
        val parent = args.getString("aahParent")?.also { require(tagPattern.matches(it)) }
        require(which != "budget" || parent != null)
        require(which != "receipt" || parent == null)
        val scenario = when (which) {
            "ledger" -> ledgerScenario()
            "budget" -> budgetScenario()
            "history" -> historyScenario(requireNotNull(args.getString("aahCounterSource")))
            else -> repairScenario()
        }
        awaitTabletForeground()
        val kind = AgentEngineKind.valueOf(requireNotNull(args.getString("aahEngine")))
        val config = if (dry) null else requireNotNull(ModelVault(app).load()).also(::requireFlashSettings)
        val tag = requireNotNull(args.getString("aahTag")).also { require(tagPattern.matches(it)) }
        val archive = File(records, tag)
        check(!archive.exists()) { "Select a new run label" }
        ProjectRecoveryFixture.openTemplate(scenario.packageName, scenario.title).use { fixture ->
            val saved = parent?.let { File(records, it) }
            val prior = saved?.let { JSONObject(File(it, "receipt.json").readText()) }
            val recheck = prior?.getString("scenario") == which
            val previousHash = prior?.getString("finalSha256")
            for ((path, text) in scenario.initial) {
                // The pinned counter must build with its original test before installing the extra acceptance suite.
                if (dry && !recheck && which == "history" && path.endsWith("/HistoryAcceptanceTest.kt")) {
                    runBlocking { fixture.tools.buildApk() }
                    fixture.assertSignedApk(scenario.packageName, "MainActivity")
                    check(fixture.reports.any { "Tests run: 1, Failures: 0" in it })
                }
                fixture.tools.writeFile(path, text)
            }
            if (saved != null && prior != null) {
                check(prior.getString("engine") == kind.name && prior.getString("package") == scenario.packageName)
                if (!recheck) check(which == "budget" && prior.getString("scenario") == "ledger" && prior.getBoolean("passed")) {
                    "Expected a verified first version from this engine"
                }
                val restored = JSONObject(File(saved, "sources.json").readText())
                val inputs = restored.keys().asSequence().associateWith { restored.getString(it) }
                check(initialHash("", inputs) == previousHash)
                scenario.allowed.filter(inputs::containsKey).forEach { fixture.tools.writeFile(it, inputs.getValue(it)) }
                if (which == "budget") {
                    if (!recheck) check(fixture.sources().filterKeys { !it.endsWith("/BudgetAcceptanceTest.kt") } == inputs)
                    fixture.tools.replaceInFile("app/build.gradle.kts", "versionCode = 1", "versionCode = 2")
                }
            }
            val original = fixture.sources()
            if (recheck) {
                check(initialHash("", original) == previousHash) { "Restored files differ from saved sources" }
            } else {
                check(scenario.initial.all { (path, text) -> original[path] == text })
            }
            val request = if (!recheck || dry) scenario else if (which == "budget") scenario.copy(prompt = """
                这是同一工程的续作，上一轮的修改已完整恢复。检查已经实现和缺失的功能，补齐界面、持久化和交互。
                单元测试只覆盖金额计算，不能用编译成功代替界面开发。只写 MainActivity.kt、Ledger.kt、Storage.kt。
                不允许修改资源、权限或测试。沿用已实现的代码，完成后调用 build_apk。
                原需求
                ${scenario.prompt}
            """.trimIndent()) else scenario.copy(prompt = """
                上一轮的源码已完整恢复。先调用 build_apk 获取真实诊断，禁止改动测试、AndroidManifest.xml、资源、构建脚本及依赖。
                只允许修改 ${scenario.allowed.joinToString { it.substringAfterLast('/') }}。不要重写已经正确的部分，优先用短的精确补丁修复。
                构建成功就停止，不安装也无需改文件。
                原需求
                ${scenario.prompt}
            """.trimIndent())
            val hash = initialHash(request.prompt, original)
            val report = JSONObject().put("scenario", which).put("engine", kind.name)
                .put("inputSha256", hash).put("label", tag).put("package", scenario.packageName)
            if (parent != null) report.put("parent", parent).put("parentSha256", previousHash)
            if (config == null && !recheck) {
                report.put("source", "offline").put("seedFiles", original.size)
                send("aahSeed", report)
                return
            }
            check(archive.mkdirs())
            val result = if (config == null) {
                val start = SystemClock.elapsedRealtime()
                val checkBuild = runCatching { runBlocking { fixture.tools.buildApk() } }
                val failure = checkBuild.exceptionOrNull()
                report.put("source", "offline-build").put("status", if (failure == null) "completed" else "failed")
                    .put("wallMs", SystemClock.elapsedRealtime() - start).put("builds", fixture.buildCalls.get())
                    .put("requests", 0).put("tokens", JSONObject.NULL)
                if (failure != null) {
                    val diagnostics = failure.message.orEmpty().replace(app.dataDir.path, "[app]")
                        .replace("/data/data/dev.aah/", "[app]/").take(1800)
                    report.put("exception", failure.javaClass.simpleName).put("diagnostic", diagnostics)
                }
                checkBuild.isSuccess
            } else {
                runBlocking { measure(kind, config, fixture, request, original, report) }
            }
            val after = fixture.sources()
            val changed = (original.keys + after.keys).filter { original[it] != after[it] }
            val valid = (if (config == null) changed.isEmpty() else recheck || changed.isNotEmpty()) &&
                changed.all { it in scenario.allowed } &&
                original.keys.all(after::containsKey) && after.getValue(scenario.main + "MainActivity.kt").isNotBlank()
            val tests = "Tests run: ${scenario.expectedTests}, Failures: 0"
            val passedTests = fixture.reports.lastOrNull { "Tests run:" in it }?.contains(tests) == true
            val output = runCatching { fixture.assertSignedApk(scenario.packageName, "MainActivity") }.getOrNull()
            val signed = output?.let { file ->
                val apk = file.copyTo(File(archive, "app.apk"))
                val sha = MessageDigest.getInstance("SHA-256")
                apk.inputStream().buffered().use { stream ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val n = stream.read(buffer)
                        if (n < 0) break
                        sha.update(buffer, 0, n)
                    }
                }
                report.put("apkSha256", sha.digest().joinToString("") { "%02x".format(it) })
                true
            } ?: false
            val passed = result && valid && passedTests && signed
            report.put("changed", JSONArray(changed)).put("onlyAllowedChanges", valid)
                .put("expectedTests", scenario.expectedTests).put("testsPassed", passedTests)
                .put("signed", signed).put("passed", passed).put("finalSha256", initialHash("", after))
            File(archive, "input.json").writeText(JSONObject(original).toString())
            File(archive, "sources.json").writeText(JSONObject(after).toString())
            File(archive, "receipt.json").writeText(report.toString())
            send("aahProjectResult", report)
            assertTrue("Model or artifact verification failed. See aahProjectResult.", passed)
        }
    }

    private suspend fun measure(
        kind: AgentEngineKind, settings: ProviderSettings, fixture: ProjectRecoveryFixture, task: TabletScenario,
        original: Map<String, String>, report: JSONObject,
    ): Boolean {
        val messages = mutableListOf<String>()
        val events = JSONArray()
        val tokens = AtomicLong()
        val usages = AtomicInteger()
        val network = JSONArray()
        val requestSamples = EngineRequestSamples()
        val client = OkHttpClient.Builder().addInterceptor(requestSamples).addNetworkInterceptor { chain ->
            chain.proceed(chain.request()).also { network.put(it.code) }
        }.build()
        val resources = TurnResources()
        var status = "failed"
        var requests = 0
        var lastBuild = false
        var firstAction: String? = null
        var repairs = 0
        var elapsedTools = 0L
        val start = SystemClock.elapsedRealtimeNanos()
        val limit = if (args.getString("aahProjectBudget") == "standard") TaskMode.PROJECT.modelRequests else 12
        report.put("requestLimit", limit)
        ProjectRecoveryTools.measuredProvider(settings, TaskMode.PROJECT, tools, client, limit, requestSamples) { count ->
            tokens.addAndGet(count)
            usages.incrementAndGet()
        }.use { provider ->
            try {
                val result = EngineSession(app, kind).run(
                    tools = fixture.tools, provider = provider, workspace = fixture.workspace, log = messages::add,
                    task = task.prompt, model = settings.model, mode = TaskMode.PROJECT, restrictedTools = tools,
                    toolGate = AgentToolGate { name, _, approve, action ->
                        approve()
                        if (firstAction == null) firstAction = name
                        val mark = SystemClock.elapsedRealtimeNanos()
                        try { action() } finally { elapsedTools += SystemClock.elapsedRealtimeNanos() - mark }
                    },
                    authorizeTool = { name, input ->
                        val path = input["path"]?.jsonPrimitive?.content
                        val ok = when (name) {
                            "list_files" -> true
                            "read_file", "read_project_lines" -> path in original || path in task.allowed
                            "write_file", "replace_in_file" -> path in task.allowed
                            "build_apk" -> fixture.buildCalls.get() < 5
                            else -> false
                        }
                        if (!ok) {
                            report.put("deniedTool", name).put("deniedFile", when (path) {
                                null -> "none"
                                in original -> path.substringAfterLast('/')
                                else -> "outside the fixture"
                            })
                            throw ToolApprovalDenied("Outside the authorized test changes or build budget")
                        }
                    },
                    onToolResult = { name, input, response ->
                        val ok = response["success"] == JsonPrimitive(true)
                        if (name in setOf("write_file", "replace_in_file", "build_apk")) {
                            lastBuild = name == "build_apk" && ok
                        }
                        val event = JSONObject().put("tool", name).put("ok", ok)
                            .put("ms", (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000)
                        input["path"]?.jsonPrimitive?.content?.let { event.put("file", it.substringAfterLast('/')) }
                        events.put(event)
                        send("aahStep", event)
                    },
                    continueRepair = {
                        if (lastBuild || repairs >= 3 || fixture.buildCalls.get() >= 5) null else {
                            repairs++
                            "尚无修改后通过测试的签名 APK。请根据工具诊断检查当前实现，修复问题后执行 build_apk，不要改测试。"
                        }
                    },
                )
                status = result.status
            } catch (failure: Exception) {
                report.put("exception", failure.javaClass.simpleName)
            } finally {
                requests = provider.requestCount
            }
        }
        val elapsed = SystemClock.elapsedRealtimeNanos() - start
        val rust = messages.any { "启动 Codex app-server" in it }
        val engineConfirmed = if (kind == AgentEngineKind.CODEX) rust else !rust && messages.any { "AAH 回合已开始" in it }
        val observedFailure = task.id != "receipt" || firstAction == "build_apk" &&
            events.length() > 0 && !events.getJSONObject(0).getBoolean("ok")
        report.put("source", "configured").put("model", settings.model).put("status", status)
            .put("version", fixture.app.packageManager.getPackageInfo(fixture.app.packageName, 0).longVersionCode)
            .put("requestSamples", requestSamples.json())
            .put("engineConfirmed", engineConfirmed).put("wallMs", elapsed / 1_000_000).put("toolMs", elapsedTools / 1_000_000)
            .put("resources", resources.finish(start, elapsed)).put("requests", requests)
            .put("tokenReports", usages.get()).put("tokens", tokens.get()).put("http", network)
            .put("firstAction", firstAction).put("builds", fixture.buildCalls.get()).put("repairPrompts", repairs)
            .put("lastBuildPassed", lastBuild).put("observedInitialFailure", observedFailure).put("events", events)
        return status == "completed" && engineConfirmed && lastBuild && observedFailure
    }

    private fun send(name: String, json: JSONObject) {
        runner.sendStatus(2, Bundle().apply { putString(name, json.toString()) })
    }
}
