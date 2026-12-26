package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Test

class StudioCodeExportTest {
    private fun bytes(block: ReplyBlock): ByteArray =
        ByteArrayOutputStream().also { block.writeCodeTo(it) }.toByteArray()

    @Test fun namesAreBoundedBySupportedLanguages() {
        for ((tag, extension) in listOf("kt" to "kt", "language-KTS" to "kts", "Python3" to "py",
            "C++" to "cpp", "csharp" to "cs", "language-ts" to "ts", "YML" to "yaml",
            "json" to "json", "markdown" to "md", "../file.apk" to "txt", "exe" to "txt",
            "text" to "txt", "unknown" to "txt")) {
            assertEquals("AAH-code.$extension", ReplyBlock("sample", true, tag).codeFileName())
        }
        assertEquals("AAH-code.kt", ReplyBlock("fun main() {}", true).codeFileName())
    }

    @Test fun exportFromContinuationPageKeepsWholeFenceBeyondClipboardLimit() {
        val body = "    val text = \"中文 🌱\"\n".repeat(6000) + "// end"
        val pages = studioArchivedReplyPages("前言\n```kt\n$body\n```\n结尾")
        val middle = pages[pages.size / 2].single()
        assertTrue(body.length > 100_000 && middle.offset > 0 && middle.content.length < body.length)
        assertArrayEquals(body.encodeToByteArray(), bytes(middle))
    }

    @Test fun adjacentBlocksExportSeparatelyWithoutFencesOrExtraNewline() {
        val blocks = replyBlocks("```sql\r\n  SELECT 1;  \r\n```\r\n```js\r\n\tconst n = 2;\r\n\r\n```")
        assertEquals(listOf("AAH-code.sql", "AAH-code.js"), blocks.map { it.codeFileName() })
        assertEquals("  SELECT 1;  ", bytes(blocks.first()).decodeToString())
        assertEquals("\tconst n = 2;\n", bytes(blocks.last()).decodeToString())
    }

    @Test fun writeAndCloseFailuresPropagate() {
        val block = ReplyBlock("hello", true)
        assertThrows(IOException::class.java) {
            block.writeCodeTo(object : OutputStream() {
                override fun write(b: Int) = throw IOException("no space")
            })
        }
        assertThrows(IOException::class.java) {
            block.writeCodeTo(object : ByteArrayOutputStream() {
                override fun close() = throw IOException("provider failed")
            })
        }
    }
}
