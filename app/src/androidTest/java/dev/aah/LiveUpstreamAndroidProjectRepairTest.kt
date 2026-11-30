package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.CodexProvider
import dev.aah.lab.EngineSession
import dev.aah.lab.ModelVault
import dev.aah.lab.SampleTools
import dev.aah.lab.TaskMode
import dev.aah.lab.ToolApprovalDenied
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveUpstreamAndroidProjectRepairTest {
    @Test fun repairsCompletionPercentageInDisposableUpstreamCopy() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("liveFieldRepair") == "true" && arguments.getString("compilerFeedback") != "true")
        val name = requireNotNull(arguments.getString("fieldProject")) { "Pass the prepared repair project name" }

        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val results = FieldResults()
            val project = openFieldProject(app, name, repair = true)
            val sourceBefore = readFieldFile(app, project, SOURCE_PATH)
            check(EDITED in sourceBefore) { "The repair copy must contain the injected completion percentage bug" }
            requirePinnedFieldFile(SOURCE_PATH, sourceBefore.replace(EDITED, ORIGINAL))
            val testBefore = readPinnedFieldFile(app, project, STATS_TEST_PATH)
            val settings = requireNotNull(ModelVault(app).load()) { "Save the DeepSeek model configuration in AAH first" }
            require(URI(settings.base).host.equals("api.deepseek.com", ignoreCase = true)) {
                "This test requires the official DeepSeek endpoint"
            }
            val workspace = Files.createTempDirectory(app.cacheDir.toPath(), "field-repair-").toFile()
            try {
                val relayFailure = AtomicReference<String?>()
                CodexProvider(settings, ALLOWED_TOOLS, TaskMode.PROJECT) { relayFailure.set(it) }.use { provider ->
                    fun redact(text: String) = text.replace(settings.key, "[redacted]").replace(provider.token, "[redacted]")
                    val artifact = AtomicReference<File?>()
                    val projectTools = ProjectRecoveryTools.open(app, project,
                        { results.record("repair_project_tool", "INFO", redact(it)) }, { artifact.set(it) })
                    val readPaths = mutableSetOf<String>()
                    val writePaths = mutableSetOf<String>()
                    var toolCalls = 0
                    var buildAfterWrites = false
                    var buildCalls = 0
                    var denied = 0
                    val tools = object : SampleTools {
                        override fun readFile(path: String): String = projectTools.readFile(path).also { readPaths.add(path) }

                        override fun writeFile(path: String, content: String): String =
                            projectTools.writeFile(path, content).also { writePaths.add(path) }

                        override fun replaceInFile(path: String, old: String, new: String): String =
                            projectTools.replaceInFile(path, old, new).also { writePaths.add(path) }

                        override suspend fun buildApk(): String {
                            buildCalls++
                            buildAfterWrites = writePaths == ALLOWED_PATHS
                            results.record("repair_build", "ATTEMPTED", "afterBothWrites=$buildAfterWrites")
                            return try {
                                val response = checkNotNull(withTimeoutOrNull(60_000) { projectTools.buildApk() }) {
                                    "The on-device build exceeded 60 seconds"
                                }
                                val apk = artifact.get()
                                val published = apk?.isFile == true && apk.length() > 0
                                results.record("repair_build", if (published) "APK_PUBLISHED" else "NO_APK", redact(response))
                                response
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                results.record("repair_build", "THREW", "${failure.javaClass.simpleName}: " +
                                    redact(failure.message.orEmpty()))
                                throw failure
                            }
                        }
                    }
                    try {
                        provider.start()
                        results.record("repair_authorization", "SCOPED", "Two pinned files, one build, " +
                            "$MAX_TOOL_CALLS tool calls, ${TaskMode.PROJECT.modelRequests} model requests, 240 seconds")
                        val result = withTimeoutOrNull(240_000) {
                            EngineSession(app).run(
                                provider.endpoint, provider.token, tools, workspace, {},
                                task = TASK, model = settings.model, mode = TaskMode.PROJECT,
                                authorizeTool = { tool, arguments ->
                                    val path = (arguments["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                                    val allowed = when {
                                        tool == "build_apk" -> buildCalls < 1
                                        tool in WRITE_TOOLS && buildCalls > 0 -> false
                                        tool in ALLOWED_TOOLS && path != null -> path in ALLOWED_PATHS
                                        else -> false
                                    }
                                    if (!allowed || ++toolCalls > MAX_TOOL_CALLS) {
                                        denied++
                                        throw ToolApprovalDenied("The repair tool call exceeded the approved scope or limit")
                                    }
                                    results.record("repair_tool_call", "ALLOWED", "$tool ${path?.substringAfterLast('/').orEmpty()}".trimEnd())
                                },
                            )
                        }
                        results.record("repair_model", result?.status ?: "TIMEOUT", redact(result?.message.orEmpty()))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        results.record("repair_model", "THREW", "${failure.javaClass.simpleName}: " +
                            redact(failure.message.orEmpty()))
                    } finally {
                        relayFailure.get()?.let { results.record("repair_relay", "FAILED", redact(it)) }
                        results.record("repair_counts", "INFO", "modelRequests=${provider.requestCount} " +
                            "toolCalls=$toolCalls reads=${readPaths.size} writes=${writePaths.size} builds=$buildCalls denied=$denied")
                    }

                    val sourceAfter = readFieldFile(app, project, SOURCE_PATH)
                    val testAfter = readFieldFile(app, project, STATS_TEST_PATH)
                    val minimal = sourceAfter != sourceBefore &&
                        removeSpace(EDITED) !in removeSpace(sourceAfter) &&
                        COMPLETION_LINE.findAll(sourceAfter).count() == 1 &&
                        COMPLETION_LINE.replace(sourceBefore.replace("\r\n", "\n"), "") ==
                        COMPLETION_LINE.replace(sourceAfter.replace("\r\n", "\n"), "")
                    val regressionAdded = addsRegressionTest(testBefore, testAfter)
                    results.record("repair_source_file", if (minimal) "UPDATED" else "FAILED", SOURCE_PATH)
                    results.record("repair_test_file", if (regressionAdded) "UPDATED" else "FAILED", STATS_TEST_PATH)
                    check(minimal && regressionAdded && readPaths == ALLOWED_PATHS &&
                        writePaths == ALLOWED_PATHS && buildAfterWrites && buildCalls == 1 && denied == 0) {
                        "The requested repair, regression test, or build attempt is missing. See $FIELD_TAG."
                    }
                }
            } finally {
                workspace.deleteRecursively()
            }
        }
    }

    @Test fun continuesWithDesktopCompilerFeedback() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("compilerFeedback") == "true")
        val name = requireNotNull(arguments.getString("fieldProject")) { "Pass the original repair project name" }

        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val results = FieldResults()
            val project = openFieldProject(app, name, repair = true)
            val initialBytes = fixtureBytes(app, project, STATS_TEST_PATH)
            val initialHash = fieldSha256(initialBytes)
            check(initialHash == FIRST_TRIAL_TEST_SHA) { "The test file differs from the first tablet repair: $initialHash" }
            val initial = initialBytes.toString(Charsets.UTF_8)
            val normalized = initial.replace("\r\n", "\n")
            val expected = normalized.replace(DUPLICATE_ANNOTATION, DUPLICATE_ANNOTATION.removePrefix("    @Test\n"))
            check(expected != normalized)
            val sourceBytes = fixtureBytes(app, project, SOURCE_PATH)
            results.record("feedback_fixture", "OK", "First tablet repair SHA-256=$initialHash")

            val settings = requireNotNull(ModelVault(app).load()) { "Save the DeepSeek model configuration in AAH first" }
            require(URI(settings.base).host.equals("api.deepseek.com", ignoreCase = true)) {
                "This test requires the official DeepSeek endpoint"
            }
            val workspace = Files.createTempDirectory(app.cacheDir.toPath(), "field-feedback-").toFile()
            try {
                val relayFailure = AtomicReference<String?>()
                CodexProvider(settings, FEEDBACK_TOOLS, TaskMode.PROJECT) { relayFailure.set(it) }.use { provider ->
                    fun redact(text: String) = text.replace(settings.key, "[redacted]").replace(provider.token, "[redacted]")
                    val projectTools = ProjectRecoveryTools.open(app, project,
                        { results.record("feedback_project_tool", "INFO", redact(it)) }, {})
                    var reads = 0
                    var replacements = 0
                    var calls = 0
                    val tools = object : SampleTools {
                        override fun readFile(path: String): String = projectTools.readFile(path).also { reads++ }

                        override fun replaceInFile(path: String, old: String, new: String): String {
                            return projectTools.replaceInFile(path, old, new).also { replacements++ }
                        }
                    }
                    var completed = false
                    try {
                        provider.start()
                        results.record("feedback_model_id", "INFO", redact(settings.model))
                        results.record("feedback_authorization", "SCOPED", "read_file and replace_in_file for StatisticsUtilsTest.kt")
                        val result = withTimeoutOrNull(150_000) {
                            EngineSession(app).run(
                                provider.endpoint, provider.token, tools, workspace, {},
                                task = FEEDBACK_TASK, model = settings.model, mode = TaskMode.PROJECT,
                                authorizeTool = { tool, arguments ->
                                    val path = (arguments["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                                    if (tool !in FEEDBACK_TOOLS || path != STATS_TEST_PATH || ++calls > 10) {
                                        throw ToolApprovalDenied("Only the existing regression test may be read or patched")
                                    }
                                    results.record("feedback_tool_call", "ALLOWED", tool)
                                },
                            )
                        }
                        completed = result?.status == "completed"
                        results.record("feedback_model", result?.status ?: "TIMEOUT", redact(result?.message.orEmpty()))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        results.record("feedback_model", "THREW", "${failure.javaClass.simpleName}: " +
                            redact(failure.message.orEmpty()))
                    } finally {
                        relayFailure.get()?.let { results.record("feedback_relay", "FAILED", redact(it)) }
                        results.record("feedback_counts", "INFO", "modelRequests=${provider.requestCount} " +
                            "toolCalls=$calls reads=$reads replacements=$replacements")
                    }
                    val finalBytes = fixtureBytes(app, project, STATS_TEST_PATH)
                    val final = finalBytes.toString(Charsets.UTF_8).replace("\r\n", "\n")
                    val testCount = final.lineSequence().count { it.trim() == "@Test" }
                    val sourceUnchanged = fixtureBytes(app, project, SOURCE_PATH).contentEquals(sourceBytes)
                    val fixed = final == expected && testCount == 5 && sourceUnchanged
                    results.record("feedback_verify", if (fixed) "OK" else "FAILED",
                        "testCount=$testCount sourceUnchanged=$sourceUnchanged SHA-256=${fieldSha256(finalBytes)}")
                    check(completed && replacements > 0 && fixed) {
                        "The compiler feedback was not resolved as requested. See $FIELD_TAG."
                    }
                }
            } finally {
                workspace.deleteRecursively()
            }
        }
    }

    private fun addsRegressionTest(before: String, after: String): Boolean {
        val previous = before.lineSequence().filter(String::isNotBlank).toList()
        var retained = 0
        val added = after.lineSequence().filter(String::isNotBlank).filter { line ->
            if (line != previous.getOrNull(retained)) true else {
                retained++
                false
            }
        }.toList()
        return retained == previous.size && added.count { it.trimStart().startsWith("@Test") } == 1 &&
            added.any { "completedTasksPercent" in it } && added.any(TWENTY_FIVE_PERCENT::containsMatchIn)
    }

    private fun removeSpace(text: String) = text.filterNot(Char::isWhitespace)

    private companion object {
        val WRITE_TOOLS = setOf("replace_in_file", "write_file")
        val ALLOWED_TOOLS = WRITE_TOOLS + setOf("read_file", "build_apk")
        val FEEDBACK_TOOLS = setOf("read_file", "replace_in_file")
        val ALLOWED_PATHS = setOf(SOURCE_PATH, STATS_TEST_PATH)
        val COMPLETION_LINE = Regex("(?m)^[ \t]*completedTasksPercent[ \t]*=[^\n]+")
        val TWENTY_FIVE_PERCENT = Regex("""\b25(?:\.0+)?[fF]\b""")
        const val FIRST_TRIAL_TEST_SHA = "9FC58390384B5E507B298089C21258A7BE9936A22A34C2C5B90714A739F74AC1"
        const val DUPLICATE_ANNOTATION = "    @Test\n    @Test\n    fun getActiveAndCompletedStats_oneCompletedThreeActive"
        const val FEEDBACK_TASK = "Continue the prior repair on the same project copy. Use read_file on $STATS_TEST_PATH. " +
            "Desktop Gradle task :app:compileDebugUnitTestKotlin returned: " +
            "StatisticsUtilsTest.kt:84:5 This annotation is not repeatable. " +
            "Fix only that error using replace_in_file and retain all five JUnit test cases. " +
            "The desktop will rerun Gradle after the edit. Compilation is unavailable in this tool session. " +
            "Read back the updated test file and state what changed."
        const val MAX_TOOL_CALLS = 14
        const val TASK = "Read both files with read_file before editing. " +
            "$SOURCE_PATH has a bug that reports 100% completed for every nonempty list. " +
            "Fix only the completion calculation line. In $STATS_TEST_PATH, add one JUnit regression test " +
            "in the existing class with one completed and three active tasks and assert 25% completed. " +
            "Preserve the existing tests and their style. Prefer replace_in_file for both edits. " +
            "After both edits, call build_apk exactly once and report what the tool actually returned. " +
            "If the device cannot build the upstream project, report that error and stop. Keep the answer under 120 words."
    }
}
