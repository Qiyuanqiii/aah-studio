package dev.aah.lab

import dev.aah.lab.compiler.DeviceCompiler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectJUnitResultTest {
    @Test fun positiveTrustedRunProducesPassingReceipt() {
        val receipt = Json.parseToJsonElement(projectJUnitResult(
            DeviceCompiler.Result("test", true, 2, 0, "JUnit completed"),
        )).jsonObject
        assertEquals("passed", receipt.getValue("status").jsonPrimitive.content)
        assertEquals(2, receipt.getValue("tests_run").jsonPrimitive.int)
        assertEquals(0, receipt.getValue("failures").jsonPrimitive.int)
    }

    @Test fun skippedOrAbsentTestsAreNotEvidenceAndDiagnosticTextCannotManufactureEvidence() {
        val misleading = "JUnit 4 (isolated Android process)\nTests run: 9, Failures: 0"
        val results = listOf(
            null to "no_tests",
            DeviceCompiler.Result("test", false, 0, 0, "skipped", noTests = true) to "no_tests",
            DeviceCompiler.Result("test", false, 0, 0, misleading) to "failed",
            DeviceCompiler.Result("test", true, 0, 0, misleading) to "failed",
            DeviceCompiler.Result("test", true, 1, 1, misleading) to "failed",
            DeviceCompiler.Result("test", true, 1, 0, misleading, noTests = true) to "failed",
        )
        results.forEach { (result, expected) ->
            val receipt = Json.parseToJsonElement(projectJUnitResult(result)).jsonObject
            assertEquals(expected, receipt.getValue("status").jsonPrimitive.content)
        }
    }
}
