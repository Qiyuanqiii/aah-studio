package dev.aah.lab

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.dircache.DirCacheEditor
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectInserter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun intentToAddIsAWorkingAdditionNotStagedContent() {
        val project = temporary.newFolder()
        val path = "nested/feature.txt"
        val file = project.resolve("nested").apply { mkdir() }.resolve("feature.txt")
        val index = project.resolve(".git/index")
        // Git 2.56: git init; mkdir nested; touch nested/feature.txt; git add -N nested/feature.txt.
        // JGit reads extended index flags but exposes no public setter for intent-to-add.
        val intentIndex = java.util.Base64.getDecoder().decode(
            "RElSQwAAAAMAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACBpAAAAAAAAAAAAAAAAOad4puy0dZD" +
                "S4sprnda2MLkjFORQBIgAG5lc3RlZC9mZWF0dXJlLnR4dAAAAAAAAEk2YqleM6OGjRdCBV8z4GjMoIAh",
        )
        // Same index after git update-index --skip-worktree nested/feature.txt.
        val skippedIntentIndex = java.util.Base64.getDecoder().decode(
            "RElSQwAAAAMAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACBpAAAAAAAAAAAAAAAAOad4puy0dZD" +
                "S4sprnda2MLkjFORQBJgAG5lc3RlZC9mZWF0dXJlLnR4dAAAAAAAAMgSzH2KCFuyX9NLL8/pTDBnhc+V",
        )
        Git.init().setDirectory(project).call().use { git ->
            fun patch(staged: Boolean, selected: String = "") =
                reader().diff(project.entry(), staged = staged, path = selected, offset = 0).text
            // A regular empty tracked entry has the same object ID, but is not a placeholder.
            file.writeText("")
            git.add().addFilepattern(path).call()
            assertTrue("new file mode" in patch(true))
            assertEquals("", patch(false))

            index.writeBytes(skippedIntentIndex)
            assertEquals("", readStatus(project))
            assertEquals("", patch(false))
            assertEquals("", patch(true))
            index.writeBytes(intentIndex)
            assertEquals(" A $path", readStatus(project))
            assertEquals("", patch(true))
            assertTrue("new file mode" in patch(false))
            project.resolve(".git/info").mkdirs()
            project.resolve(".git/info/attributes").writeText("nested/*.txt text eol=lf\n")
            file.writeText("first line\r\n")
            project.resolve("nested/untracked.txt").writeText("not part of the patch\n")
            val working = patch(false)
            assertTrue(working, "--- /dev/null\n+++ b/$path" in working && "+first line\n" in working)
            assertEquals("", patch(true))
            assertEquals("first line\r\n", file.readText())
            assertFalse(working, "untracked" in working)
            assertEquals(working, patch(false, "nested"))
            assertEquals("", patch(false, "nested/untracked.txt"))
            assertArrayEquals(intentIndex, index.readBytes())

            assertTrue(file.delete())
            assertEquals("", patch(true))
            assertTrue("deleted file mode" in patch(false))
            assertArrayEquals(intentIndex, index.readBytes())

            // Former HEAD content is staged for deletion if re-added with intent only.
            file.writeText("old body\n")
            git.add().addFilepattern(path).call()
            git.commit().setMessage("track file").setAuthor("Test", "test@example.com")
                .setCommitter("Test", "test@example.com").call()
            index.writeBytes(intentIndex)
            val status = readStatus(project)
            val stagedDeletion = patch(true)
            val workingAddition = patch(false)
            assertTrue(status, "DA $path" in status.lines())
            assertTrue(stagedDeletion, "deleted file mode" in stagedDeletion && "-old body" in stagedDeletion)
            assertTrue(workingAddition, "new file mode" in workingAddition && "+old body" in workingAddition)
            assertArrayEquals(intentIndex, index.readBytes())

            index.writeBytes(skippedIntentIndex)
            assertTrue("D  $path" in readStatus(project).lines())
            assertEquals(stagedDeletion, patch(true))
            assertEquals("", patch(false))
            assertArrayEquals(skippedIntentIndex, index.readBytes())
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

    @Test fun workingDiffUsesTheSamePathSpecificLineEndingsAsTheIndexComparison() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            git.repository.config.apply {
                setBoolean("core", null, "autocrlf", true)
                save()
            }
            val src = project.resolve("src").apply { mkdir() }
            project.resolve(".gitattributes").writeText("*.txt -text\n")
            src.resolve(".gitattributes").writeText("normalized.txt text eol=crlf\n")
            val normalized = src.resolve("normalized.txt")
            val literal = src.resolve("literal.txt")
            for (file in listOf(normalized, literal)) file.writeText("first\r\nsecond\r\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
            for (file in listOf(normalized, literal)) file.writeText("first\r\nnew second\r\n")
            val index = project.resolve(".git/index").readBytes()

            fun patch(file: File) = reader().diff(project.entry(), false, "src/${file.name}", 0).text
            val textPatch = patch(normalized)
            assertTrue(textPatch, " first\n-second\n+new second\n" in textPatch)
            val bytePatch = patch(literal)
            assertTrue(bytePatch, " first\r\n-second\r\n+new second\r\n" in bytePatch)
            assertEquals("", reader().diff(project.entry(), true, "src", 0).text)
            assertArrayEquals(index, project.resolve(".git/index").readBytes())
            for (file in listOf(normalized, literal)) assertEquals("first\r\nnew second\r\n", file.readText())
        }
    }

    @Test fun refusesToShowBytesThatNoLongerMatchTheScannedPatch() {
        val project = temporary.newFolder()
        val src = project.resolve("src").apply { mkdir() }
        val file = src.resolve("file.txt")
        Git.init().setDirectory(project).call().use { git ->
            project.resolve(".gitattributes").writeText("*.txt text eol=crlf\n")
            file.writeText("first\r\nsecond\r\n")
            git.add().addFilepattern(".").call()
            // Same normalized length and increased normalized length both need a retry.
            for (replacement in listOf("first\r\nother\r\n", "first\r\na much longer edit\r\n")) {
                file.writeText("first\r\nthird\r\n")
                var visits = 0
                val changed = ProjectGitStatus(temporary.newFolder(), { directory ->
                    val path = File(directory.id)
                    if (path == src && ++visits == 2) file.writeText(replacement)
                    path.listFiles()!!.map { it.entry() }
                }, { File(it.id).inputStream() }, {})
                val error = assertThrows(ProjectAccessException::class.java) {
                    changed.diff(project.entry(), false, "src/file.txt", 0)
                }
                assertTrue(error.message.orEmpty().contains("src/file.txt"))
            }
        }
    }

    @Test fun autoTextPreviewDoesNotPublishAPrefixGuessForALateBinaryMarker() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve(".gitattributes").writeText("*.ppm text=auto\n")
            val image = project.resolve("swatch.ppm")
            // A valid P6 image can begin with a long printable comment before its first pixel.
            fun pixels(ending: String) = ("P6" + ending + "#" + "A".repeat(120_000) + ending +
                "1 1\n255\n").toByteArray() + byteArrayOf(0, 60, 70)
            image.writeBytes(pixels("\n"))
            val notes = project.resolve("notes.txt").apply { writeText("draft\n") }
            git.add().addFilepattern(".").call()
            val index = project.resolve(".git/index").readBytes()
            val current = pixels("\r\n")
            image.writeBytes(current)
            val patch = reader().diff(project.entry(), false, "swatch.ppm", 0)
            assertTrue(patch.text, "omitted for swatch.ppm" in patch.text)
            assertFalse(patch.text, "index " in patch.text)
            assertNull(patch.nextOffset)
            assertArrayEquals(current, image.readBytes())
            assertArrayEquals(index, project.resolve(".git/index").readBytes())
            // The ordinary textual patch and the omission both survive pagination of the whole tree.
            notes.writeText((1..900).joinToString("\n", postfix = "\n") { "updated paragraph $it" })
            val text = StringBuilder()
            var offset = 0
            do {
                val page = reader().diff(project.entry(), false, "", offset)
                text.append(page.text)
                val next = page.nextOffset ?: break
                assertTrue(next > offset)
                offset = next
            } while (true)
            assertTrue(offset > 0)
            assertTrue("+updated paragraph 900\n" in text)
            assertEquals(1, "omitted for swatch.ppm".toRegex().findAll(text).count())
            image.writeBytes(pixels("\n"))
            assertEquals("", reader().diff(project.entry(), false, "swatch.ppm", 0).text)
        }
    }

    @Test fun statusUsesTheCompleteBinaryEvidenceForTrackedAutoFiles() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve(".gitattributes").writeText("*.ppm text=auto\n*.txt text=auto\n")
            val assets = project.resolve("art").apply { mkdir() }
            val image = assets.resolve("card.ppm")
            val text = assets.resolve("notes.txt")
            fun swatch(eol: String) = ("P6" + eol + "# " + "x".repeat(24_000) + eol +
                "2 1\n255\n").encodeToByteArray() + byteArrayOf(0, 82, 93, 101, 33, 47)
            image.writeBytes(swatch("\n"))
            text.writeText("caption\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("art").setAuthor("User", "user@example.com").call()
            val index = project.resolve(".git/index").readBytes()
            text.writeText("caption\r\n") // Ordinary auto text remains clean after normalization.
            image.writeBytes(swatch("\r\n"))
            assertEquals(" M art/card.ppm", readStatus(project))
            assertArrayEquals(index, project.resolve(".git/index").readBytes())
            assertArrayEquals(swatch("\r\n"), image.readBytes())
            image.writeBytes(swatch("\n"))
            assertEquals("", readStatus(project))
        }
    }

    @Test fun ordinaryGitTextControlsDoNotCreateAnOmittedDiffInACleanWorktree() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            val file = project.resolve("ordinary.txt")
            val content = "note\u0008\t\u000C\u001B\r\n" + "news\r\n".repeat(50) + "\u0001\r\n\u001A"
            project.resolve(".gitattributes").writeText("*.txt text=auto\n")
            file.writeText(content)
            git.add().addFilepattern(".").call()
            assertEquals("", reader().diff(project.entry(), false, file.name, 0).text)
            assertEquals(content, file.readText())
        }
    }

    @Test fun explicitTextUsesTheNormalizedBlobEvenWithAnEarlyOrLateNul() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve(".gitattributes").writeText("*.dat text eol=lf\n")
            val file = project.resolve("asset.dat")
            file.writeText("placeholder\n")
            git.add().addFilepattern(".").call()
            for (nul in listOf(0, 70 * 1024)) {
                val body = ByteArray(72 * 1024) { 65 }.apply { this[nul] = 0 }
                val raw = body + "\r\n".toByteArray()
                val normalized = body + '\n'.code.toByte()
                val expected = ObjectInserter.Formatter().use { it.idFor(Constants.OBJ_BLOB, normalized) }
                file.writeBytes(raw)
                val index = project.resolve(".git/index").readBytes()
                val patch = reader().diff(project.entry(), false, file.name, 0).text
                assertTrue(patch, "Binary files differ" in patch)
                assertTrue(patch, ".." + expected.name.take(7) in patch)
                assertArrayEquals(raw, file.readBytes())
                assertArrayEquals(index, project.resolve(".git/index").readBytes())
                file.writeBytes(normalized)
                git.add().addFilepattern(file.name).call()
                git.commit().setMessage("normalized").setAuthor("Test", "test@example.com").call()
                file.writeBytes(raw)
                assertEquals("", readStatus(project))
                assertEquals("", reader().diff(project.entry(), false, file.name, 0).text)
            }
        }
    }

    @Test fun unsupportedWorkingTreeEncodingCannotPublishAnEolOnlyPreview() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            val dir = project.resolve("docs").apply { mkdir() }
            val file = dir.resolve("asset.dat").apply { writeText("staged\n") }
            val attrs = dir.resolve(".gitattributes").apply { writeText("*.dat text eol=lf working-tree-encoding=UTF-8\n") }
            git.add().addFilepattern(".").call()
            attrs.writeText("*.dat text eol=lf working-tree-encoding=UTF-16LE\n")
            val raw = "\u0D15\n".toByteArray(Charsets.UTF_16LE)
            file.writeBytes(raw)
            val index = project.resolve(".git/index").readBytes()
            val path = "docs/asset.dat"
            val error = assertThrows(ProjectAccessException::class.java) {
                reader().diff(project.entry(), false, path, 0)
            }
            assertTrue(error.message.orEmpty().contains("working-tree-encoding"))
            assertTrue(error.message.orEmpty().contains(path))
            assertThrows(ProjectAccessException::class.java) { readStatus(project) }
            assertTrue("+staged\n" in reader().diff(project.entry(), true, path, 0).text)
            assertArrayEquals(index, project.resolve(".git/index").readBytes())
            assertArrayEquals(raw, file.readBytes())
        }
    }

    @Test fun recognizesOnlyStandaloneGitStatusAliases() {
        for (script in listOf("git status", "git status -s", "git status --short", "git status --porcelain", "git status --porcelain=v1")) {
            assertTrue(script, isGitStatusCommand(script))
        }
        for (script in listOf("git status --porcelain=v2", "git status; git add .", "git\nstatus", "git status > output")) {
            assertFalse(script, isGitStatusCommand(script))
        }
    }

    @Test fun diffsIndexAndWorkTreeSeparatelyThroughAuthorizedPaths() {
        val project = temporary.newFolder()
        val source = project.resolve("src").apply { mkdir() }.resolve("file.txt")
        val protected = project.resolve(".env")
        Git.init().setDirectory(project).call().use { git ->
            source.writeText("base\n")
            protected.writeText("private initial\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
            source.writeText("staged\n")
            protected.writeText("private staged\n")
            project.resolve(".gitignore").writeText("src/\n")
            git.add().addFilepattern(".").call()
            source.writeText("working\n")
            protected.writeText("private worktree\n")
            project.resolve("untracked.txt").writeText("untracked\n")

            val staged = reader().diff(project.entry(), staged = true, path = "", offset = 0)
            assertTrue(staged.text, "-base\n+staged\n" in staged.text)
            assertFalse(".env" in staged.text)

            val working = reader {
                check(it.name !in setOf(".env", "untracked.txt"))
                it.inputStream()
            }.diff(project.entry(), staged = false, path = "", offset = 0)
            assertTrue(working.text, "-staged\n+working\n" in working.text)
            assertFalse(".env" in working.text)
            assertFalse("untracked" in working.text)
            assertEquals("", reader().diff(project.entry(), staged = false, path = "src-extra", offset = 0).text)
            assertEquals(working, reader().diff(project.entry(), staged = false, path = "src", offset = 0))
        }
    }

    @Test fun aProviderContentEditPreservesTheExecutableModeFromTheIndex() {
        val project = temporary.newFolder()
        val path = "app/gradlew"
        val wrapper = project.resolve("app").apply { mkdir() }.resolve("gradlew")
        Git.init().setDirectory(project).call().use { git ->
            wrapper.writeText("build\n")
            git.add().addFilepattern(path).call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com")
                .setCommitter("Test", "test@example.com").call()

            // Stage the executable bit in the index, even on a non-POSIX test host.
            val editor = git.repository.lockDirCache().editor()
            editor.add(object : DirCacheEditor.PathEdit(path) {
                override fun apply(entry: DirCacheEntry) { entry.fileMode = FileMode.EXECUTABLE_FILE }
            })
            assertTrue(editor.commit())
            wrapper.appendText("test\n")
            val indexBytes = project.resolve(".git/index").readBytes()
            val staged = reader().diff(project.entry(), staged = true, path = path, offset = 0).text
            assertTrue(staged, "old mode 100644\nnew mode 100755" in staged)
            val working = reader().diff(project.entry(), staged = false, path = path, offset = 0).text
            assertTrue(working, working.lineSequence().any { it.startsWith("index ") && it.endsWith(" 100755") })
            assertFalse(working, "old mode " in working || "new mode " in working)
            assertTrue(working, "+test\n" in working)
            assertEquals("MM $path", readStatus(project))
            assertEquals("build\ntest\n", wrapper.readText())
            assertArrayEquals(indexBytes, project.resolve(".git/index").readBytes())
        }
    }

    @Test fun readsAndPagesCommitHistoryFromHeadAndHonorsShallowSnapshots() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            val root = project.entry()
            assertTrue(reader().log(root, 10, 0).commits.isEmpty())
            val initial = git.commit().setMessage("first").setAuthor("Author", "test@example.com")
                .setCommitter("Test", "test@example.com").setAllowEmpty(true).call()
            val latest = git.commit().setMessage("second\n\nbody").setAuthor("Author", "test@example.com")
                .setCommitter("Test", "test@example.com").setAllowEmpty(true).call()
            val first = reader().log(root, 1, 0)
            assertEquals(ProjectGitCommit(latest.name, "second", "Author", latest.authorIdent.whenAsInstant.toString()), first.commits.single())
            assertEquals(1, first.nextOffset)
            val second = reader().log(root, 1, requireNotNull(first.nextOffset))
            assertEquals(initial.name, second.commits.single().id)
            assertNull(second.nextOffset)

            project.resolve(".git/shallow").writeText("${latest.name}\n")
            val shallow = reader().log(root, 10, 0)
            assertEquals(listOf(latest.name), shallow.commits.map(ProjectGitCommit::id))
            assertNull(shallow.nextOffset)
        }
    }

    private fun readStatus(
        project: File,
        includeIgnored: Boolean = false,
        open: (File) -> java.io.InputStream = { it.inputStream() },
    ): String = reader(open).read(project.entry(), includeIgnored)

    private fun reader(open: (File) -> java.io.InputStream = { it.inputStream() }): ProjectGitStatus = ProjectGitStatus(
        cacheDirectory = temporary.newFolder(),
        list = { directory -> File(directory.id).listFiles()!!.map { it.entry() } },
        open = { entry -> open(File(entry.id)) },
        checkCancelled = {},
    )

    private fun File.entry() = GitStatusEntry(absolutePath, name, isDirectory, if (isFile) length() else null)
}
