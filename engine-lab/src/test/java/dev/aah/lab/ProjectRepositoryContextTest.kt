package dev.aah.lab

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectRepositoryContextTest {
    @Test fun repositoryFilesAreReadableAndSearchable() {
        val paths = listOf(
            "README", "README.md", "AGENTS.md", "gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.properties",
            ".github/workflows/build_test.yaml", ".github/ci-gradle.properties", ".github/actions/setup/action.yml",
            ".github/scripts/validate.sh", "scripts/build.ps1", "ci/check.py", "tools/verify.sh", ".gitignore",
            "docs/architecture/overview.md", "lib/src/feature.rs", "app/src/main/cpp/engine.cc",
            "build-logic/src/main/kotlin/CMakeLists.txt", "nested/build.gradle", "data/catalog.custom",
        )
        for (path in paths) {
            assertTrue(path, ProjectRepositoryContext.allowsFile(path))
        }
        assertTrue(ProjectRepositoryContext.allowsFile("gradle/libs.versions.toml"))
    }

    @Test fun listsRepositoryContextWithoutTraversingLocalOrGeneratedDirectories() {
        for (path in listOf(".github", ".github/workflows", "gradle/wrapper", "scripts", "docs", "libs/module/src")) {
            assertTrue(path, ProjectRepositoryContext.allowsDirectory(path))
        }
        for (path in listOf(".git", ".gradle", "build", "scripts/node_modules", "tools/generated", ".github/.git", "ci/secrets")) {
            assertFalse(path, ProjectRepositoryContext.allowsDirectory(path))
        }
        for (path in listOf(
            "local.properties", "gradle/wrapper/gradle-wrapper.jar", ".github/.env", ".github/credentials.yml",
            "ci/secrets/config.yml", "scripts/deploy.jks", "tools/build/generated.sh", "tools/../README.md",
            "app/src/main/.git/config", "app/src/main/assets/.env.test", "app/src/main/creds/service-account.json",
        )) {
            assertFalse(path, ProjectRepositoryContext.allowsFile(path))
        }
    }

    @Test fun largeSingleLineCanBeReadToTheEndWithoutLosingCharacters() {
        val first = "a".repeat(12_000) + "𐐷" + "b".repeat(1_100_000)
        val text = "$first\r\n第二行\r第三行\n"
        val bytes = text.toByteArray()
        val page = ProjectTextReader(bytes.inputStream()).use {
            it.readPage(ProjectTextPosition(), 12_001, 100)
        }
        assertEquals("a".repeat(12_000) + "𐐷", page.content)
        assertEquals(ProjectTextPosition(1, 12_003), page.next)
        val tailPage = ProjectTextReader(bytes.inputStream()).use {
            it.readPage(ProjectTextPosition(1, first.length - 1), 100, 10)
        }
        assertEquals("bb\r\n第二行\r第三行\n", tailPage.content)
        assertNull(tailPage.next)
    }

    @Test fun shortReadsKeepCrLfAndSurrogatePairsTogetherAcrossPageBoundaries() {
        val input = object : ByteArrayInputStream("a\r\n🦉\rB\nC".toByteArray()) {
            override fun available() = 0
            override fun read(bytes: ByteArray, offset: Int, length: Int) = super.read(bytes, offset, minOf(1, length))
        }
        ProjectTextReader(input).use { reader ->
            assertTrue(reader.hasMore())
            assertTrue(reader.hasMore())
            assertEquals(ProjectTextPage("a\r\n", ProjectTextPosition(2, 1)), reader.readPage(reader.position, 2, 10))
            assertEquals(ProjectTextPage("🦉", ProjectTextPosition(2, 3)), reader.readPage(reader.position, 1, 10))
            assertEquals(ProjectTextPage("\rB\n", ProjectTextPosition(4, 1)), reader.readPage(reader.position, 10, 2))
            assertEquals(ProjectTextPage("C"), reader.readPage(reader.position, 10, 2))
            assertFalse(reader.hasMore())
        }
    }

    @Test fun malformedTextAfterAFullBlockDiscardsOnlyTheCurrentFilesMatches() {
        val search = ProjectTextSearch("needle")
        ProjectTextReader("needle".byteInputStream()).use { search.scan("valid", it, null) }
        val prefix = ("needle\n" + "x".repeat(DEFAULT_BUFFER_SIZE)).toByteArray()
        for (suffix in listOf(byteArrayOf(0), byteArrayOf(0xc3.toByte(), 0x28))) {
            ProjectTextReader((prefix + suffix).inputStream()).use { assertNull(search.scan("invalid", it, null)) }
        }
        assertEquals(listOf(ProjectTextMatch("valid", 1, "needle")), search.matches)
    }

    @Test fun searchResumesAcrossAnUnmatchedMegabyteAndFindsTheSplitMatch() {
        val path = "docs/测试/file.data"
        val text = "x".repeat(999_997) + "needle" + "x".repeat(600_000) + "\nneedle\n"
        val bytes = text.toByteArray()
        val first = ProjectTextSearch("needle")
        val cursor = ProjectTextReader(bytes.inputStream()).use {
            requireNotNull(first.scan(path, it, null))
        }
        assertTrue(first.matches.isEmpty())
        assertEquals(cursor, ProjectSearchCursor.decode(cursor.encode()))
        val second = ProjectTextSearch("needle")
        assertNull(ProjectTextReader(bytes.inputStream()).use { second.scan(path, it, cursor) })
        assertEquals(listOf(1, 2), second.matches.map(ProjectTextMatch::line))
        assertEquals(listOf(999_998, 1), second.matches.map(ProjectTextMatch::column))
        assertTrue(second.matches.all { it.path == path && "needle" in it.preview })
    }

    @Test fun searchColumnsCanResumeWithinALongLineAcrossAChunkAndUnicode() {
        val text = "头\r\n" + "a".repeat(4092) + "🐾needle and more"
        for (regex in listOf(false, true)) {
            val search = ProjectTextSearch("needle", regex)
            ProjectTextReader(text.byteInputStream()).use { assertNull(search.scan("note", it, null)) }
            val match = search.matches.single()
            assertEquals(2, match.line)
            assertEquals(4095, match.column)
            assertEquals(" [first_column=4095]", match.columnHint)
            ProjectTextReader(text.byteInputStream()).use {
                val page = it.readPage(ProjectTextPosition(match.line, match.column), 6, 1)
                assertEquals("needle", page.content)
                assertEquals(ProjectTextPosition(2, 4101), page.next)
            }
        }
    }

    @Test fun searchSkipsBinaryAndContinuesOnTheNextMatchingLine() {
        val search = ProjectTextSearch("repeat")
        val text = "repeat\n".repeat(30)
        val bytes = text.toByteArray()
        ProjectTextReader("repeat\u0000invalid".byteInputStream()).use {
            assertNull(search.scan("unfamiliar.bin", it, null))
        }
        ProjectTextReader(byteArrayOf(0xc3.toByte(), 0x28).inputStream()).use {
            assertNull(search.scan("invalid-encoding", it, null))
        }
        assertTrue(search.matches.isEmpty())
        val cursor = ProjectTextReader(bytes.inputStream()).use { requireNotNull(search.scan("normal.txt", it, null)) }
        assertEquals((1..24).toList(), search.matches.map(ProjectTextMatch::line))
        val continued = ProjectTextSearch("repeat")
        assertNull(ProjectTextReader(bytes.inputStream()).use { continued.scan("normal.txt", it, cursor) })
        assertEquals((25..30).toList(), continued.matches.map(ProjectTextMatch::line))
    }

    @Test fun searchReportsALongMatchingLineOnlyOnceAcrossPages() {
        val bytes = ("needle" + "x".repeat(1_100_000) + "needle\nneedle\n").toByteArray()
        val first = ProjectTextSearch("needle")
        val cursor = ProjectTextReader(bytes.inputStream()).use { requireNotNull(first.scan("notes", it, null)) }
        assertEquals(listOf(1), first.matches.map(ProjectTextMatch::line))
        val second = ProjectTextSearch("needle")
        assertNull(ProjectTextReader(bytes.inputStream()).use { second.scan("notes", it, cursor) })
        assertEquals(listOf(2), second.matches.map(ProjectTextMatch::line))
    }

    @Test fun globsMatchOnlyFileNamesAndTreatOtherCharactersLiterally() {
        val matches = projectFilenameGlob("Test[?]-*.kt")
        assertTrue(matches("nested/deeper/Test[🦉]-One.kt"))
        assertFalse(matches("nested/Test[🦉]-One.kt/README.md"))
        assertFalse(matches("nested/Test🦉-One.kt"))
        assertFalse(matches("nested/Test[x]-One.KT"))
        assertThrows(IllegalArgumentException::class.java) { projectFilenameGlob("../*.kt") }
    }

    @Test fun regexSearchResumesWithinAnOversizedLineWithoutMatchingItsSuffix() {
        val bytes = ("x".repeat(1_100_000) + "needle1\nneedle2\r\n\nnot needle3\n").toByteArray()
        val first = ProjectTextSearch("^needle[0-9]$", regex = true)
        val cursor = ProjectTextReader(bytes.inputStream()).use { requireNotNull(first.scan("example.txt", it, null)) }
        assertTrue(first.matches.isEmpty())
        assertEquals(1, first.skippedLongLines)
        val second = ProjectTextSearch("^needle[0-9]$", regex = true)
        assertNull(ProjectTextReader(bytes.inputStream()).use { second.scan("example.txt", it, cursor) })
        assertEquals(listOf(ProjectTextMatch("example.txt", 2, "needle2")), second.matches)
        assertEquals(0, second.skippedLongLines)
    }

    @Test fun rejectsInvalidAndOversizedRegexPrograms() {
        assertThrows(IllegalArgumentException::class.java) { ProjectTextSearch("[broken", regex = true) }
        assertThrows(IllegalArgumentException::class.java) { ProjectTextSearch("a{1000}a{1000}a{1000}", regex = true) }
    }
}
