package dev.aah.lab

import org.eclipse.jgit.api.Git
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import kotlin.random.Random

class ProjectGitSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun preservesProviderLengthChecksAndClosesARejectedPackSnapshot() {
        val root = packedProject()
        val cache = temporary.newFolder()
        var closed = false
        val reader = reader(cache, open = { file ->
            if (file.extension == "pack") object : ByteArrayInputStream(file.readBytes().copyOf(7)) {
                override fun close() { closed = true; super.close() }
            } else file.inputStream()
        })
        val error = assertThrows(ProjectAccessException::class.java) { reader.log(root.entry(), 1, 0) }

        assertTrue(error.message.orEmpty(), "文件发生变化" in error.message.orEmpty() && ".pack" in error.message.orEmpty())
        assertTrue(closed)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test fun cancellationDuringCopyClosesTheProviderAndRemovesTheSnapshot() {
        val root = packedProject()
        val cache = temporary.newFolder()
        var copiedFirstChunk = false
        var closed = false
        val reader = reader(cache, open = { file ->
            if (file.extension == "pack") object : FilterInputStream(file.inputStream()) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    super.read(bytes, offset, length).also { if (it > 0) copiedFirstChunk = true }
                override fun close() { closed = true; super.close() }
            } else file.inputStream()
        }, checkCancelled = { if (copiedFirstChunk) throw CancellationException("fixture cancelled") })

        assertThrows(CancellationException::class.java) { reader.log(root.entry(), 1, 0) }
        assertTrue(copiedFirstChunk)
        assertTrue(closed)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    private fun packedProject(): File = temporary.newFolder().also { root ->
        Git.init().setDirectory(root).call().use { git ->
            root.resolve("asset.dat").writeBytes(Random(107).nextBytes(128 * 1024))
            git.add().addFilepattern(".").call()
            commit(git, "fixture")
            git.gc().call()
        }
        assertTrue(root.resolve(".git/objects/pack").listFiles().orEmpty().any { it.extension == "pack" })
    }

    private fun commit(git: Git, message: String) = git.commit().setMessage(message).setSign(false)
        .setAuthor("Fixture", "fixture@example.invalid").setCommitter("Fixture", "fixture@example.invalid").call()

    private fun File.entry() = GitStatusEntry(absolutePath, name, isDirectory, if (isFile) length() else null)

    private fun reader(
        cache: File,
        open: (File) -> InputStream = { it.inputStream() },
        checkCancelled: () -> Unit = {},
    ) = ProjectGitStatus(cache, { File(it.id).listFiles()!!.map { file -> file.entry() } }, { open(File(it.id)) }, checkCancelled)
}
