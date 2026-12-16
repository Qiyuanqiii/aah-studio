package dev.aah.lab

import dev.aah.lab.compiler.DeviceCompiler
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FirstRunCounterTest {
    @Test fun publicationBeforeAndAfterWorkspaceRevocationDoesNotLeaveVisibleVersion() {
        val library = StudioLibrary(temp.newFolder())
        for (allowedChecks in 0..1) {
            var checks = 0
            assertThrows(IllegalStateException::class.java) {
                library.save("fixture-project", "counter", null, null, texts = mapOf("summary.txt" to "fixture"),
                    publishArchive = { version, publish ->
                        withFirstRunPublication({ if (checks++ >= allowedChecks) error("workspace grant revoked") },
                            publish, { library.remove(version) })
                    })
            }
            assertTrue(library.list().isEmpty())
            assertEquals(1 + allowedChecks, checks)
        }
        library.save("fixture-project", "counter", null, null, texts = mapOf("summary.txt" to "fixture"),
            publishArchive = { version, publish -> withFirstRunPublication({}, publish, { library.remove(version) }) })
        assertEquals(1, library.list().size)
    }

    @get:Rule val temp = TemporaryFolder()

    @Test fun packagedProjectUsesPlatformWidgetsOneKotlinSourceAndJavaJUnit() {
        val snapshot = sampleSnapshot()
        assertEquals(9, FirstRunCounterSources.files.size)
        assertFalse(snapshot.resolve("gradlew").exists())
        val manifest = snapshot.resolve("app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.intent.category.LAUNCHER"))
        assertFalse(manifest.contains("uses-permission"))
        val activity = snapshot.walkTopDown().single { it.isFile && it.name == "MainActivity.java" }.readText()
        assertTrue("extends Activity" in activity && "new Button(this)" in activity && "setOnClickListener" in activity)
        assertTrue("Counter.INSTANCE.next(count)" in activity && "Count: " in activity)
        val code = snapshot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertEquals(listOf("Counter.kt"), code.map { it.name })
        val test = snapshot.walkTopDown().single { it.isFile && it.name == "CounterTest.java" }.readText()
        assertEquals(2, Regex("@Test").findAll(test).count())
        assertFalse(FirstRunCounterSources.files.filterKeys { "/src/" in it }.values.any { "androidx.compose" in it })
        // The trusted first-run lane never interprets these scripts; the ordinary editor Build still can.
        assertEquals(FIRST_RUN_COUNTER_PACKAGE, OfflineComposeProject.read(snapshot).applicationId)
        assertEquals(FirstRunCounterSources.files, firstRunCounterSnapshot(snapshot).text)
    }

    @Test fun userChangesAfterCreationAreNotUsedAsTheTrustedFirstRunBuildInput() {
        val snapshot = sampleSnapshot()
        val source = snapshot.walkTopDown().single { it.isFile && it.name == "Counter.kt" }
        source.writeText(source.readText().replace("current + 1", "current + 2"))
        assertThrows(IllegalStateException::class.java) { firstRunCounterSnapshot(snapshot) }
        assertTrue(source.readText().contains("current + 2"))
    }

    @Test fun onlyThePositiveTwoTestResultCanAuthorizePublishingThisSampleApk() {
        val passing = DeviceCompiler.Result("test", true, 2, 0, "JUnit · 2 passed")
        requireFirstRunCounterTests(passing)
        for (invalid in listOf(null, passing.copy(testsRun = 0), passing.copy(testsRun = 1),
            passing.copy(failures = 1), passing.copy(passed = false), passing.copy(output = ""),
            passing.copy(stage = "compile"))) {
            assertThrows(IllegalStateException::class.java) { requireFirstRunCounterTests(invalid) }
        }
    }

    private fun sampleSnapshot(): File = temp.newFolder().also { root ->
        FirstRunCounterSources.files.forEach { (path, contents) ->
            root.resolve(path).also { it.parentFile?.mkdirs() }.writeText(contents)
        }
    }
}
