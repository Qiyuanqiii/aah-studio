package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProjectUnitTestsDeviceTest {
    @Test fun testOnlyCompilesWithoutChangingSourcesOrPriorApk() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("codexFixture") == "true")
        runBlocking {
            ProjectRecoveryFixture.open().use { fixture ->
                val tools = fixture.tools
                tools.replaceInFile(RECOVERY_COUNTER_PATH, RECOVERY_BEFORE, RECOVERY_AFTER)
                tools.buildApk()
                val priorApk = fixture.assertSignedApk()
                val apkDir = File(fixture.app.filesDir, "project-apks")
                val beforeApks = apkDir.list().orEmpty().toSet()
                val source = fixture.sources()
                fixture.reports.clear()

                val result = Json.parseToJsonElement(tools.testProject()).jsonObject
                assertEquals("passed", result.getValue("status").jsonPrimitive.content)
                assertEquals(1, result.getValue("tests_run").jsonPrimitive.int)
                assertEquals(priorApk, fixture.artifact.get())
                assertEquals(beforeApks, apkDir.list().orEmpty().toSet())
                assertEquals(source, fixture.sources())
                assertEquals(1, fixture.buildCalls.get())
                assertFalse(fixture.reports.any { "打包" in it || "APK" in it })
            }
        }
    }

    @Test fun failedMissingAndSkippedTestsNeverProduceAnApk() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("codexFixture") == "true")
        runBlocking {
            ProjectRecoveryFixture.open().use { fixture ->
                val failed = Json.parseToJsonElement(fixture.tools.testProject()).jsonObject
                assertEquals("failed", failed.getValue("status").jsonPrimitive.content)
                assertEquals(1, failed.getValue("failures").jsonPrimitive.int)
                assertNull(fixture.artifact.get())
                fixture.tools.writeFile(RECOVERY_TEST_PATH, """
                    package $RECOVERY_APP_ID
                    import org.junit.Assume.assumeTrue
                    import org.junit.Test
                    class CounterTest { @Test fun skipped() = assumeTrue(false) }
                """.trimIndent())
                val skipped = Json.parseToJsonElement(fixture.tools.testProject()).jsonObject
                assertEquals("no_tests", skipped.getValue("status").jsonPrimitive.content)
                assertEquals(0, skipped.getValue("tests_run").jsonPrimitive.int)
                assertTrue(skipped.getValue("diagnostics").jsonPrimitive.content.contains("Tests skipped: 1"))
                assertNull(fixture.artifact.get())
            }
            ProjectRecoveryFixture.openTemplate("dev.aah.testonly.empty", "No tests").use { fixture ->
                val absent = Json.parseToJsonElement(fixture.tools.testProject()).jsonObject
                assertEquals("no_tests", absent.getValue("status").jsonPrimitive.content)
                assertEquals(0, absent.getValue("tests_run").jsonPrimitive.int)
                assertNull(fixture.artifact.get())
            }
        }
    }
}
