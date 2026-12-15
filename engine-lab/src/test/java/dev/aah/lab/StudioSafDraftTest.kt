package dev.aah.lab

import androidx.lifecycle.SavedStateHandle
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException

class StudioSafDraftTest {
    @get:Rule val temp = TemporaryFolder()
    private val a = "content://sample/tree/root/document/root%2FA"
    private val b = "content://sample/tree/root/document/root%2FB"

    private fun attached(): StudioSafDraft<String> = StudioSafDraft<String>().apply {
        assertFalse(bind(a))
        val ticket = requireNotNull(begin(a))
        stage(ticket, "old")
        assertTrue(accept(ticket, a))
    }

    @Test fun cancelledPickerOrPreviewKeepsThePreviouslyConfirmedCopy() {
        val draft = attached()
        val picker = requireNotNull(draft.begin(a))
        assertNull(draft.begin(a))
        draft.cancel(picker)
        val replacement = requireNotNull(draft.begin(a))
        draft.stage(replacement, "new")
        assertEquals("old", draft.selected)
        draft.cancel(replacement)
        draft.stage(replacement, "late")
        assertFalse(draft.accept(replacement, a))
        assertNull(draft.preview)
        assertEquals("old", draft.selected)
    }

    @Test fun revokedAccessAndProviderFailuresDoNotEchoPrivateDetailsOrOverwriteOldCopy() {
        val draft = attached()
        val denial = assertThrows(StudioAttachmentException::class.java) {
            safeAttachment<Unit> { throw SecurityException(a) }
        }
        val errors = listOf(denial, SecurityException(a), FileNotFoundException(a), IllegalStateException(a))
        for (error in errors) {
            val request = requireNotNull(draft.begin(a))
            val message = safSelectionFailure(error)
            draft.cancel(request)
            assertFalse(message.contains("content:"))
            assertTrue(message.contains("重新选择"))
            if (error is SecurityException) assertTrue(message.contains("授权"))
            assertEquals("old", draft.selected)
        }
    }

    @Test fun onlyLatestConfirmationMayReplaceAnAttachment() {
        val draft = attached()
        val previous = requireNotNull(draft.begin(a))
        draft.cancel(previous)
        val current = requireNotNull(draft.begin(a))
        draft.stage(previous, "late")
        assertNull(draft.preview)
        draft.stage(current, "new")
        draft.cancel(previous)
        assertFalse(draft.accept(previous, a))
        assertFalse(draft.accept(current, b))
        assertTrue(draft.accept(current, a))
        assertFalse(draft.accept(current, a))
        assertEquals("new", draft.selected)
        draft.clear()
        assertFalse(draft.visible)
    }

    @Test fun switchingSiblingsWithTheSameTreeGrantRevokesBothDraftAndLateProviderReply() {
        val draft = attached()
        val stale = requireNotNull(draft.begin(a))
        draft.stage(stale, "other")
        assertTrue(draft.bind(b))
        assertNull(draft.selected)
        assertNull(draft.preview)
        assertNull(draft.begin(a))
        draft.bind(a)
        draft.stage(stale, "returned")
        assertFalse(draft.accept(stale, a))
        assertFalse(draft.visible)
        draft.bind(null)
        assertNull(draft.begin(a))
    }

    @Test fun undoCanOnlyRestoreOnceToTheSameUnchangedProject() {
        val draft = attached()
        val first = requireNotNull(draft.holdForUndo())
        assertFalse(draft.visible)
        assertFalse(draft.restore(first, b))
        assertTrue(draft.restore(first, a))
        assertFalse(draft.restore(first, a))
        assertEquals("old", draft.selected)
        val second = requireNotNull(draft.holdForUndo())
        draft.bind(null)
        draft.bind(a)
        assertFalse(draft.restore(second, a))
        assertNull(draft.selected)
    }

    @Test fun undoExpiresOrIsSupersededByANewAttachment() {
        val draft = attached()
        val ticket = requireNotNull(draft.holdForUndo())
        val replacement = requireNotNull(draft.begin(a))
        assertFalse(draft.restore(ticket, a))
        draft.stage(replacement, "new")
        assertTrue(draft.accept(replacement, a))
        assertFalse(draft.restore(ticket, a))
        val newer = requireNotNull(draft.holdForUndo())
        draft.forget(ticket)
        assertTrue(draft.restore(newer, a))
        val timeout = requireNotNull(draft.holdForUndo())
        draft.forget(timeout)
        assertFalse(draft.restore(timeout, a))
    }

    @Test fun processLossSavesOnlyPresenceAndKeepsTheReselectWarningUntilRemovalOrSuccess() {
        val writes = mutableListOf<Boolean>()
        val draft = StudioSafDraft<String> { writes += it }
        draft.bind(a)
        val ticket = requireNotNull(draft.begin(a))
        draft.stage(ticket, "private bytes")
        assertTrue(writes.isEmpty())
        assertTrue(draft.accept(ticket, a))
        assertEquals(listOf(true), writes)
        val restored = StudioSafDraft<String>(writes.last()) { writes += it }
        restored.bind(a)
        assertTrue(restored.visible && restored.missing)
        assertNull(restored.selected)
        restored.cancel(requireNotNull(restored.begin(a)))
        assertTrue(restored.missing)
        val retry = requireNotNull(restored.begin(a))
        restored.stage(retry, "new")
        assertTrue(restored.accept(retry, a))
        assertFalse(restored.missing)
        restored.clear()
        assertEquals(false, writes.last())
        assertFalse(restored.visible)
    }

    @Test fun pickerReservationWaitsForStaleResultBeforeAnotherLaunch() {
        val model = StudioSafModel(SavedStateHandle())
        model.bind(a)
        val stale = requireNotNull(model.reserve(a))
        model.bind(b)
        assertNull(model.reserve(b))
        assertSame(stale, model.takeResult())
        assertNull(model.draft.pending)
        val current = requireNotNull(model.reserve(b))
        model.cancel(current)
        assertNull(model.takeResult())
        assertNull(model.draft.pending)
    }

    @Test fun submissionRequiresTheCurrentSelectionAndAConfirmedAttachment() {
        val draft = attached()
        val composed = requireNotNull(draft.selected)
        assertNull(draft.submissionIssue(a, composed))
        assertNotNull(draft.submissionIssue(b, composed))
        assertNotNull(draft.submissionIssue(null, composed))
        assertNotNull(draft.submissionIssue(a, null))
        val pending = requireNotNull(draft.begin(a))
        assertNotNull(draft.submissionIssue(a, composed))
        draft.cancel(pending)
        assertNull(draft.submissionIssue(a, composed))
        draft.clear()
        assertNotNull(draft.submissionIssue(a, composed))
        assertNull(draft.submissionIssue(a, null))
    }

    @Test fun modelSavesOnlyPresenceAndTransfersTheActualSnapshotWithoutReleasingIt() {
        val state = SavedStateHandle()
        val model = StudioSafModel(state)
        model.bind(a)
        val request = requireNotNull(model.reserve(a))
        assertSame(request, model.takeResult())
        val file = StudioProjectAttachment.importSnapshot(a, "notes.txt", "notes".byteInputStream(), temp.root)
        model.draft.stage(request, file)
        assertTrue(model.draft.accept(request, a))
        val turn = StudioTurnAttachments(projectAttachment = model.draft.selected)
        assertFalse(turn.isEmpty)
        assertFalse(turn.hasDocument)
        assertSame(file, turn.projectAttachment)
        assertThrows(IllegalArgumentException::class.java) {
            turn.copy(shizukuDocument = ShizukuTextSelection("fixture", "example.txt", "text"))
        }
        assertEquals(setOf("attached"), state.keys())
        assertEquals(true, state.get<Boolean>("attached"))
        val recreated = StudioSafModel(state).draft
        recreated.bind(a)
        assertTrue(recreated.missing)
        assertNotNull(recreated.submissionIssue(a, null))
        model.draft.handOff()
        assertEquals(false, state.get<Boolean>("attached"))
        assertTrue(requireNotNull(turn.projectAttachment).list(0).contains("notes.txt"))
    }

    @Test fun oldClosuresCannotReadRemovedReplacedCancelledOrAbandonedSnapshots() {
        val model = StudioSafModel(SavedStateHandle())
        model.bind(a)
        val draft = model.draft
        fun choose(confirm: Boolean = true): StudioProjectAttachment {
            val request = requireNotNull(draft.begin(a))
            val file = StudioProjectAttachment.importSnapshot(a, "notes.txt", "notes".byteInputStream(), temp.root)
            draft.stage(request, file)
            if (confirm) assertTrue(draft.accept(request, a)) else model.cancel(request)
            return file
        }
        fun released(file: StudioProjectAttachment) {
            assertThrows(StudioAttachmentException::class.java) { file.list(0) }
        }
        val first = choose()
        released(choose(confirm = false))
        assertTrue(first.list(0).contains("notes.txt"))
        val second = choose()
        released(first)
        val undo = requireNotNull(draft.holdForUndo())
        assertTrue(draft.restore(undo, a))
        assertTrue(second.list(0).contains("notes.txt"))
        draft.clear()
        released(second)
        val old = choose()
        draft.forget(draft.holdForUndo())
        released(old)
        val last = choose()
        model.bind(b)
        released(last)
    }

    @Test fun onlySvgSourceIsRequestedAmongImageTypesAndTheSnapshotPreservesMarkupAsText() {
        assertEquals(listOf("image/svg+xml"), studioSafMimeTypes.filter { it.startsWith("image/") })
        assertFalse(studioSafMimeTypes.any { it.startsWith("video/") || it == "*/*" })
        val source = """<svg xmlns="http://www.w3.org/2000/svg"><text>笔记和图例</text></svg>"""
        val file = StudioProjectAttachment.importSnapshot(a, "diagram.svg", source.byteInputStream(), temp.root)
        val entry = parseStudioJsonObject(file.list(0)).getValue("entries").jsonArray.single().jsonObject
        val reference = entry.getValue("reference").jsonPrimitive.content
        assertEquals(source, parseStudioJsonObject(file.read(reference, 1)).getValue("content").jsonPrimitive.content)
        file.release()
    }
}
