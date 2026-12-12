package dev.aah.lab

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectChangeJournalTest {
    @get:Rule val files = TemporaryFolder()

    private val project = "content://test/tree/project"
    private val taskId = "task-1"

    @Test fun reopensAndUndoesRepeatedEditsAndNewPathsTogether() {
        val target = TestProject()
        val original = file("source", "preexisting local edits\r\nnext line\r\n")
        target.live["source"] = original
        val edit = journal().edit(project, taskId, "Fix and test")
        target.write(edit, "source", "first pass\n")
        target.write(edit, "source", "final pass\n")
        target.write(edit, "new", null)
        target.write(edit, "new/test", "")

        val reopened = journal()
        assertTrue(reopened.history("content://test/tree/another").isEmpty())
        assertEquals(listOf("source", "new/test"), reopened.confirmedFiles(project, taskId))
        assertEquals(emptyList<String>(), reopened.confirmedFiles("elsewhere", taskId))
        assertEquals(emptyList<String>(), reopened.confirmedFiles(project, "other"))
        assertEquals("Fix and test", reopened.history(project).single().task)
        assertEquals(3, reopened.history(project).single().changeCount)
        assertEquals(listOf(
            ProjectChangeJournal.Change("source", original.text, "final pass\n", false),
            ProjectChangeJournal.Change("new", null, null, true),
            ProjectChangeJournal.Change("new/test", null, "", false),
        ), reopened.review(project, taskId))
        assertEquals(ProjectChangeJournal.UndoResult(3), reopened.undo(project, taskId, target))
        assertEquals(mapOf("source" to original), target.live)
        assertEquals(listOf("new/test", "source", "new"), target.restored)
        assertTrue(journal().history(project).single().undone)
        assertNull(reopened.confirmedFiles(project, taskId))
        assertEquals(ProjectChangeJournal.UndoResult(0), reopened.undo(project, taskId, target))
    }

    @Test fun leavesEveryFileInPlaceWhenAnyPathHasLaterChanges() {
        val target = TestProject()
        val journal = journal()
        val edit = journal.edit(project, taskId, "Make edits")
        target.live["existing"] = file("existing", "original")
        target.write(edit, "existing", "assistant edit")
        target.write(edit, "new", null)
        target.write(edit, "new/test", "assistant test")
        target.live["existing"] = file("existing", "later local edit")
        target.live["new/unrelated"] = file("new/unrelated", "user file")

        val beforeUndo = target.live.toMap()
        assertEquals(listOf("existing", "new"), journal.undo(project, taskId, target).conflicts)
        assertEquals(beforeUndo, target.live)
        assertTrue(target.restored.isEmpty())
        assertFalse(journal.history(project).single().undone)
        assertThrows(ProjectAccessException::class.java) { target.write(edit, "existing", "overwrite") }
        assertEquals(beforeUndo, target.live)
    }

    @Test fun reconcilesAWriteCompletedBeforeTheTaskWasInterrupted() {
        val target = TestProject()
        val original = file("source", "original")
        target.live["source"] = original
        val after = file("source", "assistant edit")
        val edit = journal().edit(project, taskId, "Interruption")
        assertThrows(AssertionError::class.java) {
            edit.record("source", original, after, target) {
                assertTrue(journal().review(project, taskId).single().pending)
                assertEquals(emptyList<String>(), journal().confirmedFiles(project, taskId))
                target.live["source"] = after
                throw AssertionError("process exits before the journal commits")
            }
        }

        assertEquals(ProjectChangeJournal.UndoResult(1), journal().undo(project, taskId, target))
        assertEquals(original, target.live["source"])
    }

    @Test fun overlappingTasksMustBeUndoneInOrderEvenWhenTheTextMatchesAnOlderTask() {
        val target = TestProject()
        val journal = journal()
        val original = file("source", "original")
        target.live["source"] = original
        target.write(journal.edit(project, "one", "First change"), "source", "A")
        target.write(journal.edit(project, "two", "Second change"), "source", "B")
        target.write(journal.edit(project, "three", "Third change"), "source", "A")

        assertEquals(listOf("source"), journal.undo(project, "one", target).conflicts)
        assertEquals("A", target.image("source")?.text)
        assertEquals(ProjectChangeJournal.UndoResult(1), journal.undo(project, "three", target))
        assertEquals(listOf("source"), journal.undo(project, "one", target).conflicts)
        assertEquals(ProjectChangeJournal.UndoResult(1), journal.undo(project, "two", target))
        assertEquals(ProjectChangeJournal.UndoResult(1), journal.undo(project, "one", target))
        assertEquals(original, target.image("source"))
    }

    @Test fun detectsALaterTaskConflictDuringBatchPreflightEvenWhenTheTextMatches() {
        val target = TestProject()
        val journal = journal()
        val edit = journal.edit(project, taskId, "Current task")
        target.live["first.txt"] = file("first.txt", "first")
        target.live["second.txt"] = file("second.txt", "second")
        target.write(edit, "second.txt", "my edit")
        target.write(journal.edit(project, "other-one", "Another task"), "second.txt", "newer text")
        target.write(journal.edit(project, "other-two", "A later task"), "second.txt", "my edit")
        val before = target.live.toMap()

        val conflict = assertThrows(ProjectChangeConflict::class.java) {
            edit.preflight(linkedMapOf("first.txt" to target.image("first.txt"), "second.txt" to target.image("second.txt")), target)
        }
        assertEquals("second.txt", conflict.path)
        assertEquals(before, target.live)
        assertEquals(listOf("second.txt"), journal.review(project, taskId).map(ProjectChangeJournal.Change::path))
    }

    @Test fun undoesAnEmptyNewDocumentWhenInterruptedBeforeItsContentWasWritten() {
        val target = TestProject()
        val edit = journal().edit(project, taskId, "New source file")
        assertThrows(AssertionError::class.java) {
            edit.record("new", null, file(null, "intended contents"), target) { identify ->
                target.live["new"] = file("owned-document", "")
                identify("owned-document")
                throw AssertionError("process exits before writing the document")
            }
        }

        assertEquals(ProjectChangeJournal.UndoResult(1), journal().undo(project, taskId, target))
        assertNull(target.live["new"])
    }

    @Test fun retriesAnInterruptedUndoWithoutRewritingAnAlreadyRestoredPath() {
        val target = TestProject()
        val journal = journal()
        val edit = journal.edit(project, taskId, "Two separate files")
        target.live["a"] = file("a", "original A")
        target.live["b"] = file("b", "original B")
        target.write(edit, "a", "assistant A")
        target.write(edit, "b", "assistant B")
        target.failAfterWrite = "b"

        val interrupted = journal.undo(project, taskId, target)
        assertEquals(1, interrupted.restored)
        assertTrue(interrupted.failure.orEmpty().startsWith("b"))
        assertFalse(journal.history(project).single().undone)
        target.live["a"] = file("a", "user edit after partial undo")
        target.failAfterWrite = null

        assertEquals(ProjectChangeJournal.UndoResult(0), journal().undo(project, taskId, target))
        assertEquals(listOf("a", "b"), target.restored)
        assertEquals("user edit after partial undo", target.live["a"]?.text)
        assertEquals("original B", target.live["b"]?.text)
        assertTrue(journal.history(project).single().undone)
    }

    @Test fun discardsACreatedDocumentAfterTheProviderRollsItBack() {
        val target = TestProject()
        val edit = journal().edit(project, taskId, "Create a file")
        target.write(edit, "new", "assistant edit")
        val created = requireNotNull(target.live.remove("new"))
        edit.rolledBack("new", requireNotNull(created.documentId))

        assertTrue(journal().history(project).isEmpty())
        assertNull(target.live["new"])
    }

    private fun journal() = ProjectChangeJournal(files.root.resolve("changes"))

    private class TestProject : ProjectChangeJournal.Target {
        val live = linkedMapOf<String, ProjectChangeJournal.Image>()
        val restored = mutableListOf<String>()
        var failAfterWrite: String? = null

        fun write(edit: ProjectChangeJournal.Edit, path: String, text: String?) {
            val before = live[path]
            val after = file(before?.documentId, text)
            edit.record(path, before, after, this) { identify ->
                live[path] = file(path, text)
                if (before == null) identify(path)
            }
        }

        override fun image(path: String) = live[path]

        override fun childNames(path: String) = live.keys.filter { it.substringBeforeLast('/', "") == path }
            .map { it.substringAfterLast('/') }

        override fun restore(path: String, expected: ProjectChangeJournal.Image, original: ProjectChangeJournal.Image?) {
            assertEquals(expected, live[path])
            if (original == null) {
                assertTrue(childNames(path).isEmpty())
                live.remove(path)
            } else live[path] = original
            restored += path
            if (path == failAfterWrite) throw IOException("provider stopped responding after the write")
        }
    }

    private companion object {
        fun file(id: String?, text: String?) = ProjectChangeJournal.Image(id, text)
    }
}
