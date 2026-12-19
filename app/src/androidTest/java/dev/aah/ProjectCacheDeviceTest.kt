package dev.aah

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The same test APK and synthetic project run on both releases. Only the candidate emits cache events. */
@RunWith(AndroidJUnit4::class)
class ProjectCacheDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val app = runner.targetContext
    private val version = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
    private val stages = CopyOnWriteArrayList<Pair<String, Boolean>>()
    private val observe = version >= 22L
    private val classes = File(app.codeCacheDir, "project-compilation")
    private val resources = File(app.codeCacheDir, "apk-pack-resources")

    private fun observe(fixture: ProjectRecoveryFixture, grant: String? = null) {
        if (observe) EnginePerformanceTools.observe(fixture.project, grant) { stage, hit -> stages.add(stage to hit) }
    }

    private suspend fun step(fixture: ProjectRecoveryFixture, name: String, main: Boolean, test: Boolean,
        build: Boolean = false, fail: Boolean = false, aar: Boolean? = true) {
        stages.clear()
        fixture.reports.clear()
        val start = SystemClock.elapsedRealtime()
        val result = if (build) fixture.tools.buildApk() else fixture.tools.testProject()
        val ms = SystemClock.elapsedRealtime() - start
        if (build) {
            fixture.assertSignedApk()
            assertTrue(fixture.reports.any { "Tests run: 1, Failures: 0" in it })
        } else {
            val tests = JSONObject(result)
            assertEquals(if (fail) "failed" else "passed", tests.getString("status"))
            assertEquals(1, tests.getInt("tests_run"))
            if (fail) assertEquals(1, tests.getInt("failures"))
        }
        val libraries = stages.filter { it.first == "aar" }
        val report = JSONObject().put("version", version).put("step", name).put("wallMs", ms)
            .put("build", build).put("expectedFailure", fail)
        if (observe) {
            for ((key, hit) in listOf("main" to main, "test" to test)) {
                val observed = stages.filter { it.first == key }.map { it.second }
                assertEquals("$name: $key", listOf(hit), observed)
                report.put(key, observed.single())
            }
            assertTrue("$name: no library measurements", libraries.isNotEmpty())
            if (aar != null) assertTrue("$name: AAR hits " + libraries.count { it.second }, libraries.all { it.second == aar })
            report.put("aarHits", libraries.count { it.second }).put("aarCount", libraries.size)
        }
        runner.sendStatus(2, Bundle().apply { putString("aahBuild", report.toString()) })
    }

    @Test fun repeatedBuildAndUnitTests() {
        assumeTrue(args.getString("projectRecovery") == "true" && args.getString("aahCacheBench") == "true")
        val faults = args.getString("aahCacheFaults") == "true"
        if (faults) {
            check(observe && Build.HARDWARE == "ranchu" && Build.SUPPORTED_ABIS.first() == "x86_64")
            check(listOf(classes, resources).all { !it.exists() || it.listFiles()?.isEmpty() == true }) {
                "Fault injection requires a disposable emulator with empty AAH caches"
            }
        }
        runBlocking {
            ProjectRecoveryFixture.open().use { fixture ->
                observe(fixture)
                val tools = fixture.tools
                tools.replaceInFile(RECOVERY_COUNTER_PATH, RECOVERY_BEFORE, RECOVERY_AFTER)
                val original = fixture.sources()
                step(fixture, "initial", false, false, build = true, aar = if (faults) false else null)
                val previous = apkContents(fixture)
                repeat(3) { step(fixture, "test-$it", true, true) }
                repeat(3) {
                    step(fixture, "build-$it", true, true, build = true)
                    assertEquals(previous, apkContents(fixture))
                }
                assertEquals(original, fixture.sources())

                if (faults) {
                    // All entries were created by this fixture on this disposable emulator.
                    val entry = classes.listFiles()!!.single { it.name.startsWith("main-") && it.extension == "bin" }
                    entry.writeBytes(byteArrayOf(1))
                    step(fixture, "repair-main", false, true)
                    val archive = resources.walkTopDown().first { it.name == "compiled.zip" && it.isFile }
                    check(archive.delete())
                    step(fixture, "repair-aar", true, true, build = true, aar = false)
                    assertEquals(previous, apkContents(fixture))
                    step(fixture, "after-repair", true, true)
                }

                tools.replaceInFile(RECOVERY_TEST_PATH, "assertEquals(3,", "assertEquals(4,")
                step(fixture, "test-edit", true, false, fail = true)
                step(fixture, "repeat-failure", true, true, fail = true)
                tools.replaceInFile(RECOVERY_TEST_PATH, "assertEquals(4,", "assertEquals(3,")
                step(fixture, "restore-test", true, true)
                tools.replaceInFile(RECOVERY_COUNTER_PATH, RECOVERY_AFTER, RECOVERY_BEFORE)
                step(fixture, "main-edit", false, false, fail = true)
                tools.replaceInFile(RECOVERY_COUNTER_PATH, RECOVERY_BEFORE, RECOVERY_AFTER)
                step(fixture, "restore-main", true, true)

                tools.replaceInFile("app/src/main/res/values/strings.xml", "Recovery fixture", "Revised fixture")
                step(fixture, "resource-edit", true, true, build = true)
                val changed = apkContents(fixture)
                assertEquals(previous.first, changed.first)
                assertNotEquals(previous.second, changed.second)
                if (observe) {
                    val treeId = DocumentsContract.getTreeDocumentId(fixture.uri)
                    val grant = app.contentResolver.persistedUriPermissions.single {
                        it.uri.authority == fixture.uri.authority && DocumentsContract.isTreeUri(it.uri) &&
                            DocumentsContract.getTreeDocumentId(it.uri) == treeId
                    }
                    observe(fixture, "a@${grant.persistedTime}")
                    step(fixture, "generation-a", false, false)
                    step(fixture, "same-generation", true, true)
                    observe(fixture, "b@${grant.persistedTime}")
                    step(fixture, "generation-b", false, false)
                    observe(fixture, "b@-1")
                    step(fixture, "stale-grant", false, false)
                    step(fixture, "stale-again", false, false)
                    ProjectRecoveryFixture.open().use { other ->
                        observe(other)
                        other.tools.replaceInFile(RECOVERY_COUNTER_PATH, RECOVERY_BEFORE, RECOVERY_AFTER)
                        assertEquals(original, other.sources())
                        step(other, "other-project", false, false)
                    }
                }
            }
        }
    }

    private fun apkContents(fixture: ProjectRecoveryFixture) = ZipFile(fixture.assertSignedApk()).use { apk ->
        requireNotNull(apk.getEntry("classes.dex")).crc to requireNotNull(apk.getEntry("resources.arsc")).crc
    }
}
