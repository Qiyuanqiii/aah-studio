package dev.aah

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.EngineSession
import dev.aah.lab.SampleTools
import dev.aah.lab.TaskMode
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpstreamAndroidProjectFieldTest {
    @Test fun readsRepositoryContextThroughProjectTools() {
        val name = InstrumentationRegistry.getArguments().getString("fieldProject").orEmpty()
        assumeTrue(name.isNotEmpty())

        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val project = openFieldProject(app, name)
        val tools = ProjectRecoveryTools.open(app, project, {}, {})
        val workflowPath = ".github/workflows/build_test.yaml"
        val readme = readPinnedFieldFile(app, project, "README.md")
        val wrapper = readPinnedFieldFile(app, project, WRAPPER_PATH)
        val workflow = readFieldFile(app, project, workflowPath)
        assertEquals(readme, tools.readFile("README.md"))
        assertEquals(wrapper, tools.readFile(WRAPPER_PATH))
        assertEquals(workflow, tools.readFile(workflowPath))
        assertEquals(readFieldFile(app, project, "gradlew"), tools.readFile("gradlew"))
        assertTrue(tools.listFiles().lineSequence().toSet().containsAll(listOf("README.md", SOURCE_PATH, WRAPPER_PATH, workflowPath)))
        assertTrue(workflowPath in tools.listProjectFiles(".github/workflows", "").lineSequence())
        assertEquals(WRAPPER_PATH, tools.listProjectFiles("gradle/wrapper", "").trim())
        val jobsLine = workflow.lines().indexOf("jobs:") + 1
        assertTrue(jobsLine > 0)
        assertEquals("$jobsLine jobs:", tools.readProjectLines(workflowPath, jobsLine).lineSequence().first())
        assertTrue(tools.searchProject("build_test").lineSequence().any { it.startsWith("$workflowPath:1 ") })
        assertTrue(tools.searchProject("Android Architecture Samples").lineSequence().any { it.startsWith("README.md:") })
        assertTrue(tools.searchProject("gradle-8.11.1-bin.zip").lineSequence().any { it.startsWith("$WRAPPER_PATH:") })
        val jarAccess = runCatching { tools.readFile("gradle/wrapper/gradle-wrapper.jar") }
        assertTrue(jarAccess.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun reportsUnmodifiedUpstreamProjectCapabilities() {
        val arguments = InstrumentationRegistry.getArguments()
        val name = arguments.getString("fieldProject").orEmpty()
        assumeTrue(name.isNotEmpty())

        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val results = FieldResults()
            val project = requireNotNull(results.probe("fixture") {
                val uri = openFieldProject(app, name)
                for (path in UPSTREAM_HASHES.keys) readPinnedFieldFile(app, uri, path)
                results.record("fixture", "OK", "android/architecture-samples@$UPSTREAM_REVISION; ${UPSTREAM_HASHES.size} SHA-256 matches")
                uri
            }) { "Could not establish the pinned upstream fixture. See $FIELD_TAG." }

            val artifact = AtomicReference<File?>()
            val progress: (String) -> Unit = { results.record("tool_report", "INFO", it) }
            val publish: (File?) -> Unit = { artifact.set(it) }
            val tools = requireNotNull(results.probe("check_access") {
                ProjectRecoveryTools.open(app, project, progress, publish).also {
                    results.record("check_access", "OK", "Existing project root accepted")
                }
            }) { "The Android project could not be opened through the normal project tools" }

            results.probe("list_files") {
                val listed = tools.listFiles().lineSequence().toSet()
                results.record("list_files", if (SOURCE_PATH in listed) "OK" else "MISSING",
                    "lines=${listed.count { it.isNotBlank() }} source=${SOURCE_PATH in listed} " +
                        "readme=${"README.md" in listed} wrapper=${WRAPPER_PATH in listed}")
            }
            results.probe("list_project_files") {
                val directory = SOURCE_PATH.substringBeforeLast('/')
                val listed = tools.listProjectFiles(directory, "")
                results.record("list_project_files", if (SOURCE_PATH in listed.lineSequence()) "OK" else "MISSING", listed)
            }
            for ((path, needle) in listOf(
                "README.md" to "Android Architecture Samples",
                WRAPPER_PATH to "gradle-8.11.1-bin.zip",
                "gradle/libs.versions.toml" to "[versions]",
                ".github/workflows/build_test.yaml" to "jobs:",
                "settings.gradle.kts" to "include(\":shared-test\")",
                "app/build.gradle.kts" to "alias(libs.plugins.hilt)",
                SOURCE_PATH to SOURCE_SIGNATURE,
            )) {
                val operation = "read_file $path"
                results.probe(operation) {
                    val text = tools.readFile(path)
                    results.record(operation, if (needle in text) "OK" else "MISSING",
                        text.lineSequence().firstOrNull { needle in it } ?: text.take(160))
                }
            }
            results.probe("read_project_lines") {
                val text = tools.readProjectLines(SOURCE_PATH, 24)
                results.record("read_project_lines", if ("24 $SOURCE_SIGNATURE" in text) "OK" else "MISSING", text.lineSequence().first())
            }
            results.probe("search_project") {
                val found = tools.searchProject(SOURCE_SIGNATURE)
                results.record("search_project", if ("$SOURCE_PATH:24 " in found) "OK" else "MISSING", found)
            }

            val originalBytes = fixtureBytes(app, project, SOURCE_PATH)
            replaceAndRestore(tools, results, originalBytes.toString(Charsets.UTF_8))

            results.probe("run_project_script") {
                val output = tools.runScript("grep -F 'internal fun getActiveAndCompletedStats' /workspace/input", SOURCE_PATH)
                results.record("run_project_script", if (output.startsWith("exit=0\n") && SOURCE_SIGNATURE in output) "OK" else "FAILED", output)
            }
            results.probe("git") {
                val gitTools = EngineSession.toolNames(TaskMode.PROJECT, enableProjectScripts = true).filter { "git" in it }
                results.record("git", if (gitTools.isEmpty()) "NOT_EXPOSED" else "EXPOSED", gitTools.joinToString())
                val output = tools.runScript("git --version", "")
                results.record("git_shell", if (output.startsWith("exit=0\n")) "OK" else "FAILED", output)
            }
            results.probe("upstream_gradle_task") {
                val output = tools.runScript("./gradlew :app:testDebugUnitTest --tests " +
                    "com.example.android.architecture.blueprints.todoapp.statistics.StatisticsUtilsTest", "")
                results.record("upstream_gradle_task", if (output.startsWith("exit=0\n")) "OK" else "FAILED", output)
            }
            results.probe("build_apk") {
                val output = withTimeoutOrNull(180_000) { tools.buildApk() }
                val apk = artifact.get()
                val status = when {
                    output == null -> "TIMEOUT"
                    apk?.isFile == true && apk.length() > 0 -> "APK_PUBLISHED"
                    else -> "NO_APK"
                }
                results.record("build_apk", status, output ?: "Build exceeded 180 seconds")
                if (status == "APK_PUBLISHED" && apk != null) inspectArtifact(app, apk, results)
                Unit
            }

            val restored = fixtureBytes(app, project, SOURCE_PATH).contentEquals(originalBytes)
            results.record("verify_restored_bytes", if (restored) "OK" else "FAILED", SOURCE_PATH)
            check(restored) { "The upstream source must be restored byte for byte" }
        }
    }

    private suspend fun replaceAndRestore(tools: SampleTools, results: FieldResults, original: String) {
        try {
            results.probe("replace_in_file") {
                val response = tools.replaceInFile(SOURCE_PATH, ORIGINAL, EDITED)
                val expected = original.replace(ORIGINAL, EDITED)
                val changed = tools.readFile(SOURCE_PATH) == expected
                results.record("replace_in_file", if (changed) "OK" else "FAILED",
                    "expectedContent=$changed; $response")
            }
        } finally {
            results.probe("revert_in_file") {
                val current = tools.readFile(SOURCE_PATH)
                val response = when {
                    current == original -> "Original content already present"
                    current == original.replace(ORIGINAL, EDITED) -> tools.replaceInFile(SOURCE_PATH, EDITED, ORIGINAL)
                    else -> error("Source diverged from both the original and intended edit")
                }
                val restored = tools.readFile(SOURCE_PATH) == original
                results.record("revert_in_file", if (restored) "OK" else "FAILED", "restored=$restored; $response")
            }
        }
    }

    private suspend fun inspectArtifact(app: Context, apk: File, results: FieldResults) {
        results.probe("verify_apk") {
            @Suppress("DEPRECATION")
            val info = checkNotNull(app.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES))
            val signed = info.signingInfo?.apkContentsSigners?.isNotEmpty() == true
            val dex = ZipFile(apk).use { it.getEntry("classes.dex") != null }
            results.record("verify_apk", if (signed && dex) "OK" else "FAILED",
                "package=${info.packageName} bytes=${apk.length()} signed=$signed dex=$dex")
        }
    }
}

internal fun openFieldProject(app: Context, name: String, repair: Boolean = false): Uri {
    val prefix = if (repair) "aah-field-repair-ee66e152" else "aah-field-ee66e152"
    require(Regex("$prefix-[A-Za-z0-9-]+").matches(name)) { "Use the prepared field project name" }
    val supplied = InstrumentationRegistry.getArguments().getString("fieldGrant")
    val workspace = if (supplied != null) {
        app.contentResolver.persistedUriPermissions.single {
            DocumentsContract.isTreeUri(it.uri) && DocumentsContract.getTreeDocumentId(it.uri) == supplied
        }.uri
    } else {
        val saved = app.getSharedPreferences("android-project", Context.MODE_PRIVATE).getString("workspace_tree", null)
        Uri.parse(checkNotNull(saved) { "Select the workspace containing the field project in AAH first" })
    }
    check(app.contentResolver.persistedUriPermissions.any {
        it.uri == workspace && it.isReadPermission && it.isWritePermission
    }) { "The saved workspace has no persisted read and write grant" }
    val root = DocumentsContract.buildDocumentUriUsingTree(workspace, DocumentsContract.getTreeDocumentId(workspace))
    return fixtureChild(app, root, name, directory = true)
}

internal fun readPinnedFieldFile(app: Context, project: Uri, path: String): String =
    readFieldFile(app, project, path).also { requirePinnedFieldFile(path, it) }

internal fun requirePinnedFieldFile(path: String, text: String) {
    val expected = UPSTREAM_HASHES.getValue(path)
    val actual = upstreamHash(text)
    check(actual == expected) { "$path has SHA-256 $actual; expected $expected" }
}

internal fun readFieldFile(app: Context, project: Uri, path: String): String =
    fixtureBytes(app, project, path).toString(Charsets.UTF_8)

internal fun fixtureBytes(app: Context, project: Uri, path: String): ByteArray {
    val segments = path.split('/')
    var child = project
    for ((index, name) in segments.withIndex()) {
        child = fixtureChild(app, child, name, directory = index < segments.lastIndex)
    }
    return checkNotNull(app.contentResolver.openInputStream(child)) { "Could not independently open $path" }
        .use { it.readBytes() }
}

private fun fixtureChild(app: Context, parent: Uri, name: String, directory: Boolean): Uri {
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
    val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    val ids = checkNotNull(app.contentResolver.query(children, columns, null, null, null)).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == name && (cursor.getString(2) == Document.MIME_TYPE_DIR) == directory) {
                    add(cursor.getString(0))
                }
            }
        }
    }
    return DocumentsContract.buildDocumentUriUsingTree(parent, checkNotNull(ids.singleOrNull()) {
        "Expected exactly one upstream document named $name"
    })
}

internal class FieldResults {
    fun record(step: String, status: String, detail: String) {
        Log.i(FIELD_TAG, JSONObject().put("step", step).put("status", status)
            .put("detail", detail.take(1_200)).toString())
    }

    suspend fun <T : Any> probe(step: String, action: suspend () -> T): T? = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        record(step, "THREW", "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}")
        null
    }
}

private fun upstreamHash(text: String): String = fieldSha256(text.replace("\r\n", "\n").toByteArray())

internal fun fieldSha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02X".format(it) }

internal const val FIELD_TAG = "AAHUpstreamField"
internal const val UPSTREAM_REVISION = "ee66e1526b84c026615df032c705842b7d2a521f"
internal const val SOURCE_PATH =
    "app/src/main/java/com/example/android/architecture/blueprints/todoapp/statistics/StatisticsUtils.kt"
internal const val STATS_TEST_PATH =
    "app/src/test/java/com/example/android/architecture/blueprints/todoapp/statistics/StatisticsUtilsTest.kt"
private const val WRAPPER_PATH = "gradle/wrapper/gradle-wrapper.properties"
private const val SOURCE_SIGNATURE = "internal fun getActiveAndCompletedStats(tasks: List<Task>): StatsResult {"
internal const val ORIGINAL = "completedTasksPercent = 100f * (totalTasks - numberOfActiveTasks) / tasks.size"
internal const val EDITED = "completedTasksPercent = 100f * totalTasks / tasks.size"
private val UPSTREAM_HASHES = mapOf(
    "README.md" to "682B1D5BF9B74C3D8C56F8DC3BFE7327AA05CC7191220802CC6ECB1766E9F73F",
    WRAPPER_PATH to "DCB542328654FB670759F0CBF4710C873C585BBB52896F0C836B7B3C69D472AC",
    SOURCE_PATH to "9B2DE30046C2C1502D825D30EDE1E892F3C64E2FC46537B63D48ED1219107194",
    STATS_TEST_PATH to "A127A989495694924600D94EA6B12552C464C4E0CA60061A766DC48BA4BC98DC",
)
