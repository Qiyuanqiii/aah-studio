package dev.aah.lab

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentTextReaderTest {
    @Test fun pageBoundariesPreserveBothBmpAndSupplementaryCharacters() {
        for (character in listOf("文", "🌊")) {
            for (bytesOnFirstPage in 1 until character.toByteArray().size) {
                val first = "a".repeat(PAGE_BYTES - bytesOnFirstPage - 3)
                val bytes = ("\uFEFF" + first + character).toByteArray()
                val reader = reader(bytes, maxRead = 3)
                assertEquals("Page 1 of 2\n$first", reader.readPage(1))
                assertEquals("Page 2 of 2\n$character", reader.readPage(2))
                assertTrue(reader.readPage(1).length < 16 * 1024)
            }
        }
        val text = "首\uFEFF尾\r\n"
        assertEquals("Page 1 of 1\n$text", reader(("\uFEFF" + text).toByteArray()).readPage(1))
    }

    @Test fun unknownSizeAndEmptySourcesHaveStableEofBehavior() {
        val document = reader(ByteArray(PAGE_BYTES + 1) { 'x'.code.toByte() }, knownSize = false)
        assertEquals("Page 1", document.readPage(1).substringBefore('\n'))
        assertEquals("Page 2 of 2\nx", document.readPage(2))
        assertThrows(DocumentReadException::class.java) { document.readPage(3) }
        assertThrows(DocumentReadException::class.java) { document.readPage(0) }
        assertThrows(DocumentReadException::class.java) { document.readPage(-2) }

        val empty = reader(byteArrayOf(), knownSize = false)
        assertEquals("Page 1 of 1\n", empty.readPage(1))
        assertEquals("Tail (page 1)\n", empty.readPage(-1))
        assertEquals("Matches: 0", empty.findText("文"))
    }

    @Test fun knownTailSeeksWhileUnknownTailMakesOnePassAndKeepsTheSameUnicodeSuffix() {
        val text = "a".repeat(PAGE_BYTES) + "🌊" + "文".repeat(23) +
            "s".repeat(PAGE_BYTES - 23 * 3 - 5) + "末"
        val bytes = text.toByteArray()
        val knownOpens = mutableListOf<Long>()
        val streamOpens = mutableListOf<Long>()
        val known = reader(bytes, opens = knownOpens).readPage(-1)
        val unknown = reader(bytes, knownSize = false, maxRead = 1023, opens = streamOpens).readPage(-1)
        assertEquals(known, unknown)
        assertEquals(listOf(0L, bytes.size.toLong() - PAGE_BYTES - 3), knownOpens)
        assertEquals(listOf(0L), streamOpens)
        assertTrue(known.startsWith("Tail (pages 2–3)\n🌊文"))
        assertTrue(known.endsWith("末"))
        assertTrue(known.length < 16 * 1024)
    }

    @Test fun tailRechecksLengthWhenTheSelectedFileChangesBeforeOpening() {
        for ((old, fresh) in listOf(
            "" to "刚写好的测试结果",
            "a".repeat(PAGE_BYTES) to ("a".repeat(PAGE_BYTES) + "测试通过🌊"),
            "old".repeat(PAGE_BYTES) to "轮转后的日志",
            "old".repeat(PAGE_BYTES) to "",
        )) {
            val now = fresh.toByteArray()
            var hintQueries = 0
            val actual = DocumentTextReader(openAt = { start ->
                val offset = minOf(start, now.size.toLong()).toInt()
                ByteArrayInputStream(now, offset, now.size - offset)
            }, layout = { DocumentLayout(if (hintQueries++ == 0) old.toByteArray().size.toLong() else now.size.toLong()) })
            assertEquals(reader(now, knownSize = false).readPage(-1), actual.readPage(-1))
            assertEquals(2, hintQueries)
        }
    }

    @Test fun staleCachedOrMissingSecondLengthFallsBackToOneStream() {
        val fresh = ("原有行".repeat(6000) + "末尾🙂").toByteArray()
        val expected = reader(fresh, knownSize = false).readPage(-1)
        for (nextHint in listOf(7L, null)) {
            val opens = mutableListOf<Long>()
            var queries = 0
            val stale = DocumentTextReader(openAt = { start ->
                opens.add(start)
                val pos = minOf(start, fresh.size.toLong()).toInt()
                ByteArrayInputStream(fresh, pos, fresh.size - pos)
            }, layout = { DocumentLayout(if (++queries == 1) 7L else nextHint) })
            assertEquals(expected, stale.readPage(-1))
            assertEquals(2, queries)
            assertEquals(listOf(0L, 0L), opens)
        }
    }

    @Test fun tailReportsChangingFileInsteadOfReturningAnIncompleteReceiptOrRetryingForever() {
        var lengthQueries = 0
        val reader = DocumentTextReader(openAt = { ByteArrayInputStream("still growing".toByteArray()) },
            layout = { DocumentLayout((++lengthQueries).toLong()) })
        val failure = assertThrows(DocumentReadException::class.java) { reader.readPage(-1) }
        assertTrue(failure.message.orEmpty().contains("重新读取"))
        assertEquals(2, lengthQueries)
    }

    @Test fun findsLiteralCaseSensitiveAndOverlappingOccurrencesAcrossPageBoundaries() {
        val query = "海🌊.[A]"
        val text = "a".repeat(PAGE_BYTES - 4) + query + "\n后文 " + query.lowercase()
        val document = reader(text.toByteArray(), knownSize = false, maxRead = 2)
        val result = document.findText(query)
        assertTrue(result.startsWith("Matches: 1\nPages 1–2: "))
        assertTrue(result.contains("$query\\n后文"))
        assertEquals("Matches: 0", document.findText("海🌊.[B]"))
        assertEquals("Matches: 2", reader("ababa".toByteArray()).findText("aba").substringBefore('\n'))
        assertThrows(DocumentReadException::class.java) { document.findText("") }
        assertThrows(DocumentReadException::class.java) { document.findText("\uD800") }
    }

    @Test fun searchExcerptsDistinguishLiteralEscapesFromControlCharacters() {
        // Give both ERROR hits the same surrounding context. Only the second starts a line.
        val gap = " ".repeat(80)
        val text = listOf("alice\nbob\\nERROR", "alice\\nbob\nERROR", "TAB\t\\t CRLF\r\n\\r\\n FF\u000C\\f")
            .joinToString(gap, prefix = gap)
        val document = reader(text.toByteArray())
        fun excerpts(query: String) = document.findText(query).lines().drop(1)
            .map { it.removePrefix("Page 1: ").trim(' ') }

        val sameLine = """alice\nbob\\nERROR"""
        val newLine = """alice\\nbob\nERROR"""
        assertEquals(listOf(sameLine, newLine), excerpts("ERROR"))
        assertEquals(listOf(sameLine), excerpts("\\nERROR"))
        assertEquals(listOf(newLine), excerpts("\nERROR"))
        assertEquals(listOf("""TAB\t\\t CRLF\r\n\\r\\n FF\f\\f"""), excerpts("TAB"))
        assertEquals("Page 1 of 1\n$text", document.readPage(1))
    }

    @Test fun reportsCappedMatchesWithoutClaimingATotalAndBoundsTheOutput() {
        val query = "🙂".repeat(128)
        val result = reader((query.repeat(20) + "end").toByteArray()).findText(query)
        assertEquals("Matches: at least 8 (first 8 shown)", result.substringBefore('\n'))
        assertEquals(9, result.lines().size)
        assertTrue(result.length < 16 * 1024)
    }

    @Test fun rejectsBinaryHeadersOnRandomReadsAndInvalidUtf8InTheReadRegion() {
        for (header in listOf("\uFEFF%PDF-1.7".toByteArray(), byteArrayOf('x'.code.toByte(), 0),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()))) {
            val document = reader(header + ByteArray(PAGE_BYTES * 3) { 'a'.code.toByte() })
            for (page in listOf(1, 3, -1)) {
                val error = assertThrows(DocumentReadException::class.java) { document.readPage(page) }
                assertTrue(error.message.orEmpty().contains("UTF-8"))
            }
        }
        val truncated = reader(ByteArray(PAGE_BYTES * 2) { 'x'.code.toByte() } + byteArrayOf(0xE4.toByte()))
        assertThrows(DocumentReadException::class.java) { truncated.readPage(-1) }
        assertThrows(DocumentReadException::class.java) { truncated.findText("does not exist") }
        val binaryAfterMatches = reader(("x".repeat(100) + "\u0000").toByteArray())
        assertThrows(DocumentReadException::class.java) { binaryAfterMatches.findText("x") }
    }

    @Test fun canSeekAndSearchA32MiBSourceWithoutLoadingTheWholeDocument() {
        val size = 32L * 1024 * 1024
        val matchStart = 1734L * PAGE_BYTES + 117
        val query = "大量🌊文档"
        val bytes = query.toByteArray()
        val opens = mutableListOf<Long>()
        var bytesRead = 0L
        val document = DocumentTextReader(openAt = { start ->
            opens.add(start)
            object : InputStream() {
                private var position = start

                override fun read(): Int = error("This source supports buffered reads")

                override fun read(target: ByteArray, offset: Int, length: Int): Int {
                    if (position >= size) return -1
                    val amount = minOf(length.toLong(), size - position).toInt()
                    target.fill('x'.code.toByte(), offset, offset + amount)
                    val copyFrom = maxOf(position, matchStart)
                    val copyUntil = minOf(position + amount, matchStart + bytes.size)
                    if (copyFrom < copyUntil) {
                        bytes.copyInto(target, offset + (copyFrom - position).toInt(),
                            (copyFrom - matchStart).toInt(), (copyUntil - matchStart).toInt())
                    }
                    position += amount
                    bytesRead += amount
                    return amount
                }
            }
        }, layout = { DocumentLayout(size) })

        assertTrue(document.readPage(1735).contains(query))
        assertEquals(listOf(0L, 1734L * PAGE_BYTES - 3), opens)
        assertTrue(bytesRead <= 32 * 1024)
        opens.clear()
        bytesRead = 0
        assertTrue(document.findText(query).startsWith("Matches: 1\nPage 1735: "))
        assertEquals(listOf(0L), opens)
        assertEquals(size, bytesRead)
    }

    @Test fun cancellationDuringAStreamClosesItAndCancellationBeforeOpenSkipsIo() {
        var checks = 0
        var closed = false
        val document = DocumentTextReader(openAt = {
            object : ByteArrayInputStream(ByteArray(PAGE_BYTES * 2) { 'x'.code.toByte() }) {
                override fun close() { closed = true }
            }
        }, checkCancelled = {
            if (++checks == 3) throw CancellationException()
        })
        assertThrows(CancellationException::class.java) { document.findText("missing") }
        assertTrue(closed)

        val interrupted = DocumentTextReader(openAt = { error("An interrupted read must not open a file") })
        Thread.currentThread().interrupt()
        try {
            assertThrows(CancellationException::class.java) { interrupted.readPage(-1) }
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun aGrowingLogCannotBeHiddenByAnEarlierLastPageHint() {
        val data = ("a".repeat(PAGE_BYTES) + "b".repeat(PAGE_BYTES) + "new 🧪").toByteArray()
        for (oldSize in listOf(0L, PAGE_BYTES.toLong(), PAGE_BYTES.toLong() + 1)) {
            val opens = mutableListOf<Long>()
            val growing = DocumentTextReader(openAt = { offset ->
                opens += offset
                val pos = minOf(data.size.toLong(), offset).toInt()
                ByteArrayInputStream(data, pos, data.size - pos)
            }, layout = { DocumentLayout(oldSize) })
            assertEquals("Page 3 of 3\nnew 🧪", growing.readPage(3))
            assertTrue("ordinary page must not scan the entire file: $opens", opens.size <= 3)
            assertEquals("Page 2", growing.readPage(2).lineSequence().first())
        }
    }

    @Test fun aContradictedLastPageDoesNotAdvertiseEndOfDocument() {
        val data = ByteArray(PAGE_BYTES * 2 + 4) { 'x'.code.toByte() }
        val reader = DocumentTextReader(openAt = { offset -> data.inputStream(offset.toInt(), data.size - offset.toInt()) },
            layout = { DocumentLayout(PAGE_BYTES.toLong()) })
        assertEquals("Page 1", reader.readPage(1).lineSequence().first())
        assertEquals("Page 3 of 3\nxxxx", reader.readPage(3))
    }

    @Test fun aStableShortDocumentRejectsADistantPageWithoutSeekingToThatPage() {
        val data = "abc".toByteArray()
        val requested = mutableListOf<Long>()
        val reader = DocumentTextReader(openAt = { offset ->
            requested += offset
            val pos = minOf(data.size.toLong(), offset).toInt()
            data.inputStream(pos, data.size - pos)
        }, layout = { DocumentLayout(data.size.toLong()) })
        assertThrows(DocumentReadException::class.java) { reader.readPage(Int.MAX_VALUE) }
        assertTrue(requested.all { it <= data.size })
    }

    private fun reader(
        bytes: ByteArray,
        knownSize: Boolean = true,
        maxRead: Int = Int.MAX_VALUE,
        opens: MutableList<Long> = mutableListOf(),
    ) = DocumentTextReader(openAt = { start ->
        opens.add(start)
        val offset = minOf(start, bytes.size.toLong()).toInt()
        object : ByteArrayInputStream(bytes, offset, bytes.size - offset) {
            override fun read(target: ByteArray, offset: Int, length: Int): Int =
                super.read(target, offset, minOf(length, maxRead))
        }
    }, layout = { DocumentLayout(bytes.size.toLong().takeIf { knownSize }) })

    private companion object {
        const val PAGE_BYTES = 12 * 1024
    }
}
