package dev.aah.lab

import java.nio.charset.Charset
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class SelectedSqliteTextTest {
    private fun truncated(expected: String) = buildJsonObject {
        put("text", expected)
        put("truncated", true)
    }

    // Match readDatabaseRows' SQLite BLOB projection: at most 120 display bytes + 1 lookahead.
    private fun projected(text: String, charset: Charset) =
        text.toByteArray(charset).let { it.copyOf(minOf(121, it.size)) }

    @Test fun utf8NeverInventsACharacterWhereTheByteWindowCutsOne() {
        for (character in listOf("界", "🚲")) {
            for (partialBytes in 1 until character.toByteArray().size) {
                val prefix = "x".repeat(120 - partialBytes)
                assertEquals(truncated(prefix), sqliteTextCell(projected(prefix + character, Charsets.UTF_8), Charsets.UTF_8))
            }
        }
    }

    @Test fun utf16DoesNotShowHalfAnEmojiInEitherByteOrder() {
        for (charset in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val prefix = "海".repeat(59)
            assertEquals(truncated(prefix), sqliteTextCell(projected(prefix + "🚲", charset), charset))
            assertEquals(truncated(prefix + "界"), sqliteTextCell(projected(prefix + "界Z", charset), charset))
        }
    }

    @Test fun preservesLiteralReplacementAndCompleteCharactersAtTheLimit() {
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            for (character in listOf("🚲", "�")) {
                val space = 120 - character.toByteArray(charset).size
                val exact = "a".repeat(space / "a".toByteArray(charset).size) + character
                assertEquals(JsonPrimitive(exact), sqliteTextCell(projected(exact, charset), charset))
                assertEquals(truncated(exact), sqliteTextCell(projected(exact + "z", charset), charset))
            }
        }
    }
}
