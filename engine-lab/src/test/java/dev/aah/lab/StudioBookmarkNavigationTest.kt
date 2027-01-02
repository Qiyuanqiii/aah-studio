package dev.aah.lab

import android.content.SharedPreferences
import androidx.compose.ui.layout.LayoutCoordinates
import java.lang.reflect.Proxy
import java.util.Collections
import org.junit.Assert.*
import org.junit.Test

class StudioBookmarkNavigationTest {
    // The reader loads two defaults. Any unexpected read or write must fail the test.
    private fun reader(): StudioConversationReader {
        val type = SharedPreferences::class.java
        val prefs = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when (method.name) {
                "getString", "getStringSet" -> args!![1]
                else -> error("Unexpected preference operation: ${method.name}")
            }
        } as SharedPreferences
        return StudioConversationReader(prefs, "fixture", "latest", StudioBookmarks(prefs, "fixture"))
    }

    @Test fun selectedPathIsIndependentOfTheDialogsDeepestPage() {
        for (depth in listOf(1, 3)) {
            val navigation = reader()
            val backing = MutableList(4096) { "page-$it" }
            val expected = backing.take(depth)
            val shared = Collections.unmodifiableList(backing).subList(0, depth)
            val row = StudioBookmarkRow(StudioBookmark("selected", false), null, shared)
            navigation.historyReady = true

            navigation.locate(row)
            assertEquals(row.mark, navigation.jump)
            assertFalse(navigation.historyReady)
            assertEquals(expected, navigation.cursors)

            // A retained view would follow replacements, then be invalidated by clear().
            backing[0] = "replaced"
            assertEquals(expected, navigation.cursors)
            backing.clear()
            assertEquals(expected, navigation.cursors)
            assertEquals(expected.last(), navigation.cursors.last())
            assertEquals(expected.dropLast(1), navigation.cursors.dropLast(1))
        }
    }

    @Test fun bookmarkDuringRestoreOwnsItsRequestAndWinsOverLateResults() {
        val navigation = reader()
        val stale = StudioHistoryPage(listOf("stale"), StudioConversationPage(emptyList(), null))
        val backing = MutableList(12) { "page-$it" }
        val expected = backing.take(2)
        val shared = Collections.unmodifiableList(backing).subList(0, 2)
        navigation.locate(StudioBookmarkRow(StudioBookmark("older", false), null, shared))

        // A competing restore and disposal of the dialog cannot change either selected path.
        backing.clear()
        navigation.acceptRestoredPage(stale)
        assertEquals(expected, navigation.requestedCursors)
        assertEquals(expected, navigation.cursors)
        assertFalse(navigation.historyReady)

        // An explicit jump back to the first page also overrides an outstanding restore.
        navigation.locate(StudioBookmarkRow(StudioBookmark("latest", true), null, emptyList()))
        navigation.acceptRestoredPage(stale)
        assertEquals(emptyList<String>(), navigation.requestedCursors)
        assertTrue(navigation.cursors.isEmpty())
    }

    private fun layout(attached: Boolean): LayoutCoordinates {
        val type = LayoutCoordinates::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            when (method.name) {
                "isAttached" -> attached
                "equals" -> self === args!![0]
                "hashCode" -> System.identityHashCode(self)
                else -> error("Unexpected layout operation: ${method.name}")
            }
        } as LayoutCoordinates
    }

    @Test fun readableBookmarkCanBeLocatedOnAnIncompletePageWithoutEnablingTracking() {
        val navigation = reader()
        val question = StudioBookmark("4", true)
        val row = StudioConversationTurn("4", "Q4", null, StudioTaskStatus.COMPLETED, false)
        val partial = StudioConversationPage(listOf(row), null, incomplete = true)
        navigation.locate(StudioBookmarkRow(question, row.task, emptyList()))
        val request = navigation.pageRequest
        val node = layout(true)
        navigation.recordBookmarkLayout(request, question, node)
        assertNull(navigation.locatedNode(question))
        navigation.displayHistory(request, StudioHistoryPage(emptyList(), partial).archiveLoad())
        assertSame(node, navigation.locatedNode(question))
        assertFalse(navigation.historyReady)

        // Same explicit page: do not clear the partial result and wait for a load that won't restart.
        for (missing in listOf(StudioBookmark("4", false), StudioBookmark("3", true))) {
            navigation.locate(StudioBookmarkRow(missing, null, emptyList()))
            navigation.recordBookmarkLayout(request, missing, node)
            assertNull(navigation.locatedNode(missing))
            assertFalse(navigation.historyReady)
        }
        navigation.locate(StudioBookmarkRow(question, row.task, emptyList()))
        navigation.recordBookmarkLayout(request, question, layout(false))
        assertNull(navigation.locatedNode(question))
        navigation.recordBookmarkLayout(request, question, node)
        assertSame(node, navigation.locatedNode(question))
        navigation.flush() // The test preferences reject any write.
    }

    @Test fun latePageCannotLocateOrEnableTrackingAfterNavigationAwayAndBack() {
        val navigation = reader()
        val question = StudioBookmark("4", true)
        val row = StudioConversationTurn("4", "Q4", null, StudioTaskStatus.COMPLETED, false)
        val bookmark = StudioBookmarkRow(question, row.task, listOf("4"))
        val complete = StudioArchiveLoad(StudioConversationPage(listOf(row), null))
        navigation.locate(bookmark)
        val stale = navigation.pageRequest
        navigation.selectPage(emptyList())
        navigation.locate(bookmark)
        assertEquals(bookmark.cursors, navigation.requestedCursors)
        assertNotSame(stale, navigation.pageRequest)
        val node = layout(true)
        navigation.displayHistory(stale, complete)
        navigation.recordBookmarkLayout(stale, question, node)
        assertNull(navigation.locatedNode(question))
        assertFalse(navigation.historyReady)
        navigation.displayHistory(navigation.pageRequest, complete)
        assertNull(navigation.locatedNode(question))
        navigation.recordBookmarkLayout(stale, question, node)
        assertNull(navigation.locatedNode(question))
        navigation.recordBookmarkLayout(navigation.pageRequest, question, node)
        assertSame(node, navigation.locatedNode(question))
        assertTrue(navigation.historyReady)
    }

    @Test fun locatingAnotherBookmarkOnTheSamePageLeavesTheReadyPathInPlace() {
        val navigation = reader()
        val first = StudioBookmarkRow(StudioBookmark("first", true), null, listOf("page-1", "page-2"))
        navigation.locate(first)
        val originalPath = navigation.cursors
        navigation.historyReady = true

        val other = StudioBookmarkRow(StudioBookmark("other", false), null, ArrayList(first.cursors))
        navigation.locate(other)
        assertEquals(other.mark, navigation.jump)
        assertTrue(navigation.historyReady)
        assertSame(originalPath, navigation.cursors)

        val latest = StudioBookmarkRow(StudioBookmark("latest", true), null, emptyList())
        navigation.locate(latest)
        assertEquals(latest.mark, navigation.jump)
        assertFalse(navigation.historyReady)
        assertTrue(navigation.cursors.isEmpty())
    }
}
