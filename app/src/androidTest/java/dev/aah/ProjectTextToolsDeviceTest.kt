package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProjectTextToolsDeviceTest {
    @Test fun searchReadRepairAndReadBackThroughTheSelectedWorkspace() {
        ProjectRecoveryFixture.open().use { fixture ->
            val tools = fixture.tools
            val path = "app/src/main/assets/note.txt"
            val original = "头\r\n" + "x".repeat(4092) + "🐾needle; needle\r\n后续\n末尾"
            tools.writeFile(path, original)
            val match = tools.searchProject("needle", "", "", false, "note.txt")
            assertTrue(match, "$path:2 " in match && "[first_column=4095]" in match)
            assertEquals("2:4095 needle\n[Continues. Use first_line=2 and first_column=4101]",
                tools.readProjectLines(path, 2, 4095, 1, 6))
            assertEquals("3 后续\n[Continues. Use first_line=4 and first_column=1]",
                tools.readProjectLines(path, 3, 1, 1, 100))
            assertEquals("3 后续\n4 末尾\n", tools.readProjectLines(path, 3))
            assertThrows(IllegalArgumentException::class.java) { tools.readProjectLines(path, 2, 1, 101, 6) }
            assertThrows(IllegalArgumentException::class.java) { tools.replaceInFile(path, "needle", "x") }
            assertThrows(IllegalArgumentException::class.java) { tools.replaceInFile(path, "missing", "x") }
            assertEquals(original, tools.readFile(path))
            tools.replaceInFile(path, "needle;", "changed;")
            assertEquals(original.replace("needle;", "changed;"), tools.readFile(path))
        }
    }
}
