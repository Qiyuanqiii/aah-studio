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

    @Test fun androidProjectFencesUseExplicitTagsForLabelsAndFileNames() {
        fun check(label: String, extension: String, vararg tags: String) {
            for (tag in tags) {
                val block = replyBlocks("~~~$tag title=ignored.apk\nsample\n~~~").single()
                assertEquals(tag, label, block.codeLanguage())
                assertEquals(tag, "AAH-code.$extension", block.codeFileName())
            }
        }
        check("Gradle", "gradle", "gradle", "Build.Gradle", "settings.gradle")
        check("Gradle Kotlin DSL", "gradle.kts", "gradle.kts", "build.gradle.kts",
            "settings.gradle.kts", "gradle-kotlin-dsl", "LANGUAGE-Gradle-KTS")
        check("Groovy", "groovy", "Groovy")
        check("TOML", "toml", "toml", "libs.versions.toml")
        check("Properties", "properties", "properties", "gradle.properties")
        check("ProGuard", "pro", "proguard", "proguard-rules.pro")
        check("Kotlin", "kts", "kts")
        for (tag in listOf("custom.gradle.kts", "app/build.gradle", "../gradle.properties", "language-language-toml", "pro")) {
            val block = replyBlocks("~~~$tag title=build.gradle\nsample\n~~~").single()
            assertEquals(tag, "AAH-code.txt", block.codeFileName())
        }
        assertEquals("AAH-code.txt", ReplyBlock("plugins { id(\"com.android.application\") }", true).codeFileName())
    }

    @Test fun archivedGradleScriptKeepsItsTagAndExportsTheWholeSource() {
        val tag = "Language-BUILD.GRADLE.KTS"
        val body = "\tval label = \"中文 🚀\"  \n".repeat(4)
        val fence = "~~~$tag title=other.txt\n$body\n~~~".replace("\n", "\r\n")
        val parts = studioArchivedReplyPages(fence, segmentChars = 32).flatten()
        assertTrue(parts.last().offset > 0)
        assertTrue(parts.all { it.language == tag && it.codeLanguage() == "Gradle Kotlin DSL" })
        assertEquals(body, parts.joinToString("") { it.content })
        assertEquals("AAH-code.gradle.kts", parts.last().codeFileName())
        assertArrayEquals(body.encodeToByteArray(), bytes(parts.last()))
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
