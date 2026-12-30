package dev.aah.lab

import java.io.InputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectedDocumentStreamTest {
    @Test fun distantPagePastKnownPipeHintDoesNotOpenOrDrainTheBody() {
        val source = AssetSource(64L * 1024 * 1024)
        val document = source.selected()
        for (page in listOf(5463, Int.MAX_VALUE)) {
            val error = assertThrows(DocumentReadException::class.java) { document.readDocument(page) }
            assertTrue(error.message.orEmpty().contains("无法快速验证"))
            assertTrue(error.message.orEmpty().contains("-1"))
        }
        assertFalse(document.hasReadContent)
        assertTrue(source.reports.isEmpty())
        assertEquals(0, source.streams)
        assertEquals(0L, source.read)
        assertEquals(2, source.closed)
    }

    @Test fun nearbyAppendedPipePageIsReadExactlyOnceWithItsSplitUnicodeCharacter() {
        val oldEnd = 16L * PAGE
        // First byte of the four-byte character is on page 16; its last byte belongs to 17.
        val tail = "🌊" + "a".repeat(120)
        val source = AssetSource(oldEnd + 123, hint = oldEnd, suffix = tail.toByteArray())
        val document = source.selected()
        assertEquals("Page 17 of 17\n$tail", document.readDocument(17))
        assertEquals(listOf("读取第 17 页 · Page 17 of 17"), source.reports)
        assertEquals(1, source.streams)
        assertEquals(source.size, source.read)
        assertEquals(source.opens, source.closed)
    }

    @Test fun largeSeekableAppendStillUsesOffsetsAndKeepsTheExactNewPage() {
        val oldEnd = 64L * 1024 * 1024
        val tail = "新🌊"
        val source = AssetSource(5462L * PAGE + tail.toByteArray().size, hint = oldEnd,
            seekable = { true }, suffix = tail.toByteArray())
        assertEquals("Page 5463 of 5463\n$tail", source.selected().readDocument(5463))
        assertTrue("body read=${source.read}", source.read < 32 * 1024)
        assertTrue(source.skipped >= oldEnd)
        assertEquals(source.opens, source.closed)
    }

    @Test fun missingNearbyPageUsesObservedEofButUnknownOrWithinHintPagesHaveNoProbeCap() {
        val small = AssetSource(3)
        val missing = assertThrows(DocumentReadException::class.java) { small.selected().readDocument(2) }
        assertEquals("文件没有第 2 页", missing.message)
        assertEquals(3L, small.read)
        assertEquals(1, small.streams)
        for (length in listOf(null, 31L * PAGE + 2)) {
            val source = AssetSource(31L * PAGE + 2, hint = length, suffix = "ok".toByteArray())
            assertEquals("Page 32 of 32\nok", source.selected().readDocument(32))
            assertEquals(1, source.streams)
            assertEquals(source.size, source.read)
            assertEquals(source.opens, source.closed)
        }
    }

    @Test fun explicitTailReadsAGrowingForwardOnlySourceOnce() {
        val source = AssetSource(31L * PAGE + 3, hint = PAGE.toLong(), suffix = "end".toByteArray())
        val tail = source.selected().readDocument(-1)
        assertEquals("Tail (pages 31–32)\n" + "x".repeat(PAGE - 3) + "end", tail)
        assertEquals(source.size, source.read)
        assertEquals(1, source.streams)
        assertEquals(source.opens, source.closed)
    }

    @Test fun speculativePipeBudgetStopsAtThePageBoundaryEvenWhenTheDistantPageExists() {
        val size = 24L * PAGE
        val allowed = AssetSource(size, hint = 0)
        val deferred = AssetSource(size, hint = 0)
        assertEquals("Page 21\n" + "x".repeat(PAGE), allowed.selected().readDocument(21))
        assertTrue(allowed.read <= 256 * 1024)
        val error = assertThrows(DocumentReadException::class.java) { deferred.selected().readDocument(22) }
        assertTrue(error.message.orEmpty().contains("无法快速验证"))
        assertEquals(0L, deferred.read)
        assertEquals(deferred.opens, deferred.closed)
    }

    @Test fun aStalledRegularFileSkipCanRecoverAShortOffsetButCannotReplayADistantPrefix() {
        val nearby = AssetSource(2L * PAGE + 1, seekable = { true }, stalledSkip = true)
        assertEquals("Page 2 of 3\n" + "x".repeat(PAGE), nearby.selected().readDocument(2))
        val far = AssetSource(64L * 1024 * 1024, seekable = { true }, stalledSkip = true)
        val error = assertThrows(DocumentReadException::class.java) { far.selected().readDocument(5463) }
        assertTrue(error.message.orEmpty().contains("无法定位"))
        assertTrue(far.read <= 1L)
        assertEquals(far.opens, far.closed)
    }

    @Test fun aProviderSwitchingToAPipeDoesNotTurnACheapProbeIntoATransfer() {
        val source = AssetSource(64L * 1024 * 1024, seekable = { open -> open == 1 })
        val error = assertThrows(DocumentReadException::class.java) { source.selected().readDocument(5463) }
        assertTrue(error.message.orEmpty().contains("读取方式已变化"))
        assertEquals(0L, source.read)
        assertEquals(source.opens, source.closed)
    }

    @Test fun forwardOnlyPositioningStillChecksTheHeaderAndCancellationAndClosesTheBody() {
        val binary = AssetSource(12L * PAGE, prefix = "%PDF-1.7".toByteArray())
        val invalid = assertThrows(DocumentReadException::class.java) { binary.selected().readDocument(12) }
        assertTrue(invalid.message.orEmpty().contains("UTF-8"))
        assertTrue(binary.read < PAGE)
        assertEquals(binary.opens, binary.closed)

        val interrupted = AssetSource(12L * PAGE, onRead = { if (it >= 2 * PAGE) Thread.currentThread().interrupt() })
        try {
            assertThrows(CancellationException::class.java) { interrupted.selected().readDocument(12) }
        } finally {
            Thread.interrupted()
        }
        assertTrue(interrupted.read < interrupted.size)
        assertEquals(interrupted.opens, interrupted.closed)
    }

    // Only the SAF descriptor boundary is synthetic. SelectedDocument, ContentDocument's
    // stream positioning, and the UTF-8 window decoder are the production path.
    private class AssetSource(
        val size: Long,
        private val hint: Long? = size,
        private val seekable: (Int) -> Boolean = { false },
        private val stalledSkip: Boolean = false,
        private val prefix: ByteArray = byteArrayOf(),
        private val suffix: ByteArray = byteArrayOf(),
        private val onRead: (Long) -> Unit = {},
    ) {
        var opens = 0
        var closed = 0
        var streams = 0
        var read = 0L
        var skipped = 0L
        val reports = mutableListOf<String>()
        fun selected() = SelectedDocument(::open, reports::add)

        private fun open(): DocumentAsset {
            val index = ++opens
            val canSeek = seekable(index)
            return object : DocumentAsset {
                override val layout = DocumentLayout(if (index == 1) hint else size, canSeek)
                private var isClosed = false
                override fun close() { check(!isClosed); isClosed = true; closed++ }

                override fun openStream(): InputStream {
                    streams++
                    val descriptor = this
                    return object : InputStream() {
                        var pos = 0L
                        override fun read(): Int {
                            val one = ByteArray(1)
                            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
                        }
                        override fun read(dst: ByteArray, off: Int, len: Int): Int {
                            if (pos >= size) return -1
                            val n = minOf(len.toLong(), size - pos).toInt()
                            dst.fill('x'.code.toByte(), off, off + n)
                            fun overlay(bytes: ByteArray, at: Long) {
                                val lo = maxOf(pos, at)
                                val hi = minOf(pos + n, at + bytes.size)
                                if (lo < hi) bytes.copyInto(dst, off + (lo - pos).toInt(),
                                    (lo - at).toInt(), (hi - at).toInt())
                            }
                            overlay(prefix, 0)
                            overlay(suffix, size - suffix.size)
                            pos += n
                            read += n
                            onRead(read)
                            return n
                        }
                        override fun skip(n: Long): Long {
                            check(canSeek) { "must not attempt seek on a pipe" }
                            if (stalledSkip) return 0
                            return minOf(n, size - pos).also { pos += it; skipped += it }
                        }
                        override fun close() { descriptor.close() }
                    }
                }
            }
        }
    }

    private companion object { const val PAGE = 12 * 1024 }
}
