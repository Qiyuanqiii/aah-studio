package dev.aah.gradleworker

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidVariantAggregateTest {
    @Test fun actualVariantLeavesCanUseLocalizedFlavorNamesButNotAnotherModuleOrPath() {
        val selected = setOf(":library:test")
        for (leaf in listOf("Café", "Cafe\u0301", "本地", "Trial-1")) {
            assertTrue(belongsToAggregate(":library:test${leaf}DebugUnitTest", selected))
        }
        for (invalid in listOf(":other:testCaféDebugUnitTest", ":library:testUnitTest",
            ":library:testCafé/extraUnitTest", ":library:testCafé\\extraUnitTest",
            ":library:testCafé\tDebugUnitTest", ":library:testCafé:childUnitTest")) {
            assertFalse(belongsToAggregate(invalid, selected))
        }
        // Observation after executing the authorized aggregate does not grant direct task access.
        assertThrows(IllegalArgumentException::class.java) {
            GradleSelection(listOf(":library:testCaféDebugUnitTest"))
        }
    }
}
