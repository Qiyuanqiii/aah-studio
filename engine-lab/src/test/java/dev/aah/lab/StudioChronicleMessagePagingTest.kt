package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioChronicleMessagePagingTest {
    @Test fun sectionsPreserveEveryCharacterWithoutSplittingSurrogates() {
        for (text in listOf("", "short", "line-one\nlonger-line\ntail", "abc🧪def", "a".repeat(35) + "end")) {
            val breaks = studioArchivedMessageBreaks(text, segmentChars = 4)
            val chunks = breaks.zipWithNext().map { (start, end) -> text.substring(start, end) }
            assertEquals(text, chunks.joinToString(""))
            assertTrue(chunks.all { it.length <= 4 && it.lastOrNull()?.isHighSurrogate() != true })
        }
    }
}
