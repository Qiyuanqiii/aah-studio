package dev.aah.lab

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioConversationFindTest {
    @get:Rule val root = TemporaryFolder()
    private val scope = StudioTaskScope(TaskMode.CODE, null, "https://example.test/responses", "model")
    private fun store() = StudioTaskStore(root.root.resolve("tasks.json"))
    private fun StudioTaskRecord.request(live: String? = null) =
        StudioFindRequest(sessionId, "", changeId, task, live)

    @Test fun countsEachOccurrenceAndLoadsEarlierTurnsWithoutSelectingThem() = runBlocking {
        val db = store()
        val first = db.save(StudioTaskRecord(scope, "Gradle build").complete("gradle 1, GRADLE 2", scope))
        var latest = first
        repeat(10) { i ->
            latest = db.save(latest.forNext("turn $i", scope, false).complete("ok $i", scope))
        }
        latest = db.save(latest.forNext("check", scope, false).complete("Gradle latest", scope))
        val other = db.save(StudioTaskRecord(scope, "Gradle elsewhere").complete("Gradle", scope))
        val request = latest.request()
        val index = db.findInConversation(scope, request, "gradle")
        assertEquals(4, index.total)
        assertEquals(latest.changeId, index.position(0).first.changeId)
        assertTrue(index.position(1).first.fromUser)
        val (group, ordinal) = index.position(3)
        assertEquals(1, ordinal)
        assertEquals(first.changeId, group.changeId)
        assertEquals("gradle 1, GRADLE 2", db.readFindTurn(scope, request, group)?.reply)
        assertEquals(other, db.load())
        assertEquals(0, db.findInConversation(scope.copy(model = "elsewhere"), request, "gradle").total)
        assertNull(db.readFindTurn(scope, other.request(), group))
    }

    @Test fun onlyCurrentPublicDraftIsIncludedAndSecretsAreHidden() = runBlocking {
        val db = store()
        val first = db.save(StudioTaskRecord(scope, "first").complete("ok", scope))
        val current = db.start(first.forNext("next", scope, false))
        val request = current.request("stream signal sk-example123")
        assertEquals(0, db.findInConversation(scope, request, "sk-example123").total)
        assertEquals(0, db.findInConversation(scope, request, "  ").total)
        val index = db.findInConversation(scope, request, "signal")
        assertEquals(1, index.total)
        assertEquals(current.changeId, index.groups.single().changeId)
    }

    @Test fun matchingIsLiteralAndDoesNotOverlap() {
        assertEquals(listOf(0, 3), studioFindOffsets("a.bA.B", "a.b").toList())
        assertEquals(listOf(0, 2), studioFindOffsets("aaaaa", "aa").toList())
        assertEquals(emptyList<Int>(), studioFindOffsets("abc", "").toList())
        assertEquals(listOf(2, 6), studioFindOffsets("🧪测试🧪测试", "测试").toList())
    }

    @Test fun windowsKeepTheWholeMatchAndDoNotCutEmoji() {
        val before = "a".repeat(6141) + "🧪" + "b".repeat(2047)
        val text = before + "Gradle" + "z".repeat(4095) + "🧪" + "x".repeat(100)
        val window = studioFindWindow(text, before.length, 6)
        assertEquals("Gradle", window.text.substring(window.selected, window.selected + 6))
        assertTrue(window.text.startsWith("🧪"))
        assertTrue(window.text.endsWith("🧪"))
    }
}
