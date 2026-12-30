package dev.aah.lab

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryExcerptTest {
    private fun reference(text: String, limit: Int): String {
        val cleaned = text.filter { !it.isISOControl() || it in "\n\r\t" }
        if (cleaned.length <= limit) return cleaned
        val tail = limit / 4
        return cleaned.take(limit - tail - 5).dropLastWhile { it.isHighSurrogate() } +
            " […] " + cleaned.takeLast(tail).dropWhile { it.isLowSurrogate() }
    }

    @Test fun truncationDependsOnPrintableLengthNotRawLength() {
        val controls = (0..0x9f).map(Int::toChar).filter { it.isISOControl() && it !in "\n\r\t" }.joinToString("")
        val edge = "A\t中\n🌏\rZ"
        for (content in listOf("", edge, edge + "!", "🌟" + edge)) {
            val padded = content.toCharArray().joinToString(controls.repeat(80)) + controls.repeat(100)
            assertEquals(reference(padded, edge.length), memoryExcerpt(padded, edge.length))
        }
    }

    @Test fun exactFilteredSplicesIncludeNoBrokenBoundarySurrogates() {
        val limit = 16
        val head = limit - limit / 4 - 5
        for (padding in listOf("", "\u0001", "\u0085".repeat(64))) {
            for (edge in listOf("🌏", "\ud800", "\ud800\ud801", "\udc00", "\udc00\udc01")) {
                for (offset in -2..2) {
                    val left = "a".repeat(head + offset) + padding + edge + "z".repeat(30) + "a".repeat(4)
                    val right = "b".repeat(30) + edge + padding + "a".repeat(limit / 4 + offset)
                    assertEquals(reference(left, limit), memoryExcerpt(left, limit))
                    assertEquals(reference(right, limit), memoryExcerpt(right, limit))
                }
            }
        }
    }

    @Test fun arbitraryUtf16ControlsAndWirePayloadsMatchTheFullFilter() {
        val rng = Random(0x414148)
        val chars = charArrayOf('a', '中', '"', '\\', '\t', '\r', '\n', '\u007f', '\u009f',
            '\u0003', '\ud801', '\ud800', '\udc00', '\udc01')
        val limits = listOf(6, 7, 8, 11, 32, 480, 830, 1024, 2600)
        repeat(1500) {
            val limit = limits[rng.nextInt(limits.size)]
            val size = when (rng.nextInt(4)) {
                0 -> rng.nextInt(12)
                1 -> limit + rng.nextInt(-3, 4)
                2 -> limit * 2
                else -> rng.nextInt(4096)
            }
            val text = buildString(size) { repeat(size) { append(chars[rng.nextInt(chars.size)]) } }
            assertEquals("case $it; limit $limit", reference(text, limit), memoryExcerpt(text, limit))
        }
        val mixed = "中\u0000🌏\\\"\r\n".repeat(64 * 1024)
        for (limit in limits) assertEquals(reference(mixed, limit), memoryExcerpt(mixed, limit))
    }
}
