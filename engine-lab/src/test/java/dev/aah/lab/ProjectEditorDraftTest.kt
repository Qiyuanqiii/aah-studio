package dev.aah.lab

import org.junit.Assert.*
import org.junit.Test

class ProjectEditorDraftTest {
    private val drafts = ProjectEditorDrafts()
    private val prefix = "src/main/kotlin/"
    private val path = prefix + "Main.kt"

    @Test fun existingFileRetainsItsOriginalBaselineAndEditsMadeDuringSave() {
        val entry = prefix + "A.kt"
        val selected = prefix + "B.kt"
        val draft = drafts.bind("workspace", entry)
        draft.open(entry, "entry content")
        draft.open(selected, "original")
        assertFalse(draft.dirty)
        draft.code = "edited"

        val restored = drafts.bind("workspace", entry)
        assertTrue(restored.isSelected(selected))
        assertFalse(restored.isSelected(entry))
        assertEquals("edited", restored.code)
        assertEquals("original", restored.savedCode)
        val save = restored.beginSave()
        assertEquals(selected, save.path)
        assertEquals("original", save.original)
        assertEquals("edited", save.content)
        val writing = drafts.bind("workspace", entry)
        assertTrue(writing.saving)
        writing.code = "typed during save"
        writing.finishSave(save, success = true)
        assertEquals("edited", writing.savedCode)
        assertEquals("typed during save", writing.code)
        assertTrue(writing.dirty)
        writing.code = "edited"
        assertFalse(writing.dirty)
    }

    @Test fun aNewFileDoesNotSelectOrOverwriteAnExistingRowWithTheSameName() {
        val draft = drafts.bind("workspace")
        draft.create(prefix)
        assertFalse(draft.dirty)
        draft.path = path
        assertTrue(draft.dirty)
        draft.code = "new content"

        val restored = drafts.bind("workspace")
        assertTrue(restored.creating)
        assertEquals(path, restored.path)
        assertEquals("new content", restored.code)
        assertFalse(restored.isSelected(path))
        val save = restored.beginSave()
        assertNull(save.original)
        restored.finishSave(save, success = false)
        assertTrue(restored.creating)
        assertTrue(restored.dirty)
        assertFalse(restored.saving)
        val retry = restored.beginSave()
        restored.finishSave(save, success = true)
        assertTrue(restored.saving)
        assertTrue(restored.creating)
        restored.finishSave(retry, success = true)
        assertTrue(restored.isSelected(path))
        assertFalse(restored.dirty)
        restored.clear()
        assertFalse(drafts.bind("workspace").opened)
    }

    @Test fun changingProjectOrEntryAndClosingCannotReviveAnotherDraft() {
        val first = drafts.bind("first", path)
        first.open(path, "original")
        first.code = "unsaved"
        val second = drafts.bind("second", path)
        assertFalse(second.opened)
        assertEquals("", second.code)
        second.open(path, "second file")
        assertFalse(drafts.close(first))
        assertEquals("second file", drafts.bind("second", path).code)

        val browser = drafts.bind("second")
        assertFalse(browser.opened)
        browser.create(prefix)
        browser.code = "discard me"
        assertTrue(drafts.close(browser))
        assertFalse(drafts.bind("second").opened)
        assertFalse(drafts.bind("first", path).opened)
    }
}
