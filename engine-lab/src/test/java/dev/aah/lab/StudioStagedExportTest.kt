package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioStagedExportTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun changedPinnedPageCannotTruncateTheChosenDocument() {
        val cache = files.newFolder()
        val target = files.newFile().apply { writeText("previous document 🧪") }
        val plan = StudioConversationExport(
            title = "export", turns = 1, missingReplies = 0, updatedAtMillis = 1L,
            pages = listOf(StudioExportPage("id", "previous digest")),
        ) {
            StudioConversationPage(listOf(StudioConversationTurn("id", "task", "late reply", StudioTaskStatus.COMPLETED, false)), null)
        }
        var opens = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                writeVerifiedConversation(cache, { plan.writeTo(it, StudioExportFormat.TEXT) }) { opens++; target.outputStream() }
            }
        }
        assertEquals("previous document 🧪", target.readText())
        assertEquals(0, opens)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun cancellationAfterRenderingSeveralPagesLeavesExistingDestinationIntact() {
        val cache = files.newFolder()
        val target = files.newFile().apply { writeText("keep") }
        var opened = false
        assertThrows(CancellationException::class.java) {
            runBlocking {
                writeVerifiedConversation(cache, { out ->
                    repeat(5) { out.appendLine("page 🧪".repeat(5000)) }
                    throw CancellationException("source cancelled")
                }) { opened = true; target.outputStream() }
            }
        }
        assertFalse(opened)
        assertEquals("keep", target.readText())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun confirmedContentIsWrittenOnceInExactUtf8AfterRenderingCompletes() = runBlocking {
        val cache = files.newFolder()
        val target = ByteArrayOutputStream()
        val answer = "工程：🧪，notes\\n\n".repeat(25_000)
        var complete = false
        var opens = 0
        writeVerifiedConversation(cache, { it.append(answer); complete = true }) {
            assertTrue("The destination was opened before the snapshot was complete", complete)
            opens++
            target
        }
        assertEquals(1, opens)
        assertArrayEquals(answer.toByteArray(Charsets.UTF_8), target.toByteArray())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun providerWriteFailureIsStillReportedAndPrivateStagingIsClosed() {
        val cache = files.newFolder()
        var closed = false
        assertThrows(IOException::class.java) {
            runBlocking {
                writeVerifiedConversation(cache, { it.append("x".repeat(65_536)) }) {
                    object : OutputStream() {
                        override fun write(b: Int): Unit = throw IOException("provider I/O failure")
                        override fun close() { closed = true }
                    }
                }
            }
        }
        assertTrue(closed)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun cancellationDuringPublicationDoesNotContinueCopyingTheRestOfTheSnapshot() = runBlocking {
        val cache = files.newFolder()
        var copied = 0
        val task = launch {
            val job = coroutineContext
            writeVerifiedConversation(cache, { it.append("x".repeat(500_000)) }) {
                object : OutputStream() {
                    override fun write(b: Int) { error("bulk copy expected") }
                    override fun write(b: ByteArray, off: Int, len: Int) { copied += len; job.cancel() }
                }
            }
        }
        task.join()
        assertTrue(task.isCancelled)
        assertTrue(copied in 1 until 500_000)
        assertTrue(cache.listFiles()!!.isEmpty())
    }
}
