package dev.aah.lab

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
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
            val result = writer(project, written).commitAll(project.entry(), "second commit", "Author", "author@example.com")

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

    @Test fun selectedWorktreeUsesNestedCheckinRulesWithoutChangingRawOrNeighboringStagedContent() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            val directory = project.resolve("docs").apply { mkdir() }
            directory.resolve(".gitattributes").writeText("*.txt text eol=crlf working-tree-encoding=UTF-8\n")
            val selected = directory.resolve("chosen.txt").apply { writeText("old\n") }
            val other = project.resolve("other.txt").apply { writeText("original\n") }
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "t@example.com").setCommitter("Test", "t@example.com").call()
            other.writeText("staged\n")
            git.add().addFilepattern("other.txt").call()
            selected.writeText("first\r\nlast without newline")
            val writer = writer(project)
            val plan = writer.plan(project.entry(), request)
            writer.commit(project.entry(), request, plan.select(plan.choice(mapOf("docs/chosen.txt" to GitCommitSource.WORKTREE))))
            assertEquals("first\nlast without newline", committedContent(project, "docs/chosen.txt"))
            val index = git.repository.readDirCache()
            assertEquals("first\nlast without newline", git.repository.open(index.getEntry("docs/chosen.txt").objectId).bytes.decodeToString())
            assertEquals("first\r\nlast without newline", selected.readText())
            assertEquals("original\n", committedContent(project, "other.txt"))
            assertEquals("staged\n", git.repository.open(index.getEntry("other.txt").objectId).bytes.decodeToString())
        }
    }

    @Test fun forcedTextPreviewIndexAndCommitUseTheSameBlobEvenWhenRawBytesMatchTheOldIndex() {
        for (nul in listOf(0, 70 * 1024)) {
            val project = temporary.newFolder()
            Git.init().setDirectory(project).call().use { git ->
                val file = project.resolve("asset.dat")
                val attributes = project.resolve(".git/info").apply { mkdirs() }.resolve("attributes")
                val body = ByteArray(72 * 1024) { 65 }.apply { this[nul] = 0 }
                val raw = body + "\r\n".toByteArray()
                val normalized = body + '\n'.code.toByte()
                val expected = ObjectInserter.Formatter().use { it.idFor(Constants.OBJ_BLOB, normalized) }
                attributes.writeText("*.dat -text\n")
                file.writeBytes(raw)
                git.add().addFilepattern(".").call()
                git.commit().setMessage("base").setAuthor("Test", "t@example.com").call()
                attributes.writeText("*.dat text eol=lf\n")
                fun status() = ProjectGitStatus(temporary.newFolder(),
                    { directory -> File(directory.id).listFiles()!!.map { it.entry() } }, { File(it.id).inputStream() }, {})
                val patch = status().diff(project.entry(), false, file.name, 0).text
                assertTrue(patch, ".." + expected.name.take(7) in patch)
                assertEquals(" M asset.dat", status().read(project.entry(), false))
                val op = writer(project)
                val plan = op.plan(project.entry(), request)
                op.commit(project.entry(), request, plan.select(plan.choice(mapOf(file.name to GitCommitSource.WORKTREE))))
                val head = git.repository.parseCommit(git.repository.resolve(Constants.HEAD))
                TreeWalk.forPath(git.repository, file.name, head.tree).use { tree ->
                    assertEquals(expected, tree.getObjectId(0))
                    assertArrayEquals(normalized, git.repository.open(tree.getObjectId(0)).bytes)
                }
                assertEquals(expected, git.repository.readDirCache().getEntry(file.name).objectId)
                assertArrayEquals(raw, file.readBytes())
                assertEquals("", status().diff(project.entry(), false, file.name, 0).text)
                assertEquals("", status().read(project.entry(), false))
                val empty = assertThrows(ProjectAccessException::class.java) { op.plan(project.entry(), request) }
                assertTrue(empty.message.orEmpty().contains("没有可提交的改动"))
            }
        }
    }

    @Test fun unsupportedEncodingDisablesOnlyTheWorkingVersionAndPreservesTheStagedUtf8Blob() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            val dir = project.resolve("docs").apply { mkdir() }
            val path = "docs/data.dat"
            val file = project.resolve(path)
            val source = "\u0D15\n"
            val raw = source.toByteArray(Charsets.UTF_16LE)
            file.writeText(source)
            git.add().addFilepattern(path).call()
            val index = project.resolve(".git/index").readBytes()
            dir.resolve(".gitattributes").writeText("*.dat text eol=lf working-tree-encoding=UTF-16LE\n")
            file.writeBytes(raw)
            dir.resolve("new.dat").writeBytes(raw)
            val written = mutableListOf<String>()
            val op = writer(project, written)
            val plan = op.plan(project.entry(), request)
            for (name in listOf(path, "docs/new.dat")) {
                val candidate = plan.files.single { it.path == name }
                assertTrue(candidate.worktreeUnavailable.orEmpty().contains("working-tree-encoding"))
                assertEquals(null, candidate.working)
                assertEquals(name != path, candidate.excluded)
                assertThrows(ToolApprovalDenied::class.java) {
                    plan.select(plan.choice(mapOf(name to GitCommitSource.WORKTREE)))
                }
            }
            assertTrue(written.isEmpty())
            assertArrayEquals(index, project.resolve(".git/index").readBytes())
            op.commit(project.entry(), request, plan.select(plan.choice(mapOf(path to GitCommitSource.STAGED))))
            assertEquals(source, committedContent(project, path))
            assertArrayEquals(source.encodeToByteArray(), git.repository.open(git.repository.readDirCache().getEntry(path).objectId).bytes)
            assertArrayEquals(raw, file.readBytes())
            assertArrayEquals(raw, dir.resolve("new.dat").readBytes())
        }
    }

    @Test fun addingAnEncodingAfterReviewRefusesTheWriteBeforeUpdatingObjects() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve(".gitignore").writeText(".gitattributes\n")
            git.add().addFilepattern(".gitignore").call()
            val head = git.commit().setMessage("base").setAuthor("Test", "t@example.com").call()
            val index = project.resolve(".git/index").readBytes()
            val attrs = project.resolve(".gitattributes").apply { writeText("*.dat text eol=lf\n") }
            val raw = byteArrayOf(0x15, 13, 10, 0)
            val file = project.resolve("new.dat").apply { writeBytes(raw) }
            val written = mutableListOf<String>()
            val op = writer(project, written)
            val plan = op.plan(project.entry(), request)
            val approval = plan.select(plan.choice(mapOf(file.name to GitCommitSource.WORKTREE)))
            attrs.writeText("*.dat text eol=lf working-tree-encoding=UTF-16LE\n")
            assertThrows(ProjectAccessException::class.java) { op.commit(project.entry(), request, approval) }
            assertTrue(written.isEmpty())
            assertEquals(head.id, git.repository.resolve(Constants.HEAD))
            assertArrayEquals(index, project.resolve(".git/index").readBytes())
            assertArrayEquals(raw, file.readBytes())
            val error = assertThrows(ProjectAccessException::class.java) { op.plan(project.entry(), request) }
            assertTrue(error.message.orEmpty().contains("working-tree-encoding"))
        }
    }

    @Test fun autoCheckinPreservesBinaryContentBeyondTheInitialProbe() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            git.repository.config.apply { setString("core", null, "autocrlf", "input"); save() }
            val bytes = ("a".repeat(70000) + "\r\n\u0000tail\r\n").encodeToByteArray()
            project.resolve("asset.dat").writeBytes(bytes)
            writer(project).commitAll(project.entry(), "asset", "Test", "t@example.com")
            val entry = git.repository.readDirCache().getEntry("asset.dat")
            assertArrayEquals(bytes, git.repository.open(entry.objectId).bytes)
            assertArrayEquals(bytes, project.resolve("asset.dat").readBytes())
        }
    }

    @Test fun autoBinaryHeaderOnlyLineEndingChangeIsSelectableAndASecondPlanIsClean() {
        for (header in listOf(400, 10_000, 125_000)) {
            val project = temporary.newFolder()
            Git.init().setDirectory(project).call().use { git ->
                val image = project.resolve("poster.ppm")
                fun ppm(eol: String) = ("P6" + eol + "# " + "x".repeat(header) + eol + "2 1\n255\n").encodeToByteArray() +
                    byteArrayOf(0, 50, 90, 100, 10, 40)
                project.resolve(".gitattributes").writeText("*.ppm text=auto\n")
                val other = project.resolve("notes.txt").apply { writeText("initial\n") }
                image.writeBytes(ppm("\n"))
                git.add().addFilepattern(".").call()
                git.commit().setMessage("initial").setAuthor("Test", "t@example.com").setCommitter("Test", "t@example.com").call()
                other.writeText("separately staged\n")
                git.add().addFilepattern("notes.txt").call()
                image.writeBytes(ppm("\r\n"))
                val op = writer(project)
                val plan = op.plan(project.entry(), request)
                val selected = plan.files.single { it.path == "poster.ppm" }
                assertEquals(GitCommitChange.MODIFY, selected.working)
                op.commit(project.entry(), request, plan.select(plan.choice(mapOf(image.name to GitCommitSource.WORKTREE))))
                val index = git.repository.readDirCache()
                val head = git.repository.parseCommit(git.repository.resolve(Constants.HEAD))
                TreeWalk.forPath(git.repository, image.name, head.tree).use { tree ->
                    assertEquals(tree.getObjectId(0), index.getEntry(image.name).objectId)
                    assertArrayEquals(ppm("\r\n"), git.repository.open(tree.getObjectId(0)).bytes)
                }
                assertArrayEquals(ppm("\r\n"), image.readBytes())
                assertEquals("initial\n", committedContent(project, other.name))
                assertEquals("separately staged\n", git.repository.open(index.getEntry(other.name).objectId).bytes.decodeToString())
                assertEquals(listOf("notes.txt"), op.plan(project.entry(), request).files.map { it.path })
            }
        }
    }

    @Test fun anUnavailableWorkingCopyDoesNotPreventCommittingOtherStagedContent() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            val selected = project.resolve("notes.txt").apply { writeText("old\n") }
            val filtered = project.resolve("design.card").apply { writeText("original\n") }
            git.add().addFilepattern(".").call()
            git.commit().setMessage("base").setAuthor("Test", "t@example.com").setCommitter("Test", "t@example.com").call()
            filtered.writeText("staged version\n")
            selected.writeText("new\n")
            git.add().addFilepattern(".").call()
            filtered.writeText("working version\n")
            project.resolve(".gitattributes").writeText("*.card filter=diagram\n")
            git.repository.config.apply { setString("filter", "diagram", "clean", "cat"); save() }
            val big = project.resolve("large.ppm").apply { java.io.RandomAccessFile(this, "rw").use { it.setLength(16L * 1024 * 1024 + 1) } }
            val op = writer(project)
            val plan = op.plan(project.entry(), request)
            val tooBig = plan.files.single { it.path == big.name }
            assertTrue(tooBig.excluded)
            assertTrue(tooBig.worktreeUnavailable.orEmpty().contains("16 MiB"))
            val external = plan.files.single { it.path == filtered.name }
            assertEquals(GitCommitChange.MODIFY, external.staged)
            assertEquals(null, external.working)
            assertFalse(external.excluded)
            assertTrue(external.worktreeUnavailable.orEmpty().contains("过滤器"))
            assertThrows(ToolApprovalDenied::class.java) {
                plan.select(plan.choice(mapOf(filtered.name to GitCommitSource.WORKTREE)))
            }
            op.commit(project.entry(), request, plan.select(plan.choice(mapOf(selected.name to GitCommitSource.STAGED))))
            assertEquals("new\n", committedContent(project, selected.name))
            assertEquals("original\n", committedContent(project, filtered.name))
            assertEquals("working version\n", filtered.readText())
            val id = git.repository.readDirCache().getEntry(filtered.name).objectId
            assertEquals("staged version\n", git.repository.open(id).bytes.decodeToString())
        }
    }

    @Test fun changingIgnoredWorktreeAttributesInvalidatesTheReviewedConversion() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve(".gitignore").writeText(".gitattributes\n")
            git.add().addFilepattern(".gitignore").call()
            git.commit().setMessage("initial").setAuthor("Test", "t@example.com").setCommitter("Test", "t@example.com").call()
            val attrs = project.resolve(".gitattributes").apply { writeText("*.txt text\n") }
            project.resolve("new.txt").writeText("chosen\r\n")
            val written = mutableListOf<String>()
            val writer = writer(project, written)
            val plan = writer.plan(project.entry(), request)
            val approval = plan.select(plan.choice(mapOf("new.txt" to GitCommitSource.WORKTREE)))
            attrs.writeText("*.txt -text\n")
            assertThrows(ProjectAccessException::class.java) { writer.commit(project.entry(), request, approval) }
            assertTrue(written.isEmpty())
        }
    }

    @Test fun createsTheFirstCommitOnAnUnbornBranch() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use {
            project.resolve("first.txt").writeText("content\n")
            val written = mutableListOf<String>()
            val result = writer(project, written).commitAll(project.entry(), "first commit", "Author", "author@example.com")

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
                    git.commitAll(project.entry(), "message", name, email)
                }
                assertTrue(error.message.orEmpty(), "author" in error.message.orEmpty())
            }
            assertThrows(IllegalArgumentException::class.java) { git.commitAll(project.entry(), "  ", "Author", "author@example.com") }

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
                writer(project, written).commitAll(project.entry(), "message", "Author", "author@example.com")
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

            val result = writer(project).commitAll(project.entry(), "message", "Author", "author@example.com")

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

            val result = writer(project).commitAll(project.entry(), "staged only", "Author", "author@example.com")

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

            val result = writer(project).commitAll(project.entry(), "message", "Author", "author@example.com")

            assertEquals(listOf("source.txt"), result.committed)
            assertEquals(listOf(".env", "library.so", "local.properties"), result.excluded)
            assertEquals("staged\n", committedContent(project, "source.txt"))
            assertEquals("TOKEN=old\n", committedContent(project, ".env"))
            assertEquals("binary\n", committedContent(project, "library.so"))
            val status = Git.open(project).use { it.status().call() }
            assertEquals(listOf(".env", "library.so"), status.changed.sorted())
            assertEquals(listOf("local.properties"), status.added.sorted())
            assertTrue(status.modified.isEmpty() && status.untracked.isEmpty())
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

            val result = writer(project).commitAll(project.entry(), "message", "Author", "author@example.com")

            assertEquals(listOf("source.txt"), result.committed)
            assertEquals(listOf(".env"), result.excluded)
            assertEquals("TOKEN=old\n", committedContent(project, ".env"))
            val status = Git.open(project).use { it.status().call() }
            assertTrue(status.missing.isEmpty())
            assertEquals(listOf(".env"), status.removed.sorted())
        }
    }

    @Test fun choosingTheWorkingTreeLeavesAnUnselectedStagedDeletionIntact() {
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

            val writer = writer(project)
            val plan = writer.plan(project.entry(), request)
            val choice = plan.choice(mapOf("file.txt" to GitCommitSource.WORKTREE))
            val result = writer.commit(project.entry(), request, plan.select(choice))

            assertEquals(listOf("file.txt"), result.committed)
            assertEquals(listOf("kept.txt"), result.unselected)
            assertEquals("working tree\n", committedContent(project, "file.txt"))
            assertEquals("original\n", committedContent(project, "kept.txt"))
            assertTrue("kept.txt" in Git.open(project).use { it.status().call().removed })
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
                writer(project, written).commitAll(project.entry(), "message", "Author", "author@example.com")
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
                writer(project, written).commitAll(project.entry(), "message", "Author", "author@example.com")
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
                writer(project, written).commitAll(project.entry(), "message", "Author", "author@example.com")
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
                writer(project, written).commitAll(project.entry(), "message", "Author", "author@example.com")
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
                writer(project, written, failOn = "index").commitAll(project.entry(), "message", "Author", "author@example.com")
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
                    .commitAll(project.entry(), "message", "Author", "author@example.com")
            }

            assertTrue(error.message.orEmpty(), "外部修改" in error.message.orEmpty())
            assertTrue(written.isEmpty())
        }
    }

    @Test fun stagedOnlySelectionCommitsReviewedBlobAndKeepsRawIndexAndLaterEdits() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            val source = project.resolve("source.txt")
            source.writeText("base\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("base").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
            source.writeText("staged\n")
            project.resolve("other.txt").writeText("pending\n")
            project.resolve(".env").writeText("private\n")
            git.add().addFilepattern(".").call()
            source.writeText("later\n")
            project.resolve("new.txt").writeText("untracked\n")
            val index = project.resolve(".git/index").readBytes()
            val writes = mutableListOf<String>()
            val writer = writer(project, writes)
            val plan = writer.plan(project.entry(), request)
            assertTrue(writes.isEmpty())
            val sourceRow = plan.files.single { it.path == "source.txt" }
            assertEquals(GitCommitChange.MODIFY, sourceRow.staged)
            assertEquals(GitCommitChange.MODIFY, sourceRow.working)
            assertEquals(GitCommitSource.STAGED, sourceRow.preferred)
            assertTrue(plan.files.single { it.path == "new.txt" }.untracked)
            assertTrue(plan.files.single { it.path == ".env" }.excluded)
            val selected = plan.select(plan.choice(mapOf("source.txt" to GitCommitSource.STAGED)))
            val result = writer.commit(project.entry(), request, selected)
            assertEquals(listOf("source.txt"), result.committed)
            assertEquals(listOf("new.txt", "other.txt"), result.unselected)
            assertEquals(listOf(".env"), result.excluded)
            assertFalse("index" in writes)
            assertArrayEquals(index, project.resolve(".git/index").readBytes())
            assertEquals("staged\n", committedContent(project, "source.txt"))
            assertEquals("later\n", source.readText())
            val status = Git.open(project).use { it.status().call() }
            assertEquals(setOf(".env", "other.txt"), status.added)
            assertEquals(setOf("source.txt"), status.modified)
            assertEquals(setOf("new.txt"), status.untracked)
            assertThrows(ToolApprovalDenied::class.java) { writer.commit(project.entry(), request, selected) }
        }
    }

    @Test fun selectedWorkingChangePreservesUnselectedAndProtectedStagedBlobs() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            val files = listOf("source.txt", "other.txt", ".env")
            files.forEach { project.resolve(it).writeText("base\n") }
            git.add().addFilepattern(".").call()
            git.commit().setMessage("base").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
            files.forEach { project.resolve(it).writeText("staged\n") }
            git.add().addFilepattern(".").call()
            files.forEach { project.resolve(it).writeText("later\n") }
            val writer = writer(project)
            val plan = writer.plan(project.entry(), request)
            val selected = plan.select(plan.choice(mapOf("source.txt" to GitCommitSource.WORKTREE)))
            writer.commit(project.entry(), request, selected)
            assertEquals("later\n", committedContent(project, "source.txt"))
            Git.open(project).use { fresh ->
                val index = fresh.repository.readDirCache()
                for (path in listOf("other.txt", ".env")) {
                    assertEquals("base\n", committedContent(project, path))
                    assertEquals("staged\n", fresh.repository.open(index.getEntry(path).objectId).bytes.toString(Charsets.UTF_8))
                    assertEquals("later\n", project.resolve(path).readText())
                }
            }
        }
    }

    @Test fun changingRepoBranchIndexOrContentsRequiresANewReviewWithoutWriting() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            val source = project.resolve("source.txt")
            source.writeText("base\n")
            git.add().addFilepattern(".").call()
            val head = git.commit().setMessage("base").setAuthor("Test", "test@example.com")
                .setCommitter("Test", "test@example.com").call()
            source.writeText("next\n")
            val extra = project.resolve("other.txt").apply { writeText("other\n") }
            val writes = mutableListOf<String>()
            val writer = writer(project, writes)
            fun approve(): GitCommitApproval {
                val plan = writer.plan(project.entry(), request)
                return plan.select(plan.choice(mapOf("source.txt" to GitCommitSource.WORKTREE)))
            }
            fun reject(operation: ProjectGitWrite = writer, change: () -> Unit) {
                val approved = approve()
                change()
                val error = assertThrows(ProjectAccessException::class.java) {
                    operation.commit(project.entry(), request, approved)
                }
                assertTrue(error.message.orEmpty(), "重新确认" in error.message.orEmpty())
                assertTrue(writes.isEmpty())
            }
            reject(writer(project, writes, repositoryKey = "another-provider")) {}
            reject { source.writeText("also\n") }
            reject { extra.writeText("again\n") }
            reject { git.add().addFilepattern("other.txt").call() }
            reject { project.resolve(".git/HEAD").writeText("${head.name}\n") }
            reject { project.resolve(".git/config").appendText("\n[remote \"origin\"]\n\turl = https://example.invalid/other\n") }
            val approved = approve()
            assertThrows(ToolApprovalDenied::class.java) {
                writer.commit(project.entry(), GitCommitRequest("different", "Author", "author@example.com"), approved)
            }
            assertTrue(writes.isEmpty())
            writer.commit(project.entry(), request, approve())
            assertEquals("also\n", committedContent(project, "source.txt"))
        }
    }

    @Test fun changeDuringObjectWritesCannotOverwriteAnExternalHead() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use {
            project.resolve("first.txt").writeText("contents")
            val written = mutableListOf<String>()
            val writer = writer(project, written, afterWrite = { path ->
                if (path.startsWith("objects/")) project.resolve(".git/HEAD").writeText("ref: refs/heads/external\n")
            })
            assertThrows(ProjectGitRepositoryUncertain::class.java) {
                writer.commitAll(project.entry(), "message", "Author", "author@example.com")
            }
            assertTrue(written.isNotEmpty() && written.all { it.startsWith("objects/") })
            assertEquals("ref: refs/heads/external\n", project.resolve(".git/HEAD").readText())
        }
    }

    @Test fun changedSelectedBytesDuringWriteBackNeverAdvanceTheBranch() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use {
            val source = project.resolve("first.txt").apply { writeText("reviewed") }
            val written = mutableListOf<String>()
            val writer = writer(project, written, afterWrite = { path ->
                if (path.startsWith("objects/")) source.writeText("external")
            })
            assertThrows(ProjectGitRepositoryUncertain::class.java) {
                writer.commitAll(project.entry(), "message", "Author", "author@example.com")
            }
            assertTrue(written.any { it.startsWith("objects/") })
            assertFalse(written.any { it == "HEAD" || it.startsWith("refs/") })
            assertEquals("external", source.readText())
        }
    }

    private val request = GitCommitRequest("message", "Author", "author@example.com")

    private fun ProjectGitWrite.commitAll(
        root: GitStatusEntry, message: String, authorName: String, authorEmail: String,
    ): ProjectGitCommitResult {
        val args = GitCommitRequest(message, authorName, authorEmail)
        val plan = plan(root, args)
        val selection = plan.files.filterNot { it.excluded }.associate { it.path to it.preferred }
        return commit(root, args, plan.select(plan.choice(selection)))
    }

    private fun writer(
        project: File,
        written: MutableList<String> = mutableListOf(),
        failOn: String? = null,
        touchIndexWhileReading: String? = null,
        repositoryKey: String = "",
        afterWrite: (String) -> Unit = {},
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
            afterWrite(path)
        },
        repositoryKey = repositoryKey,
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
