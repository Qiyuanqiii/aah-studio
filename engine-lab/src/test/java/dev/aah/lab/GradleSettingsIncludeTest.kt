package dev.aah.lab

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GradleSettingsIncludeTest {
    private val header = File("../samples/compose-counter/settings.gradle.kts").readText()
        .substringBefore("include(")

    @Test fun optionalTrailingCommaPreservesTheDeclaredModules() {
        for (declarations in listOf(
            """include(":app", ":core")""",
            """include(":app", ":core",)""",
            """include(
                  ":app", // app
                  ":core", /* last entry */
               )""",
            """include(":app",); include(":core",)"""
        )) assertEquals(linkedSetOf("app", "core"), readGradleSettings(header + declarations).modules)
    }

    @Test fun anOptionalTrailingCommaDoesNotAllowMissingOrInvalidArguments() {
        for (declarations in listOf(
            """include()""", """include(,)""", """include(,":app")""",
            """include(":app",,)""", """include(":app",,":core")""",
            """include(":app", ":app",)""", """include(":app", dynamicName,)""",
            """include(":app", ":core:nested",)""", """include(":app","""
        )) assertThrows(declarations, IllegalArgumentException::class.java) {
            readGradleSettings(header + declarations)
        }
        val tooMany = (1..32).joinToString { "\"m$it\"" }
        assertThrows(IllegalArgumentException::class.java) {
            readGradleSettings(header + """include(":app", $tooMany,)""")
        }
    }
}
