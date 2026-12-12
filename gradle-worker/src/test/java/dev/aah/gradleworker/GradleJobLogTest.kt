package dev.aah.gradleworker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GradleJobLogTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun pagesPreserveUtf8AcrossByteLimits() {
        val file = folder.newFile()
        val output = "a测试🧪c".repeat(10_000)
        file.writeText(output)
        var offset = 0L
        val result = buildString {
            repeat(output.length) {
                if (offset < file.length()) {
                    val page = readGradleLog(file, offset, 7)
                    assertTrue(page.nextOffset > offset)
                    assertTrue(page.data.size <= 7)
                    append(page.data.toString(Charsets.UTF_8))
                    offset = page.nextOffset
                }
            }
        }
        assertEquals(output, result)
        assertEquals(file.length(), offset)
    }

    @Test fun anUnfinishedCodePointCanBeReadAfterTheNextWrite() {
        val file = folder.newFile()
        val codePoint = "🧪".toByteArray(Charsets.UTF_8)
        file.writeBytes("done".toByteArray() + codePoint.copyOfRange(0, 2))
        assertEquals(4L, gradleLogSize(file))
        assertEquals(4L, readGradleLog(file, 4, 10).nextOffset)
        file.appendBytes(codePoint.copyOfRange(2, 4))
        val page = readGradleLog(file, 4, 10)
        assertEquals("🧪", page.data.toString(Charsets.UTF_8))
        assertEquals(8L, page.nextOffset)
    }
}
