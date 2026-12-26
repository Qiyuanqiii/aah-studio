package dev.aah.gradleworker

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AggregateSuitesTest {
    private val aggregate = setOf(":reader:test", ":core:nested:test", ":test")
    @Test fun actualTaskIdentitiesAndCountsAreModuleScopedAndDeduplicated() {
        val file = Files.createTempDirectory("aggregate").resolve("actual.tsv").toFile()
        assertEquals(emptyMap<String, ExecutedSuite>(), readAggregateSuites(file, aggregate))
        val debug = ":reader:testGreenDebugUnitTest"
        file.writeText("$debug\t5\t2\t1\n:core:nested:test\t3\t0\t0\n:test\t1\t0\t0\n")
        val observed = checkNotNull(readAggregateSuites(file, aggregate))
        assertEquals(setOf(debug, ":core:nested:test", ":test"), observed.keys)
        assertTrue(observed.getValue(debug).matches(JUnitSummary(5, 1, 1, 1)))
        assertFalse(observed.getValue(debug).matches(JUnitSummary(6, 1, 1, 1)))
        val requested = listOf(":reader:test", debug, ":reader:testGreenReleaseUnitTest", ":other:testDebugUnitTest")
        assertEquals(setOf(debug, ":other:testDebugUnitTest"), selectedTestReports(requested, setOf(":reader:test"), setOf(debug)))
        assertFalse(belongsToAggregate(":reader:other:testDebugUnitTest", aggregate))
        assertFalse(belongsToAggregate(":reader:testCustom", aggregate))
        assertTrue(belongsToAggregate(":testDebugUnitTest", aggregate))
        file.appendText("$debug\t5\t2\t1\n")
        assertNull(readAggregateSuites(file, aggregate))
    }

    @Test fun partialOrUnrecognizedEvidenceCannotConfirmResults() {
        val file = Files.createTempFile("aggregate", ".tsv").toFile()
        for (record in listOf(":other:testDebugUnitTest\t1\t0\t0", ":reader:test\t1\t0", ":reader:test\t1\t1\t1",
            ":reader:testDebugUnitTest\t-1\t0\t0", "unsupported", "x".repeat(65_537))) {
            file.writeText(record)
            assertNull(readAggregateSuites(file, aggregate))
        }
    }
}
