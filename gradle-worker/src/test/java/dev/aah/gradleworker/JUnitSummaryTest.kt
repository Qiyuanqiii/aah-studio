package dev.aah.gradleworker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class JUnitSummaryTest {
    private val empty = JUnitSummary(0, 0, 0, 0)
    private val counts = mapOf("tests" to "5", "failures" to "1", "errors" to "0", "skipped" to "2")

    @Test fun combinesGradleSuitesWithoutDroppingSkippedOrFailedTests() {
        val summary = empty.addSuite(counts::get).addSuite((counts + ("errors" to "1"))::get)
        assertEquals(JUnitSummary(10, 2, 1, 4), summary)
    }

    @Test fun missingMalformedAndInconsistentCountsNeverBecomeZero() {
        for (key in counts.keys) {
            for (invalid in listOf(counts - key, counts + (key to "n/a"), counts + (key to "-1"))) {
                assertThrows(IllegalArgumentException::class.java) { empty.addSuite(invalid::get) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { empty.addSuite((counts + ("skipped" to "5"))::get) }
        assertThrows(ArithmeticException::class.java) { empty.copy(tests = Long.MAX_VALUE).addSuite(counts::get) }
    }
}
