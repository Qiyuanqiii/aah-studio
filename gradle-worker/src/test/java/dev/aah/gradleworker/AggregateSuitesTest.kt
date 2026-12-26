package dev.aah.gradleworker

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AggregateSuitesTest {
    @Test fun explicitTaskMayUseItsDeclaredRelativeOutputOnly() {
        val file = Files.createTempFile("suite-output", ".tsv").toFile()
        val task = ":logic:testIntegration"
        fun read(path: String) = file.run {
            writeText("$task\t2\t1\t0\t$path\n")
            readAggregateSuites(this, setOf(task))
        }
        assertEquals("modules/engine/out/xml", read("modules/engine/out/xml")?.get(task)?.reportPath)
        for (path in listOf("", ".", "a/../b", "a/./b", "/absolute", "a//b", "x\ty")) assertNull(read(path))
        file.writeText("$task\t2\t1\t0\tresults/junit\n:logic:test\t1\t0\t0\tresults/junit\n")
        assertNull(readAggregateSuites(file, setOf(task, ":logic:test")))
    }

    private val aggregate = setOf(":reader:test", ":core:nested:test", ":test")
    @Test fun actualTaskIdentitiesAndCountsAreModuleScopedAndDeduplicated() {
        val file = Files.createTempDirectory("aggregate").resolve("actual.tsv").toFile()
        assertEquals(emptyMap<String, ExecutedSuite>(), readAggregateSuites(file, aggregate))
        val debug = ":reader:testGreenDebugUnitTest"
        file.writeText(
            "$debug\t5\t2\t1\tmodules/报告 空间/0\n" +
                ":core:nested:test\t3\t0\t0\tmodules/nested/build/test-results/test\n" +
                ":test\t1\t0\t0\tbuild/test-results/test\n",
        )
        val observed = checkNotNull(readAggregateSuites(file, aggregate))
        assertEquals(setOf(debug, ":core:nested:test", ":test"), observed.keys)
        assertTrue(observed.getValue(debug).matches(JUnitSummary(5, 1, 1, 1)))
        assertFalse(observed.getValue(debug).matches(JUnitSummary(6, 1, 1, 1)))
        assertEquals("modules/报告 空间/0", observed.getValue(debug).reportPath)
        assertFalse(belongsToAggregate(":reader:other:testDebugUnitTest", aggregate))
        assertFalse(belongsToAggregate(":reader:testCustom", aggregate))
        assertTrue(belongsToAggregate(":testDebugUnitTest", aggregate))
        file.appendText("$debug\t5\t2\t1\tunique/path\n")
        assertNull(readAggregateSuites(file, aggregate))
    }

    @Test fun partialOrUnrecognizedEvidenceCannotConfirmResults() {
        val file = Files.createTempFile("aggregate", ".tsv").toFile()
        for (record in listOf(":other:testDebugUnitTest\t1\t0\t0\tresults", ":reader:test\t1\t0", ":reader:test\t1\t1\t1\tresults",
            ":reader:testDebugUnitTest\t-1\t0\t0\tresults", "unsupported", "x".repeat(65_537))) {
            file.writeText(record)
            assertNull(readAggregateSuites(file, aggregate))
        }
    }
}
