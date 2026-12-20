package dev.aah.gradleworker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalizedGradleTestFilterTest {
    private val tasks = listOf(":logic:test")

    @Test fun keepsLocalizedIdentifiersAsOneUnmodifiedFilter() {
        for (filter in listOf("example.收据Test.只运行这一条", "*.合計を確認", "ÉpreuveTest.cafe\u0301", "例".repeat(255))) {
            assertEquals(listOf(":logic:test", "--tests", filter), GradleSelection(tasks, filter).arguments())
        }
    }

    @Test fun preservesTheLengthAndArgumentBoundaries() {
        for (filter in listOf("例".repeat(256), "𠮷".repeat(128), "--scan", "甲 乙", "甲\n乙", "甲/乙", "甲:乙")) {
            assertThrows(IllegalArgumentException::class.java) { GradleSelection(tasks, filter) }
        }
    }
}
