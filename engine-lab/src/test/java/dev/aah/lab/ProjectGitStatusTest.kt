package dev.aah.lab

import org.eclipse.jgit.api.Git
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ProjectGitStatusTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun comparesPackedHeadWithIndexAndWorkingTree() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve(".gitignore").writeText("ignored/\n")
            project.resolve("both.txt").writeText("original\n")
            project.resolve("removed.txt").writeText("original\n")
            project.resolve("deleted.txt").writeText("original\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
            git.gc().setAggressive(true).call()
            assertTrue(project.resolve(".git/objects/pack").listFiles().orEmpty().any { it.extension == "pack" })

            assertEquals("", readStatus(project))
            project.resolve("both.txt").writeText("staged\n")
            project.resolve("added.txt").writeText("added\n")
            git.add().addFilepattern("both.txt").addFilepattern("added.txt").call()
            git.rm().addFilepattern("removed.txt").call()
            project.resolve("both.txt").writeText("edited\n")
            assertTrue(project.resolve("deleted.txt").delete())
            project.resolve("new file.txt").writeText("new\n")
            project.resolve("ignored").mkdir()
            project.resolve("ignored/secret.txt").writeText("ignored\n")
            project.resolve(".git/info").mkdirs()
            project.resolve(".git/info/exclude").writeText("local.txt\n")
            project.resolve("local.txt").writeText("excluded\n")

            val index = project.resolve(".git/index").readBytes()
            val expected = listOf("A  added.txt", "MM both.txt", " D deleted.txt", "D  removed.txt", "?? \"new file.txt\"")
            assertEquals(expected, readStatus(project).lines())
            assertEquals(expected + listOf("!! ignored/", "!! local.txt"), readStatus(project, includeIgnored = true).lines())
            assertArrayEquals(index, project.resolve(".git/index").readBytes())
        }
    }

    @Test fun readsUnbornBranchAndReportsMissingMetadata() {
        val project = temporary.newFolder()
        assertThrows(ProjectAccessException::class.java) { readStatus(project) }
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("new.txt").writeText("initial\n")
            assertEquals("?? new.txt", readStatus(project))
            git.add().addFilepattern("new.txt").call()
            assertEquals("A  new.txt", readStatus(project))
            assertTrue(project.resolve(".git/HEAD").delete())
            assertThrows(ProjectAccessException::class.java) { readStatus(project) }
        }
    }

    @Test fun refusesConfiguredCleanFilterAndPropagatesProviderReadFailure() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("file.txt").writeText("staged\n")
            git.add().addFilepattern(".").call()
            val readError = assertThrows(IOException::class.java) {
                readStatus(project, open = { if (it.name == "file.txt") throw IOException("provider failure") else it.inputStream() })
            }
            assertEquals("provider failure", readError.message)

            project.resolve(".gitattributes").writeText("file.txt filter=project-filter\n")
            git.repository.config.apply {
                setString("filter", "project-filter", "clean", "touch invoked.txt")
                save()
            }
            assertThrows(ProjectAccessException::class.java) { readStatus(project) }
            assertFalse(project.resolve("invoked.txt").exists())
        }
    }

    @Test fun pagesLargeStatusWithoutLosingEntries() {
        val status = (1..2_000).joinToString("\n") { "?? src/new-file-$it.kt" }
        val text = buildString {
            var offset = 0
            do {
                val page = readGitStatusPage(status, offset, 16 * 1024 - 100)
                assertTrue(page.text.length <= 16 * 1024 - 100)
                if (page.nextOffset != null) assertTrue(page.text.endsWith('\n'))
                append(page.text)
                offset = page.nextOffset ?: break
            } while (true)
        }
        assertEquals(status, text)
        assertEquals(GitStatusPage(""), readGitStatusPage("", 0, 100))
    }

    @Test fun pagesAnOversizedStatusLineAtACharacterBoundary() {
        val status = "?? abc\uD83D\uDE00def"
        val first = readGitStatusPage(status, 0, 7)
        assertEquals(GitStatusPage("?? abc", 6), first)
        assertEquals(GitStatusPage("\uD83D\uDE00def"), readGitStatusPage(status, 6, 7))
        assertThrows(IllegalArgumentException::class.java) { readGitStatusPage(status, 7, 7) }
    }

    @Test fun recognizesOnlyStandaloneGitStatusAliases() {
        for (script in listOf("git status", "git status -s", "git status --short", "git status --porcelain", "git status --porcelain=v1")) {
            assertTrue(script, isGitStatusCommand(script))
        }
        for (script in listOf("git status --porcelain=v2", "git status; git add .", "git\nstatus", "git status > output")) {
            assertFalse(script, isGitStatusCommand(script))
        }
    }

    private fun readStatus(
        project: File,
        includeIgnored: Boolean = false,
        open: (File) -> java.io.InputStream = { it.inputStream() },
    ): String = ProjectGitStatus(
        cacheDirectory = temporary.newFolder(),
        list = { directory -> File(directory.id).listFiles()!!.map { it.entry() } },
        open = { entry -> open(File(entry.id)) },
        checkCancelled = {},
    ).read(project.entry(), includeIgnored)

    private fun File.entry() = GitStatusEntry(absolutePath, name, isDirectory, if (isFile) length() else null)
}
