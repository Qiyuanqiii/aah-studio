package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.runProjectScript
import java.nio.file.Files
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProjectShellDeviceTest {
    @Test fun readsOnlyTheSuppliedTextInTheShellWorkspace() {
        requireFixture()
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val input = "Copper wire\nHex driver\nSilk tape\n"
            val script = """while IFS= read -r line; do printf '%s\n' "${'$'}line"; done | wc -l"""
            val count = withTimeout(30_000) { runProjectScript(app, script, input) }
            assertTrue(count, count.startsWith("exit=0\n"))
            assertEquals("3", stdout(count))

            val virtualFile = withTimeout(30_000) { runProjectScript(app, "cat /workspace/input", input) }
            assertTrue(virtualFile, virtualFile.startsWith("exit=0\n"))
            assertEquals(input.trimEnd(), stdout(virtualFile))

            val ambient = Files.createTempFile(app.cacheDir.toPath(), "aah-shell-fixture-", ".txt").toFile()
            try {
                val marker = "fixture text stored outside the shell workspace"
                ambient.writeText(marker)
                val blocked = withTimeout(30_000) { runProjectScript(app, "cat '${ambient.absolutePath}'", input) }
                assertFalse(blocked, blocked.startsWith("exit=0\n"))
                assertFalse(blocked, marker in stdout(blocked))
            } finally {
                ambient.delete()
            }
        }
    }

    @Test fun reportsExitStatusAndRunsAgainAfterCancellation() {
        requireFixture()
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val exited = withTimeout(30_000) { runProjectScript(app, "exit 23", "") }
            assertTrue(exited, exited.startsWith("exit=23\n"))

            val result = withTimeout(30_000) { runProjectScript(app, "while :; do :; done", "") }
            assertTrue(result, result.startsWith("exit=124\n") || result.startsWith("exit=126\n"))

            withTimeout(30_000) {
                val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
                    runProjectScript(app, "while :; do :; done", "")
                }
                cancelled.cancelAndJoin()
                assertTrue(cancelled.isCancelled)
                val recovered = runProjectScript(app, "printf '%s' ready", "")
                assertTrue(recovered, recovered.startsWith("exit=0\n"))
                assertEquals("ready", stdout(recovered))
            }
        }
    }

    @Test fun aLargeHtmlInputRunsInFullOrDoesNotRunAtAll() {
        requireFixture()
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val html = "<html>\n" + "中".repeat(16_379) + "\n</html>"
            val result = withTimeout(30_000) { runProjectScript(app, "wc -c < /workspace/input", html) }
            assertEquals("49152", stdout(result))
            val failure = runCatching { runProjectScript(app, "wc -c", html + "\n") }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertTrue("read_project_lines" in failure?.message.orEmpty())
        }
    }

    private fun requireFixture() = assumeTrue(InstrumentationRegistry.getArguments().getString("projectShellFixture") == "true")

    private fun stdout(result: String) = result.substringAfter("stdout:\n").substringBefore("\nstderr:").trim()
}
