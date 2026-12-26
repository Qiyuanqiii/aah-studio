package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioSkillImportTest {
    @get:Rule val cache = TemporaryFolder()
    private val markdown = "\uFEFF---\r\nname: build-guide\r\ndescription: >-\r\n  Build.\r\n  Test.\r\n---\r\n先检查说明。🌱\r\n"

    @Test fun preservesTheExactPreviewAcrossPagesAndUsesTheProjectMetadataRules() {
        val content = markdown + "🚲".repeat(3000) + "\n" + "下一行\r\n".repeat(181)
        val skill = read(content.toByteArray())
        assertEquals("build-guide", skill.name)
        assertEquals("Build. Test.", skill.description)
        assertEquals(".agents/skills/build-guide/SKILL.md", skill.path)
        assertEquals(skill.description, studioSkillDescription(skill.pages.first(), skill.name))
        assertTrue(skill.pages.size > 3)
        assertEquals(content, skill.pages.joinToString(""))
        assertEquals(content, skill.content)
        assertEquals(content.toByteArray().size, skill.byteCount)
        assertEquals(0, skill.skippedFiles)
    }

    @Test fun preservesUnquotedYaml12WordNamesAcrossImportsAndDiscovery() {
        for (word in listOf("on", "off", "yes", "no")) {
            for (scalar in listOf(word, "'$word'", "\"$word\"")) {
                val content = markdown.replace("build-guide", scalar)
                for (input in listOf(content.toByteArray(), zip("package/SKILL.md" to content))) {
                    val imported = read(input)
                    assertEquals(word, imported.name)
                    assertEquals(".agents/skills/$word/SKILL.md", imported.path)
                    assertEquals(content, imported.content)
                    assertEquals("Build. Test.", studioSkillDescription(content, word))
                }
            }
        }
    }

    @Test fun onlyRecoversTheNameNotOtherMappingKeys() {
        val extras = "name: on\nmetadata: {on: active, 'on': label}\ndescription: valid"
        for (header in listOf(extras, "<<: {name: on, description: valid}",
                "slug: &word on\nname: *word\ndescription: valid")) {
            val content = "---\n$header\n---\nBody"
            assertEquals(header, "valid", studioSkillDescription(content, "on"))
            assertEquals("on", read(content.toByteArray()).name)
        }
    }

    @Test fun doesNotCoerceBooleansOrOtherFieldsIntoSkillMetadata() {
        for (name in listOf("true", "false", "!!bool on", "!!bool off", "[on]", "{name: on}")) {
            reject("---\nname: $name\ndescription: valid\n---\nBody".toByteArray())
        }
        for (header in listOf("name: on\ndescription: off", "name: on\nname: no\ndescription: valid")) {
            reject("---\n$header\n---\nBody".toByteArray())
        }
    }

    @Test fun onlyReadsOneMarkdownFromAnArchiveAndNeverUsesItsPackagingPath() {
        for (prefix in listOf("", "download-main/")) {
            val bytes = zip(
                prefix + "SKILL.md" to markdown,
                prefix + "scripts/" to "",
                prefix + "scripts/example.sh" to "echo not-an-import",
                prefix + "assets/data.bin" to "\u0000",
            )
            val skill = read(bytes)
            assertEquals(2, skill.skippedFiles)
            assertEquals(markdown, skill.content)
            assertEquals(".agents/skills/build-guide/SKILL.md", skill.path)
            assertTrue(cache.root.listFiles()!!.isEmpty())
        }
    }

    @Test fun rejectsAmbiguousOrNonRelativePackagesWithoutLeavingTemporaryFiles() {
        for (entry in listOf("../other", "/other", "a//other", "a/./other", "C:/other", "a\\other",
                ".git/config", "second/SKILL.md", "skill.md", "one/two/SKILL.md")) {
            reject(zip("SKILL.md" to markdown, entry to markdown))
        }
        reject(zip("one/two/SKILL.md" to markdown))
        reject(zip("guide/notes.md" to markdown))
        reject(zip("SKILL.md" to markdown).dropLast(12).toByteArray())
        reject(zip(*Array(129) { if (it == 0) "SKILL.md" to markdown else "extra/$it" to "" }))
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun rejectsInvalidMetadataAndNonTextEvenAfterTheFirstPreviewPage() {
        for (name in listOf("Build-Guide", "../guide", "secrets", "build", "builtin:guide",
                "guide--bad", "a".repeat(65))) {
            reject(markdown.replace("build-guide", name).toByteArray())
        }
        for (header in listOf("name: guide", "name: guide\nname: other\ndescription: ambiguous",
                "name: guide\ndescription: [not, text]", "name: guide\ndescription: ' '",
                "name: guide\ndescription: ok\n" + "#\n".repeat(81),
                "name: guide\ndescription: ok\n#" + "x".repeat(4096))) {
            reject("---\n$header\n---\nBody".toByteArray())
        }
        reject((markdown + "x".repeat(5000) + "\u0000").toByteArray())
        reject((markdown + "x".repeat(5000)).toByteArray() + 0xFF.toByte())
    }

    @Test fun appliesTheSameByteLimitToPlainAndCompressedUtf8Input() {
        val exact = markdown + "a".repeat(65536 - markdown.toByteArray().size)
        assertEquals(65536, read(exact.toByteArray()).byteCount)
        assertEquals(exact, read(zip("SKILL.md" to exact)).content)
        reject((exact + "界").toByteArray())
        reject(zip("SKILL.md" to exact + "界"))
        reject("PK".toByteArray() + ByteArray(2 * 1024 * 1024))
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun readsOnePassWithoutDependingOnProviderSizesOrSeekSupport() {
        val data = markdown.toByteArray()
        val input = object : InputStream() {
            var index = 0
            override fun read() = if (index == data.size) -1 else data[index++].toInt() and 255
        }
        val frozen = StudioSkillImport.read(input, cache.root)
        data.fill(0)
        assertEquals(markdown, frozen.content)
    }

    private fun read(bytes: ByteArray) = bytes.inputStream().use { StudioSkillImport.read(it, cache.root) }

    private fun reject(bytes: ByteArray) {
        assertThrows(IllegalArgumentException::class.java) { read(bytes) }
    }

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive ->
            for ((path, content) in entries) {
                archive.putNextEntry(ZipEntry(path))
                archive.write(content.toByteArray())
                archive.closeEntry()
            }
        }
        return output.toByteArray()
    }
}
