package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.ParcelFileDescriptor
import dev.aah.lab.CodingWorkspace
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IsolatedKotlinTest {
    @Test fun compilesKotlinProjectAgainAfterSourceEditsAndRecoversFromDiagnostics() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Keep the app in the same foreground state as a user compiling from the editor.
        val launch = instrumentation.uiAutomation.executeShellCommand("am start -W -n dev.aah/.MainActivity")
        ParcelFileDescriptor.AutoCloseInputStream(launch).use { it.readBytes() }
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "isolated-kotlin-test-").toFile()
        try {
            val workspace = CodingWorkspace(context, directory) {}
            assertEquals("", workspace.listFiles())
            val multiplierPath = "src/main/kotlin/sample/math/Multiplier.kt"
            val summaryPath = "src/main/kotlin/sample/math/Summary.kt"
            val testPath = "src/test/kotlin/sample/math/SummaryTest.kt"
            val multiplier = """
                package sample.math

                fun scale(value: Int): Int = value * 2
            """.trimIndent()
            workspace.writeFile(multiplierPath, multiplier)
            workspace.writeFile(summaryPath, """
                package sample.math

                fun total(values: List<Int>): Int = values.map(::scale).sum()
            """.trimIndent())
            workspace.writeFile(testPath, """
                package sample.math

                import org.junit.Assert.assertEquals
                import org.junit.Test

                class SummaryTest {
                    @Test fun handlesPositiveValues() {
                        assertEquals(10, total(listOf(2, 3)))
                    }
                }
            """.trimIndent())

            assertEquals(listOf(multiplierPath, summaryPath, testPath), workspace.listFiles().lines())
            assertEquals(multiplier, workspace.readFile(multiplierPath))
            val misplacedKotlin = runCatching { workspace.writeFile("src/main/java/Misplaced.kt", multiplier) }
            assertTrue(misplacedKotlin.exceptionOrNull() is IllegalArgumentException)
            val misplacedJava = runCatching { workspace.writeFile("src/test/kotlin/Misplaced.java", "class Misplaced {}") }
            assertTrue(misplacedJava.exceptionOrNull() is IllegalArgumentException)

            val first = workspace.compileTest()
            assertTrue(first, "Tests run: 1, Failures: 0" in first)

            workspace.writeFile(multiplierPath, multiplier.replace("value * 2", "missingKotlinMultiplier(value)"))
            val failure = assertThrows(IllegalStateException::class.java) { workspace.compileTest() }
            val diagnostic = requireNotNull(failure.message)
            assertTrue(diagnostic, "Multiplier.kt" in diagnostic && "missingKotlinMultiplier" in diagnostic)
            assertTrue(diagnostic, "Tests run:" !in diagnostic)

            workspace.writeFile(multiplierPath, multiplier.replace("value * 2", "value * 3"))
            workspace.writeFile(testPath, """
                package sample.math

                import org.junit.Assert.assertEquals
                import org.junit.Test

                class SummaryTest {
                    @Test fun handlesPositiveValues() {
                        assertEquals(15, total(listOf(2, 3)))
                    }

                    @Test fun handlesNegativeValues() {
                        assertEquals(-3, total(listOf(-2, 1)))
                    }
                }
            """.trimIndent())
            val second = CodingWorkspace(context, directory) {}.compileTest()
            assertTrue(second, "Tests run: 2, Failures: 0" in second)
        } finally {
            directory.deleteRecursively()
        }
    }
}
