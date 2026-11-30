package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.CodexProvider
import dev.aah.lab.EngineSession
import dev.aah.lab.ModelVault
import dev.aah.lab.SampleTools
import dev.aah.lab.TaskMode
import dev.aah.lab.ToolApprovalDenied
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
class LiveUpstreamAndroidProjectFieldTest {
    @Test fun readsPinnedPublicProjectWithSavedDeepSeek() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("liveField") == "true")
        val name = requireNotNull(arguments.getString("fieldProject")) { "Pass the prepared field project name" }

        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val results = FieldResults()
            val project = openFieldProject(app, name)
            val pinned = listOf(README, SOURCE_PATH).associateWith { readPinnedFieldFile(app, project, it) }
            val projectTools = ProjectRecoveryTools.open(app, project, {}, {})
            val settings = requireNotNull(ModelVault(app).load()) { "Save the DeepSeek model configuration in AAH first" }
            require(URI(settings.base).host.equals("api.deepseek.com", ignoreCase = true)) {
                "This test requires the official DeepSeek endpoint"
            }
            val workspace = Files.createTempDirectory(app.cacheDir.toPath(), "field-live-").toFile()
            try {
                val relayFailure = AtomicReference<String?>()
                CodexProvider(settings, setOf(READ_TOOL), TaskMode.PROJECT) { relayFailure.set(it) }.use { provider ->
                    val readsByPath = mutableMapOf<String, ReadResult>()
                    var attempts = 0
                    var denied = 0
                    fun redact(text: String) = text.replace(settings.key, "[redacted]").replace(provider.token, "[redacted]")
                    val tools = object : SampleTools {
                        override fun readFile(path: String): String {
                            val expected = pinned[path] ?: throw ToolApprovalDenied("This path is outside the approved fixture")
                            attempts++
                            return try {
                                projectTools.readFile(path).also { content ->
                                    check(content == expected) { "Project content differs from the pinned public file" }
                                    readsByPath[path] = ReadResult("OK", "${content.lineSequence().count()} lines")
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                readsByPath[path] = ReadResult("FAILED", "${failure.javaClass.simpleName}: " +
                                    redact(failure.message.orEmpty()))
                                throw failure
                            }
                        }
                    }
                    var concluded = false
                    try {
                        provider.start()
                        results.record("live_authorization", "READ_ONLY", "Provided only $READ_TOOL, limited to two pinned paths")
                        val result = withTimeoutOrNull(180_000) {
                            EngineSession(app).run(
                                provider.endpoint, provider.token, tools, workspace, {},
                                task = TASK, model = settings.model, mode = TaskMode.PROJECT,
                                allowTransportContinuation = provider::canContinueAfterTransportFailure,
                                authorizeTool = { tool, arguments ->
                                    val path = (arguments["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                                    if (tool != READ_TOOL || path == null || path !in pinned) {
                                        denied++
                                        throw ToolApprovalDenied("Only the two pinned public files may be read")
                                    }
                                },
                            )
                        }
                        concluded = result?.let { it.status == "completed" && it.message.isNotBlank() } == true
                        results.record("live_model", result?.status ?: "TIMEOUT", redact(result?.message.orEmpty()))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        results.record("live_model", "THREW", "${failure.javaClass.simpleName}: " +
                            redact(failure.message.orEmpty()))
                    } finally {
                        for ((path, label) in listOf(README to "readme", SOURCE_PATH to "statistics")) {
                            val reading = readsByPath[path]
                            results.record("live_$label", reading?.status ?: "NOT_ATTEMPTED", reading?.detail ?: path)
                        }
                        relayFailure.get()?.let { results.record("live_relay", "FAILED", redact(it)) }
                        results.record("live_counts", "INFO", "modelRequests=${provider.requestCount} " +
                            "readAttempts=$attempts distinctFiles=${readsByPath.size} denied=$denied")
                    }
                    val unchanged = pinned.all { (path, before) -> readPinnedFieldFile(app, project, path) == before }
                    results.record("live_verify_unchanged", if (unchanged) "OK" else "FAILED", "README.md and StatisticsUtils.kt")
                    check(concluded && readsByPath.keys == pinned.keys && readsByPath[SOURCE_PATH]?.status == "OK" &&
                        denied == 0 && unchanged) {
                        "The live model did not complete both read attempts as authorized. See $FIELD_TAG."
                    }
                }
            } finally {
                workspace.deleteRecursively()
            }
        }
    }

    private data class ReadResult(val status: String, val detail: String)

    private companion object {
        const val README = "README.md"
        const val READ_TOOL = "read_file"
        const val TASK = "Read only the two files in this Android project. Use read_file once for each path. " +
            "Try both files even if either call fails. Report what each tool call returned. " +
            "For $README, provide the heading if the read succeeds or the exact failure otherwise. " +
            "For $SOURCE_PATH, explain how getActiveAndCompletedStats computes the completion percentage " +
            "and handles an empty task list. Keep the answer under 120 words."
    }
}
