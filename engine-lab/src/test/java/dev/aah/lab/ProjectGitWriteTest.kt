package dev.aah.lab

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ProjectGitWriteTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun commitsEveryChangeAndLeavesACleanRepository() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("kept.txt").writeText("original\n")
            project.resolve("deleted.txt").writeText("original\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            project.resolve("kept.txt").writeText("edited\n")
            project.resolve("added.txt").writeText("added\n")
            assertTrue(project.resolve("deleted.txt").delete())
            project.resolve(".gitignore").writeText("ignored/\n")
            project.resolve("ignored").apply { mkdir() }.resolve("secret.txt").writeText("ignored\n")

            val written = mutableListOf<String>()
            val result = writer(project, written).commit(project.entry(), "second commit", "Author", "author@example.com")

            assertEquals(listOf(".gitignore", "added.txt", "deleted.txt", "kept.txt"), result.committed)
            assertTrue(result.excluded.isEmpty())
            assertTrue(written.none { it.startsWith("logs/") })
            assertTrue(written.indexOf("index") > written.indexOfLast { it.startsWith("objects/") })
            assertTrue(written.indexOfLast { it.startsWith("refs/") } > written.indexOf("index"))

            val head = Git.open(project).use { it.log().setMaxCount(1).call().single() }
            assertEquals(result.id, head.name)
            assertEquals("second commit", head.shortMessage)
            assertEquals("Author", head.authorIdent.name)
            assertEquals("author@example.com", head.authorIdent.emailAddress)
            assertTrue(Git.open(project).use { it.status().call().isClean })
        }
    }

    @Test fun createsTheFirstCommitOnAnUnbornBranch() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use {
            project.resolve("first.txt").writeText("content\n")
            val written = mutableListOf<String>()
            val result = writer(project, written).commit(project.entry(), "first commit", "Author", "author@example.com")

            assertEquals(listOf("first.txt"), result.committed)
            assertTrue("index" in written)
            assertTrue(written.any { it.startsWith("refs/") })
            assertEquals(result.id, Git.open(project).use { it.log().setMaxCount(1).call().single() }.name)
            assertTrue(Git.open(project).use { it.status().call().isClean })
        }
    }

    @Test fun refusesAnUnconfiguredIdentityWithoutWritingAnything() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use {
            project.resolve("file.txt").writeText("content\n")
            val written = mutableListOf<String>()
            val git = writer(project, written)
            val identities = listOf(
                "" to "author@example.com", "   " to "author@example.com", "Author" to "",
                "Author" to "author.example.com", "Author\u0000" to "author@example.com",
            )
            for ((name, email) in identities) {
                val error = assertThrows(IllegalArgumentException::class.java) {
                    git.commit(project.entry(), "message", name, email)
                }
                assertTrue(error.message.orEmpty(), "author" in error.message.orEmpty())
            }
            assertThrows(IllegalArgumentException::class.java) { git.commit(project.entry(), "  ", "Author", "author@example.com") }

            assertTrue(written.isEmpty())
            assertEquals(listOf("file.txt"), Git.open(project).use { it.status().call().untracked.toList() })
        }
    }

    @Test fun reportsNothingToCommitWithoutWritingAnything() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("file.txt").writeText("content\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            val written = mutableListOf<String>()
            val error = assertThrows(ProjectAccessException::class.java) {
                writer(project, written).commit(project.entry(), "message", "Author", "author@example.com")
            }
            assertTrue(error.message.orEmpty(), "没有可提交的改动" in error.message.orEmpty())
            assertTrue(written.isEmpty())
            assertTrue(Git.open(project).use { it.status().call().isClean })
        }
    }

    @Test fun keepsProtectedFilesOutOfTheCommitAndReportsThem() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("source.txt").writeText("original\n")
            project.resolve(".env").writeText("TOKEN=old\n")
            project.resolve("library.so").writeText("binary\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            project.resolve("source.txt").writeText("edited\n")
            project.resolve(".env").writeText("TOKEN=new\n")
            project.resolve("library.so").writeText("changed\n")
            project.resolve("local.properties").writeText("sdk.dir=/opt\n")
            project.resolve("node_modules").apply { mkdir() }.resolve("package.js").writeText("module\n")

            val result = writer(project).commit(project.entry(), "message", "Author", "author@example.com")

            assertEquals(listOf("source.txt"), result.committed)
            assertEquals(listOf(".env", "library.so", "local.properties", "node_modules/package.js"), result.excluded)
            val status = Git.open(project).use { it.status().call() }
            assertEquals(listOf(".env", "library.so"), status.modified.sorted())
            assertEquals(listOf("local.properties", "node_modules/package.js"), status.untracked.sorted())
        }
    }

    @Test fun commitsChangesThatAreOnlyStaged() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("tracked.txt").writeText("original\n")
            git.add().addFilepattern("tracked.txt").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            project.resolve("tracked.txt").writeText("staged\n")
            project.resolve("added.txt").writeText("staged new file\n")
            git.add().addFilepattern(".").call()

            val result = writer(project).commit(project.entry(), "staged only", "Author", "author@example.com")

            assertEquals(listOf("added.txt", "tracked.txt"), result.committed)
            assertTrue(result.excluded.isEmpty())
            assertEquals(result.id, Git.open(project).use { it.log().setMaxCount(1).call().single() }.name)
            assertEquals("staged\n", committedContent(project, "tracked.txt"))
            assertEquals("staged new file\n", committedContent(project, "added.txt"))
            assertTrue(Git.open(project).use { it.status().call().isClean })
        }
    }

    @Test fun keepsStagedProtectedFilesOutOfTheCommitAndReportsThem() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("source.txt").writeText("original\n")
            project.resolve(".env").writeText("TOKEN=old\n")
            project.resolve("library.so").writeText("binary\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            project.resolve("source.txt").writeText("staged\n")
            project.resolve(".env").writeText("TOKEN=new\n")
            project.resolve("library.so").writeText("changed\n")
            project.resolve("local.properties").writeText("sdk.dir=/opt\n")
            git.add().addFilepattern(".").call()

            val result = writer(project).commit(project.entry(), "message", "Author", "author@example.com")

            assertEquals(listOf("source.txt"), result.committed)
            assertEquals(listOf(".env", "library.so", "local.properties"), result.excluded)
            assertEquals("staged\n", committedContent(project, "source.txt"))
            assertEquals("TOKEN=old\n", committedContent(project, ".env"))
            assertEquals("binary\n", committedContent(project, "library.so"))
            val status = Git.open(project).use { it.status().call() }
            assertEquals(listOf(".env", "library.so"), status.modified.sorted())
            assertEquals(listOf("local.properties"), status.untracked.sorted())
            assertTrue(status.added.isEmpty() && status.changed.isEmpty())
        }
    }

    @Test fun keepsAStagedDeletionOfAProtectedFileOutOfTheCommit() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("source.txt").writeText("original\n")
            project.resolve(".env").writeText("TOKEN=old\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            git.rm().addFilepattern(".env").call()
            project.resolve("source.txt").writeText("edited\n")

            val result = writer(project).commit(project.entry(), "message", "Author", "author@example.com")

            assertEquals(listOf("source.txt"), result.committed)
            assertEquals(listOf(".env"), result.excluded)
            assertEquals("TOKEN=old\n", committedContent(project, ".env"))
            val status = Git.open(project).use { it.status().call() }
            assertTrue(status.removed.isEmpty())
            assertEquals(listOf(".env"), status.missing.sorted())
        }
    }

    @Test fun commitsTheWorkingTreeWhenItDiffersFromTheStagedContent() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("file.txt").writeText("original\n")
            project.resolve("kept.txt").writeText("original\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            project.resolve("file.txt").writeText("staged\n")
            git.add().addFilepattern("file.txt").call()
            project.resolve("file.txt").writeText("working tree\n")
            git.rm().setCached(true).addFilepattern("kept.txt").call()

            val result = writer(project).commit(project.entry(), "message", "Author", "author@example.com")

            assertEquals(listOf("file.txt", "kept.txt"), result.committed)
            assertEquals("working tree\n", committedContent(project, "file.txt"))
            assertEquals("original\n", committedContent(project, "kept.txt"))
            assertTrue(Git.open(project).use { it.status().call().isClean })
        }
    }

    @Test fun refusesAFileStagedOverAHeadDirectoryWithoutWritingAnything() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("conf").apply { mkdir() }.resolve("secret.txt").writeText("secret\n")
            project.resolve("other.txt").writeText("original\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            assertTrue(project.resolve("conf/secret.txt").delete())
            assertTrue(project.resolve("conf").delete())
            git.add().addFilepattern(".").setUpdate(true).call()
            project.resolve("conf").writeText("now a file\n")
            git.add().addFilepattern("conf").call()
            project.resolve("other.txt").writeText("edited\n")

            val written = mutableListOf<String>()
            val error = assertThrows(ProjectAccessException::class.java) {
                writer(project, written).commit(project.entry(), "message", "Author", "author@example.com")
            }

            assertTrue(error.message.orEmpty(), "conf 在 Git 索引中是文件、在 HEAD 中是目录" in error.message.orEmpty())
            assertTrue(written.isEmpty())
            assertEquals("initial", Git.open(project).use { it.log().setMaxCount(1).call().single().shortMessage })
        }
    }

    @Test fun refusesADirectoryStagedOverAHeadFileWithoutWritingAnything() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("module").writeText("original\n")
            project.resolve("other.txt").writeText("original\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            assertTrue(project.resolve("module").delete())
            git.rm().addFilepattern("module").call()
            project.resolve("module").apply { mkdir() }.resolve("child.txt").writeText("child\n")
            git.add().addFilepattern("module/child.txt").call()
            project.resolve("other.txt").writeText("edited\n")

            val written = mutableListOf<String>()
            val error = assertThrows(ProjectAccessException::class.java) {
                writer(project, written).commit(project.entry(), "message", "Author", "author@example.com")
            }

            assertTrue(error.message.orEmpty(), "module 在 Git 索引中是目录、在 HEAD 中是文件" in error.message.orEmpty())
            assertTrue(written.isEmpty())
            assertEquals("initial", Git.open(project).use { it.log().setMaxCount(1).call().single().shortMessage })
        }
    }

    @Test fun refusesAWorkingTreeFileOverAHeadDirectoryWithoutWritingAnything() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("conf").apply { mkdir() }.resolve(".env").writeText("TOKEN=old\n")
            project.resolve("other.txt").writeText("original\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            assertTrue(project.resolve("conf/.env").delete())
            assertTrue(project.resolve("conf").delete())
            git.add().addFilepattern(".").setUpdate(true).call()
            project.resolve("conf").writeText("now a file\n")
            project.resolve("other.txt").writeText("edited\n")

            val head = Git.open(project).use { it.repository.resolve(Constants.HEAD) }
            val written = mutableListOf<String>()
            val error = assertThrows(ProjectAccessException::class.java) {
                writer(project, written).commit(project.entry(), "message", "Author", "author@example.com")
            }

            assertTrue(error.message.orEmpty(), "conf 在工作区中是文件、在 HEAD 中是目录" in error.message.orEmpty())
            assertTrue(written.isEmpty())
            assertEquals(head, Git.open(project).use { it.repository.resolve(Constants.HEAD) })
        }
    }

    @Test fun refusesAWorkingTreeDirectoryOverAHeadFileWithoutWritingAnything() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("module.so").writeText("binary\n")
            project.resolve("other.txt").writeText("original\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()

            assertTrue(project.resolve("module.so").delete())
            git.rm().addFilepattern("module.so").call()
            project.resolve("module.so").apply { mkdir() }.resolve("child.txt").writeText("child\n")
            project.resolve("other.txt").writeText("edited\n")

            val head = Git.open(project).use { it.repository.resolve(Constants.HEAD) }
            val written = mutableListOf<String>()
            val error = assertThrows(ProjectAccessException::class.java) {
                writer(project, written).commit(project.entry(), "message", "Author", "author@example.com")
            }

            assertTrue(error.message.orEmpty(), "module.so 在工作区中是目录、在 HEAD 中是文件" in error.message.orEmpty())
            assertTrue(written.isEmpty())
            assertEquals(head, Git.open(project).use { it.repository.resolve(Constants.HEAD) })
        }
    }

    @Test fun keepsThePartialWriteAndAsksForAReviewWhenAWriteBackFails() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("file.txt").writeText("original\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
            project.resolve("file.txt").writeText("edited\n")

            val written = mutableListOf<String>()
            val error = assertThrows(ProjectGitRepositoryUncertain::class.java) {
                writer(project, written, failOn = "index").commit(project.entry(), "message", "Author", "author@example.com")
            }

            assertTrue(error.message.orEmpty(), "人工核对" in error.message.orEmpty())
            val objects = written.filter { it.startsWith("objects/") }
            assertTrue(objects.isNotEmpty())
            assertTrue(objects.all { File(project, ".git/$it").isFile })
            assertEquals(listOf("index"), written.filter { it == "index" })
            assertTrue(written.none { it.startsWith("refs/") })
        }
    }

    @Test fun refusesToOverwriteMetadataChangedDuringTheCommit() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("file.txt").writeText("original\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
            project.resolve("file.txt").writeText("edited\n")

            val written = mutableListOf<String>()
            val error = assertThrows(ProjectAccessException::class.java) {
                writer(project, written, touchIndexWhileReading = "file.txt")
                    .commit(project.entry(), "message", "Author", "author@example.com")
            }

            assertTrue(error.message.orEmpty(), "外部修改" in error.message.orEmpty())
            assertTrue(written.isEmpty())
        }
    }

    private fun writer(
        project: File,
        written: MutableList<String> = mutableListOf(),
        failOn: String? = null,
        touchIndexWhileReading: String? = null,
    ): ProjectGitWrite = ProjectGitWrite(
        cacheDirectory = temporary.newFolder(),
        list = { directory -> File(directory.id).listFiles()!!.map { it.entry() } },
        open = { entry ->
            if (entry.name == touchIndexWhileReading) project.resolve(".git/index").appendBytes(byteArrayOf(0))
            File(entry.id).inputStream()
        },
        write = { path, bytes ->
            written += path
            if (path == failOn) throw IOException("provider failure")
            File(project, ".git/$path").apply { parentFile?.mkdirs() }.writeBytes(bytes)
        },
        checkCancelled = {},
    )

    private fun committedContent(project: File, path: String): String = Git.open(project).use { git ->
        val repository = git.repository
        val commit = repository.parseCommit(repository.resolve(Constants.HEAD))
        TreeWalk.forPath(repository, path, commit.tree).use { walk ->
            String(repository.open(walk.getObjectId(0)).bytes, Charsets.UTF_8)
        }
    }

    private fun File.entry() = GitStatusEntry(absolutePath, name, isDirectory, if (isFile) length() else null)
}
