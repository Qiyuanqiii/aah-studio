package dev.aah.lab

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextInCodePointsCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.EditProcessor
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.SetComposingRegionCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.SetSelectionCommand
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioCodeFieldTest {
    private fun edit(text: String, caret: Int, command: EditCommand): TextFieldValue {
        val previous = TextFieldValue(text, TextRange(caret))
        val ime = EditProcessor()
        ime.reset(previous, null)
        return preserveCodeLineBreaks(previous, ime.apply(listOf(command)))
    }

    @Test fun backspaceAndDeleteRemoveExactlyOneCrLfBreak() {
        for ((text, expected) in listOf(
            "🚀\r\nb\r\n" to "🚀b\r\n",
            "\r\n" to "",
            "a\r\r\n\nb" to "a\r\r\nb",
        )) {
            val start = text.indexOf("\r\n")
            for (units in 1..2) {
                val backspace = edit(text, start + 2, DeleteSurroundingTextCommand(units, 0))
                val delete = edit(text, start, DeleteSurroundingTextCommand(0, units))
                assertEquals(TextFieldValue(expected, TextRange(start)), backspace)
                assertEquals(backspace, delete)
                assertEquals(StudioCodeLines(text).lineBreaks - 1, StudioCodeLines(delete.text).lineBreaks)
            }
        }
    }

    @Test fun enterAfterLoneCrAndClearingALineKeepBothBreaks() {
        val entered = edit("a\rb", 2, CommitTextCommand("\n", 1))
        assertEquals(TextFieldValue("a\r\r\nb", TextRange(4)), entered)
        assertEquals(2, StudioCodeLines(entered.text).lineBreaks)
        for (line in listOf("x", "🚀", "e\u0301", "👩‍💻", "xy")) {
            val text = "a\r$line\nb"
            val backspace = edit(text, 2 + line.length, DeleteSurroundingTextCommand(line.length, 0))
            val delete = edit(text, 2, DeleteSurroundingTextCommand(0, line.length))
            assertEquals(TextFieldValue("a\r\r\nb", TextRange(2)), backspace)
            assertEquals(backspace, delete)
            assertEquals(2, StudioCodeLines(delete.text).lineBreaks)
        }
    }

    private fun beforeImeReset(text: String, caret: Int): (EditCommand) -> TextFieldValue {
        val initial = TextFieldValue(text, TextRange(caret))
        val ime = EditProcessor()
        ime.reset(initial, null)
        val edits = StudioCodeEdits(initial)
        return { command -> edits.apply(ime.apply(listOf(command))) }
    }

    private val backspace = DeleteSurroundingTextCommand(1, 0)
    private val forwardDelete = DeleteSurroundingTextCommand(0, 1)

    @Test fun typingBeforeImeResetKeepsTheCorrectedTextAndCaret() {
        for ((caret, remove) in listOf(3 to backspace, 1 to forwardDelete)) {
            val send = beforeImeReset("a\r\nb", caret)
            val deleted = send(remove)
            assertEquals(TextFieldValue("ab", TextRange(1)), deleted)
            val insert = CommitTextCommand("x", 1)
            val typed = send(insert)
            assertEquals(TextFieldValue("axb", TextRange(2)), typed)
            assertEquals(edit(deleted.text, deleted.selection.start, insert), typed)
            val emoji = CommitTextCommand("🚀", 1)
            assertEquals(edit(typed.text, typed.selection.start, emoji), send(emoji))
        }
    }

    @Test fun plainCommitBeforeAndAfterCompositionPreservesRelativeCursor() {
        for ((caret, remove) in listOf(3 to backspace, 1 to forwardDelete)) {
            val compositionCursors = listOf<Int?>(null, -1, 2)
            for (compositionCursor in compositionCursors) for (cursor in -5..5) {
                val send = beforeImeReset("a\r\nb", caret)
                val reference = EditProcessor()
                reference.reset(send(remove), null)
                val prefix = if (compositionCursor == null) emptyList() else listOf(
                    SetComposingTextCommand("n", compositionCursor), FinishComposingTextCommand())
                val commands = prefix + listOf(CommitTextCommand("!", cursor),
                    CommitTextCommand("🙂", -1), CommitTextCommand("字", 2), CommitTextCommand("z", 1))
                for (command in commands) {
                    assertEquals("caret=$caret compositionCursor=$compositionCursor command=$command",
                        reference.apply(listOf(command)), send(command))
                }
            }
        }
    }

    @Test fun insertionWithInternalCursorOrNonmatchingSelectionIsNotReplayedAsAPlainCommit() {
        val initial = TextFieldValue("a\r\nb", TextRange(3))
        val ime = EditProcessor()
        fun stale(): StudioCodeEdits {
            ime.reset(initial, null)
            return StudioCodeEdits(initial).also { it.apply(ime.apply(listOf(backspace))) }
        }
        val insertion = stale()
        // No single CommitText places the cursor strictly inside its inserted text.
        val batch = ime.apply(listOf(CommitTextCommand("xy", 1), SetSelectionCommand(3, 3)))
        assertSame(batch, insertion.apply(batch))
        val selection = stale()
        selection.apply(ime.apply(listOf(SetSelectionCommand(0, 2))))
        val replacingSelection = ime.apply(listOf(CommitTextCommand("xyz", 0)))
        assertSame(replacingSelection, selection.apply(replacingSelection))
    }

    @Test fun plainRelativeCommitKeepsAbsoluteSelectionCoordinatesAndNewlineCorrection() {
        val send = beforeImeReset("abc\r\nxyz", 5)
        send(backspace)
        assertEquals(TextFieldValue("abcnxyz", TextRange(0)), send(CommitTextCommand("n", -3)))
        assertEquals(TextFieldValue("abcnxyz", TextRange(2, 6)), send(SetSelectionCommand(2, 7)))

        val newline = beforeImeReset("a\rb\rc", 2)
        assertEquals(TextFieldValue("a\r\r\nb\rc", TextRange(4)), newline(CommitTextCommand("\n", 1)))
        assertEquals(TextFieldValue("a\r\r\nb\rc", TextRange(6)), newline(SetSelectionCommand(5, 5)))
        // This replay itself needs another line-ending correction; its corrected caret
        // (not the intermediate replacement end) is the new anchor.
        assertEquals(TextFieldValue("a\r\r\nb\r\r\nc", TextRange(8)), newline(CommitTextCommand("\n", 1)))
        assertEquals(TextFieldValue("a\r\r\nb\r\r\nc", TextRange(9)), newline(SetSelectionCommand(7, 7)))
        assertEquals(TextFieldValue("a\r\r\nb\r\r\nc!", TextRange(10)), newline(CommitTextCommand("!", 1)))
    }

    @Test fun compositionAndSelectionUpdatesBeforeImeResetUseCorrectedOffsets() {
        for ((caret, remove) in listOf(3 to backspace, 1 to forwardDelete)) {
            val send = beforeImeReset("a\r\nb", caret)
            val corrected = TextFieldValue("ab", TextRange(1))
            assertEquals(corrected, send(remove))
            repeat(2) { assertEquals(corrected, send(FinishComposingTextCommand())) }
            assertEquals(corrected.copy(composition = TextRange(1, 2)), send(SetComposingRegionCommand(2, 3)))
            assertEquals(corrected, send(FinishComposingTextCommand()))
            assertEquals(corrected.copy(selection = TextRange(2)), send(SetSelectionCommand(3, 3)))
            assertEquals(corrected.copy(selection = TextRange(0, 2)), send(SetSelectionCommand(0, 3)))
            assertEquals(corrected, send(SetSelectionCommand(1, 2)))
        }
        val enter = beforeImeReset("a\rb", 2)
        enter(CommitTextCommand("\n", 1))
        assertEquals(TextFieldValue("a\r\r\nb", TextRange(4)), enter(FinishComposingTextCommand()))
        val move = beforeImeReset("\r\n\n", 0)
        move(forwardDelete)
        assertEquals(TextFieldValue("\n", TextRange(1)), move(SetSelectionCommand(2, 2)))
        assertEquals(TextFieldValue("\n", TextRange(0)), move(SetSelectionCommand(1, 1)))
    }

    @Test fun deletingOnlyTheResidualCrOrLfNeverRemovesAdjacentText() {
        for ((left, right) in listOf("a" to "b", "a🚀" to "😃b", "" to "b", "a" to "")) {
            val at = left.length
            val corrected = TextFieldValue(left + right, TextRange(at))
            for ((caret, remove) in listOf(at + 2 to backspace, at to forwardDelete)) {
                val initial = TextFieldValue("$left\r\n$right", TextRange(caret))
                val ime = EditProcessor()
                ime.reset(initial, null)
                val edits = StudioCodeEdits(initial)
                val partial = ime.apply(listOf(remove))
                assertEquals(corrected, edits.apply(partial))
                val repeated = ime.apply(listOf(remove))

                // These commands produce the same callback as a second key press before reset.
                ime.reset(partial, null)
                val cleared = ime.apply(listOf(SetSelectionCommand(at, at + 1), CommitTextCommand("", 1)))
                assertEquals(cleared, repeated)
                assertEquals(corrected, edits.apply(repeated))
            }
        }
    }

    @Test fun visibleCharactersCanStillBeDeletedAfterCorrection() {
        val send = beforeImeReset("a\r\nb", 3)
        val corrected = send(backspace)
        for (text in listOf("x", "🚀")) {
            assertEquals("a${text}b", send(CommitTextCommand(text, 1)).text)
            assertEquals(corrected, send(DeleteSurroundingTextCommand(text.length, 0)))
        }
        assertEquals(TextFieldValue("a", TextRange(1)), send(forwardDelete))
        val forward = beforeImeReset("a\r\nb", 1)
        forward(forwardDelete)
        assertEquals(TextFieldValue("b", TextRange(0)), forward(backspace))
        val afterReset = beforeImeReset(corrected.text, corrected.selection.start)
        assertEquals(TextFieldValue("b", TextRange(0)), afterReset(backspace))
    }

    /** Drive two real processors: only the reference receives each corrected snapshot. */
    private class CorrectionTrace(text: String, caret: Int) {
        private val initial = TextFieldValue(text, TextRange(caret))
        private val raw = EditProcessor().also { it.reset(initial, null) }
        private val reference = EditProcessor().also { it.reset(initial, null) }
        private val edits = StudioCodeEdits(initial)
        var source = initial
            private set
        var expected = initial
            private set

        fun send(rawCommand: EditCommand, referenceCommand: EditCommand = rawCommand) {
            source = raw.apply(listOf(rawCommand))
            val referenceInput = reference.apply(listOf(referenceCommand))
            expected = preserveCodeLineBreaks(expected, referenceInput)
            if (expected != referenceInput) reference.reset(expected, null)
            assertEquals("raw=$rawCommand reference=$referenceCommand", expected, edits.apply(source))
        }

        fun select(from: Char, to: Char = from, adjustment: Int = 0) {
            send(SetSelectionCommand(source.text.indexOf(from) + adjustment, source.text.indexOf(to) + adjustment),
                SetSelectionCommand(expected.text.indexOf(from) + adjustment, expected.text.indexOf(to) + adjustment))
        }
    }

    @Test fun multipleInsertedLineBreakCorrectionsKeepAllAbsoluteSelectionOffsets() {
        val trace = CorrectionTrace("a\rbcd\refg\rhij", 2)
        for (marker in listOf('b', 'e', 'h')) {
            trace.select(marker)
            trace.send(CommitTextCommand("\n", 1))
        }
        assertEquals("a\r\nbcd\r\nefg\r\nhij", trace.source.text)
        assertEquals("a\r\r\nbcd\r\r\nefg\r\r\nhij", trace.expected.text)
        for (marker in "abcdefghij") trace.select(marker)
        trace.select('d', 'b')
        trace.select('c', 'f')
        trace.select('i', 'e')
        trace.select('b')
        trace.send(CommitTextCommand("!", 1))
        trace.select('f')
        trace.send(SetComposingTextCommand("你🚀", 1))
        trace.send(SetComposingTextCommand("好", 0))
        trace.send(CommitTextCommand("", 1))
        trace.select('h')
        trace.send(CommitTextCommand("?", 1))
        assertEquals("a\r\r\n!bcd\r\r\nefg\r\r\n?hij", trace.expected.text)
    }

    @Test fun multipleDeletedCrLfCorrectionsKeepAllEarlierCorrections() {
        for (markers in listOf("bce", "ecb", "cbe")) for (directions in 0..7) {
            val trace = CorrectionTrace("a\r\nb\r\ncd\r\nef", 0)
            for ((index, marker) in markers.withIndex()) {
                val backward = directions and (1 shl index) != 0
                trace.select(marker, adjustment = if (backward) 0 else -2)
                trace.send(DeleteSurroundingTextCommand(if (backward) 1 else 0, if (backward) 0 else 1))
                for (m in "abcdef") trace.select(m)
                trace.select('d', 'b')
                trace.select('b', 'e')
            }
            assertEquals("abcdef", trace.expected.text)
            trace.select('c')
            trace.send(CommitTextCommand("🚀", 1))
            trace.select('e')
            trace.send(SetComposingTextCommand("a", 1))
            trace.send(CommitTextCommand("", 1))
            trace.select('b')
            trace.send(CommitTextCommand("!", 1))
            assertEquals("a!b🚀cdef", trace.expected.text)
        }
    }

    @Test fun secondCrLfBackspaceDoesNotRestoreFirstResidualCr() {
        val trace = CorrectionTrace("a\r\nbcd\r\nef", 3)
        trace.send(backspace)
        trace.select('e')
        trace.send(backspace)
        assertEquals("abcdef", trace.expected.text)
    }

    @Test fun removingOneResidualAfterSeveralCorrectionsDoesNotRestoreTheOthers() {
        val orders = listOf("bcd", "bdc", "cbd", "cdb", "dbc", "dcb")
        for (order in orders) for (directions in 0..7) for (removalOrder in orders) {
            val initial = TextFieldValue("a\r\nb\r\nc\r\nd", TextRange(0))
            val ime = EditProcessor().also { it.reset(initial, null) }
            val edits = StudioCodeEdits(initial)
            var rawValue = initial
            fun send(command: EditCommand): TextFieldValue {
                rawValue = ime.apply(listOf(command))
                return edits.apply(rawValue)
            }
            fun move(marker: Char, adjustment: Int = 0) {
                val p = rawValue.text.indexOf(marker) + adjustment
                send(SetSelectionCommand(p, p))
            }
            for ((i, marker) in order.withIndex()) {
                val backward = directions and (1 shl i) != 0
                move(marker, if (backward) 0 else -2)
                send(if (backward) backspace else forwardDelete)
            }
            assertEquals("abcd", edits.accepted.text)
            for (marker in removalOrder) {
                val backward = directions and (1 shl order.indexOf(marker)) != 0
                move(marker, if (backward) 0 else -1)
                assertEquals(TextFieldValue("abcd", TextRange(marker - 'a')),
                    send(if (backward) backspace else forwardDelete))
            }
            assertEquals("abcd", rawValue.text)
            move('c')
            assertEquals(TextFieldValue("ab!cd", TextRange(3)), send(CommitTextCommand("!", 1)))
        }
    }

    @Test fun separateExactSelectionReplacementDoesNotRestoreStaleBreaks() {
        for (reverse in listOf(false, true)) for (replacement in listOf("", "X", "🚀", "字")) {
            val trace = CorrectionTrace("a\r\nbcde🚀\r\nf", 3)
            trace.send(backspace)
            trace.select('f')
            trace.send(backspace)
            trace.select(if (reverse) 'e' else 'd', if (reverse) 'd' else 'e')
            trace.send(CommitTextCommand(replacement, 1))
            assertEquals("abc${replacement}e🚀f", trace.expected.text)
            // A separate selection of a whole supplementary character is also exact.
            val rawEmoji = trace.source.text.indexOf("🚀", trace.source.text.indexOf('e'))
            val acceptedEmoji = trace.expected.text.indexOf("🚀", trace.expected.text.indexOf('e'))
            trace.send(SetSelectionCommand(rawEmoji + 2, rawEmoji),
                SetSelectionCommand(acceptedEmoji + 2, acceptedEmoji))
            trace.send(CommitTextCommand("", 1))
            assertEquals("abc${replacement}ef", trace.expected.text)
        }
    }

    @Test fun separateSelectAllDeletesVisibleTextEvenWhenStaleAndCorrectedLengthsDiffer() {
        for ((caret, remove) in listOf(3 to backspace, 1 to forwardDelete)) {
            for (reverse in listOf(false, true)) {
                val trace = CorrectionTrace("a\r\nb", caret)
                trace.send(remove)
                assertEquals("ab", trace.expected.text)
                fun all(text: String) = if (reverse) SetSelectionCommand(text.length, 0)
                    else SetSelectionCommand(0, text.length)
                trace.send(all(trace.source.text), all(trace.expected.text))
                trace.send(CommitTextCommand("", 1))
                assertEquals(TextFieldValue("", TextRange.Zero), trace.expected)
                // The raw processor has caught up. Subsequent preedit/commit cannot revive the CR.
                trace.send(SetComposingTextCommand("ni", 1))
                trace.send(CommitTextCommand("你", 1))
                assertEquals(TextFieldValue("你", TextRange(1)), trace.expected)
            }
        }
    }

    @Test fun replacingAnExplicitSelectionCrossingOneCorrectionPreservesOtherCorrections() {
        for (reverse in listOf(false, true)) for (inserted in listOf("", "X", "你🚀")) {
            val trace = CorrectionTrace("a\r\nbc\r\nd", 3)
            trace.send(backspace)
            trace.select('d')
            trace.send(backspace)
            assertEquals("a\rbc\rd", trace.source.text)
            assertEquals("abcd", trace.expected.text)
            // Select the visible "ab" by separate callbacks before clearing or typing.
            trace.select(if (reverse) 'c' else 'a', if (reverse) 'a' else 'c')
            trace.send(CommitTextCommand(inserted, 1))
            assertEquals(TextFieldValue(inserted + "cd", TextRange(inserted.length)), trace.expected)
            trace.select('d')
            trace.send(CommitTextCommand("!", 1))
            assertEquals(inserted + "c!d", trace.expected.text)
        }
    }

    @Test fun clearingOnlyTheResidualSelectionDoesNotDeleteEitherVisibleNeighbour() {
        for ((caret, remove) in listOf(3 to backspace, 1 to forwardDelete)) {
            for (reverse in listOf(false, true)) {
                val trace = CorrectionTrace("a\r\nb", caret)
                trace.send(remove)
                trace.send(if (reverse) SetSelectionCommand(2, 1) else SetSelectionCommand(1, 2),
                    SetSelectionCommand(1, 1))
                trace.send(CommitTextCommand("", 1))
                assertEquals(TextFieldValue("ab", TextRange(1)), trace.expected)
            }
        }
    }

    @Test fun everyExplicitRangeAcrossTwoStaleBreaksMatchesTheCorrectedProcessor() {
        val replacements = listOf(CommitTextCommand("", 1), CommitTextCommand("字", 1),
            SetComposingTextCommand("ni", 1))
        for (directions in 0..3) for (from in 0..5) for (to in 0..5) {
            if (from == to) continue
            for (replacement in replacements) {
                val trace = CorrectionTrace("a\r\nb\r\nc", 0)
                for ((i, marker) in "bc".withIndex()) {
                    val backward = directions and (1 shl i) != 0
                    trace.select(marker, adjustment = if (backward) 0 else -2)
                    trace.send(if (backward) backspace else forwardDelete)
                }
                // Raw has two leftover units at indices 1 and 3. The independently
                // reset processor contains "abc" and shows the projected selection.
                fun visible(offset: Int) = offset - listOf(1, 3).count { it < offset }
                trace.send(SetSelectionCommand(from, to), SetSelectionCommand(visible(from), visible(to)))
                trace.send(replacement)
                trace.send(CommitTextCommand("好", 1))
            }
        }
    }

    @Test fun activeCompositionOwnsReplacementEvenAfterSeparateRangeSelection() {
        for ((caret, remove) in listOf(3 to backspace, 1 to forwardDelete)) {
            for (length in 1..2) for (reverse in listOf(false, true)) {
                for (finish in listOf(false, true)) for (composing in listOf(false, true)) {
                    val trace = CorrectionTrace("a\r\nbcd", caret)
                    trace.send(remove)
                    val rawStart = trace.source.text.length
                    val visibleStart = trace.expected.text.length
                    trace.send(SetSelectionCommand(rawStart, rawStart), SetSelectionCommand(visibleStart, visibleStart))
                    trace.send(SetComposingTextCommand("ni", 1))
                    fun selected(at: Int) = if (reverse) SetSelectionCommand(at + length, at)
                        else SetSelectionCommand(at, at + length)
                    trace.send(selected(rawStart), selected(visibleStart))
                    if (finish) trace.send(FinishComposingTextCommand())
                    if (composing) {
                        trace.send(SetComposingTextCommand("hao", 1))
                        trace.send(CommitTextCommand("你", 1))
                    } else {
                        trace.send(CommitTextCommand("你", 1))
                    }
                    val suffix = if (finish && length == 1) "i" else ""
                    assertEquals(TextFieldValue("abcd你" + suffix, TextRange(5)), trace.expected)
                }
            }
        }
    }

    @Test fun separatelyDisplayedSelectionUsesWholeCrlfAndSurrogateBoundariesWhenReplaced() {
        for ((caret, remove) in listOf(3 to backspace, 1 to forwardDelete)) {
            for (reverse in listOf(false, true)) for (replacement in listOf("", "界", "🚀")) {
                fun selected(a: Int, b: Int) = if (reverse) SetSelectionCommand(b, a) else SetSelectionCommand(a, b)
                val crlf = CorrectionTrace("p\r\nqX\r\nz", caret)
                crlf.send(remove)
                // The second raw endpoint is inside CRLF. The displayed selection contains only X.
                crlf.send(selected(3, 5), selected(2, 3))
                crlf.send(CommitTextCommand(replacement, 1))
                assertEquals(TextFieldValue("pq" + replacement + "\r\nz", TextRange(2 + replacement.length)), crlf.expected)

                val emoji = CorrectionTrace("a\r\n🚀文", caret)
                emoji.send(remove)
                // The stale endpoint splits 🚀; the selection shown to the user ends before it.
                emoji.send(selected(0, 3), selected(0, 1))
                emoji.send(CommitTextCommand(replacement, 1))
                assertEquals(TextFieldValue(replacement + "🚀文", TextRange(replacement.length)), emoji.expected)
                emoji.send(SetComposingTextCommand("ni", 1))
                emoji.send(CommitTextCommand("你", 1))
            }
        }
    }

    @Test fun unchangedStaleTextDoesNotProveAnIdenticalPasteOccurred() {
        fun after(command: EditCommand): Pair<TextFieldValue, TextFieldValue> {
            val initial = TextFieldValue("a\r\nb", TextRange(3))
            val ime = EditProcessor().also { it.reset(initial, null) }
            val edits = StudioCodeEdits(initial)
            edits.apply(ime.apply(listOf(backspace)))
            edits.apply(ime.apply(listOf(SetSelectionCommand(0, 3))))
            val raw = ime.apply(listOf(command))
            return raw to edits.apply(raw)
        }
        // BasicTextField supplies identical snapshots for these two histories. Never
        // infer a paste from a selection-only callback and resurrect the deleted break.
        val collapse = after(SetSelectionCommand(3, 3))
        assertEquals(collapse, after(CommitTextCommand("a\rb", 1)))
        assertEquals(TextFieldValue("ab", TextRange(2)), collapse.second)
    }

    @Test fun directionalDeletionAfterRelativeCommitUsesDisplayedCaret() {
        for (compose in listOf(false, true)) {
            val backward = CorrectionTrace("az\r\nb", 4)
            backward.send(backspace)
            if (compose) {
                backward.send(SetComposingTextCommand("X", -1))
                backward.send(FinishComposingTextCommand())
            } else backward.send(CommitTextCommand("X", -1))
            backward.send(backspace)
            assertEquals(TextFieldValue("zXb", TextRange(0)), backward.expected)
            backward.send(CommitTextCommand("!", 1))
            assertEquals("!zXb", backward.expected.text)

            val forward = CorrectionTrace("az\r\nby", 2)
            forward.send(forwardDelete)
            if (compose) {
                forward.send(SetComposingTextCommand("X", 2))
                forward.send(FinishComposingTextCommand())
            } else forward.send(CommitTextCommand("X", 2))
            forward.send(forwardDelete)
            assertEquals(TextFieldValue("azXb", TextRange(4)), forward.expected)
            forward.send(CommitTextCommand("!", 1))
            assertEquals("azXb!", forward.expected.text)
        }
    }

    @Test fun ambiguousResidualAndUnicodeDirectionalDeletionsKeepAcceptedText() {
        val residual = beforeImeReset("abc\r\nxyz", 5)
        val corrected = residual(backspace)
        assertEquals(TextFieldValue("abcxyz", TextRange(3)), corrected)
        // The raw range contains both a visible character and an already-removed
        // CR. It cannot tell us to delete one or two visible characters.
        assertEquals(corrected, residual(DeleteSurroundingTextCommand(2, 0)))

        val selectedResidual = beforeImeReset("a\r\nb\r\nc", 3)
        selectedResidual(backspace)
        selectedResidual(SetSelectionCommand(5, 5))
        selectedResidual(backspace)
        val correctedSelection = selectedResidual(SetSelectionCommand(3, 4))
        assertEquals(TextFieldValue("abc", TextRange(2)), correctedSelection)
        assertEquals(correctedSelection, selectedResidual(CommitTextCommand("", 1)))

        fun unicodeDeletion(command: EditCommand): Pair<TextFieldValue, TextFieldValue> {
            val initial = TextFieldValue("a🚀z\r\nb", TextRange(6))
            val ime = EditProcessor().also { it.reset(initial, null) }
            val edits = StudioCodeEdits(initial)
            edits.apply(ime.apply(listOf(backspace)))
            val before = edits.apply(ime.apply(listOf(CommitTextCommand("X", -1))))
            assertEquals(TextFieldValue("a🚀zXb", TextRange(3)), before)
            val raw = ime.apply(listOf(command))
            // One raw ASCII unit could be a UTF-16 unit or a complete code point;
            // the displayed preceding character is a two-unit emoji.
            assertEquals(before, edits.apply(raw))
            return raw to before
        }
        assertEquals(unicodeDeletion(DeleteSurroundingTextCommand(1, 0)),
            unicodeDeletion(DeleteSurroundingTextInCodePointsCommand(1, 0)))
    }

    @Test fun opaqueSnapshotAfterMultipleCorrectionsResynchronizesTheOffsetMap() {
        val initial = TextFieldValue("a\rb\rc", TextRange(2))
        val ime = EditProcessor()
        ime.reset(initial, null)
        val edits = StudioCodeEdits(initial)
        fun send(command: EditCommand) = edits.apply(ime.apply(listOf(command)))
        send(CommitTextCommand("\n", 1))
        send(SetSelectionCommand(5, 5))
        send(CommitTextCommand("\n", 1))
        val opaque = ime.apply(listOf(SetSelectionCommand(0, 3), CommitTextCommand("Q", 1)))
        assertSame(opaque, edits.apply(opaque))
        val next = ime.apply(listOf(SetSelectionCommand(2, 2)))
        assertSame(next, edits.apply(next))
    }

    @Test fun composingAndCommittingBeforeImeResetKeepTheCorrectedBuffer() {
        // Compare against a second, real EditProcessor which *did* receive the correction.
        for ((caret, remove) in listOf(3 to backspace, 1 to forwardDelete)) {
            for (commit in listOf(CommitTextCommand("你好", 1), CommitTextCommand("", 1),
                                  FinishComposingTextCommand())) {
                val send = beforeImeReset("a\r\nb", caret)
                val corrected = send(remove)
                assertEquals(TextFieldValue("ab", TextRange(1)), corrected)
                val reference = EditProcessor()
                reference.reset(corrected, null)
                for (command in listOf(SetComposingTextCommand("n", 1), SetComposingTextCommand("ni", 0),
                        SetComposingTextCommand("你🚀", 1), SetComposingTextCommand("你", 0), commit,
                        CommitTextCommand("!", 1))) {
                    assertEquals("caret=$caret, command=$command",
                        reference.apply(listOf(command)), send(command))
                }
            }
        }
        // The accepted side can also have an *extra* CR. Keep it when composing at the next line.
        val enter = beforeImeReset("a\rb", 2)
        val reference = EditProcessor()
        reference.reset(enter(CommitTextCommand("\n", 1)), null)
        for (command in listOf(SetComposingTextCommand("o", 1), CommitTextCommand("哦", 1))) {
            assertEquals(reference.apply(listOf(command)), enter(command))
        }
    }

    @Test fun composingBeforeResetMatchesACorrectedProcessorAcrossUtf16AndRepeatedBreaks() {
        for (left in listOf("", "a", "字🚀", "e\u0301", "a\r", "\n\n"))
            for (right in listOf("", "b", "🚀字", "\r\n", "\n\n"))
                for ((caret, remove) in listOf(left.length + 2 to backspace, left.length to forwardDelete)) {
                    // Joining a separate CR and LF may leave more positions on the
                    // corrected side of a caret. Clipped callbacks then lose information
                    // (covered by composingCursorClippedInStaleBufferOnlyCarriesObservedDisplacement).
                    val cursors = if (left.endsWith('\r') && right.startsWith('\n')) 0..1 else -5..5
                    for (cursor in cursors) {
                        val send = beforeImeReset(left + "\r\n" + right, caret)
                        val reference = EditProcessor()
                        reference.reset(send(remove), null)
                        for (command in listOf(SetComposingTextCommand("字", cursor),
                                SetComposingTextCommand("e\u0301", 1 - cursor),
                                SetComposingTextCommand("🚀", cursor), CommitTextCommand("好", cursor),
                                CommitTextCommand("!", 1))) {
                            assertEquals("caret=$caret command=$command",
                                reference.apply(listOf(command)), send(command))
                        }
                    }
                }
    }

    @Test fun composingCursorRelativeToReplacementBeforeAndAfterIt() {
        fun replay(caret: Int, remove: EditCommand, cursor: Int, expected: String) {
            val send = beforeImeReset("a\r\nb", caret)
            val corrected = send(remove)
            val reference = EditProcessor()
            reference.reset(corrected, null)
            var last = corrected
            for (command in listOf(SetComposingTextCommand("n", cursor),
                    FinishComposingTextCommand(), CommitTextCommand("!", 1))) {
                last = send(command)
                assertEquals(reference.apply(listOf(command)), last)
            }
            assertEquals(expected, last.text)
        }
        replay(3, backspace, -1, "!anb")
        replay(1, forwardDelete, 2, "anb!")
    }

    @Test fun explicitSelectionAfterRelativeCompositionCursorUsesTextCoordinates() {
        val send = beforeImeReset("abc\r\nxyz", 5)
        send(backspace)
        assertEquals(TextFieldValue("abcnxyz", TextRange(0), TextRange(3, 4)),
            send(SetComposingTextCommand("n", -3)))
        // Raw cursor 1 corresponded to the relative displacement, not the same text
        // coordinate. A separately delivered selection is an absolute document range.
        assertEquals(TextFieldValue("abcnxyz", TextRange(2, 6), TextRange(3, 4)),
            send(SetSelectionCommand(2, 7)))
        assertEquals(TextFieldValue("abcnxyz", TextRange(2, 6)),
            send(FinishComposingTextCommand()))
    }

    @Test fun composingCursorClippedInStaleBufferOnlyCarriesObservedDisplacement() {
        val initial = TextFieldValue("\r\r\n\n", TextRange(3))
        fun replay(cursor: Int): Pair<TextFieldValue, TextFieldValue> {
            val ime = EditProcessor()
            ime.reset(initial, null)
            val edits = StudioCodeEdits(initial)
            assertEquals(TextFieldValue("\r\r\n", TextRange(1)), edits.apply(ime.apply(listOf(backspace))))
            val raw = ime.apply(listOf(SetComposingTextCommand("n", cursor)))
            return raw to edits.apply(raw)
        }
        // The two commands are indistinguishable after clipping at the stale end;
        // the corrected document has one extra position to the right of its caret.
        val atStaleEnd = replay(2)
        val beyondStaleEnd = replay(3)
        assertEquals(atStaleEnd, beyondStaleEnd)
        assertEquals(TextFieldValue("\rn\r\n", TextRange(3), TextRange(1, 2)), atStaleEnd.second)
    }

    @Test fun composingReplacementMapsAnExistingRegionAndCursorOutsideTheInsertedText() {
        val send = beforeImeReset("a\r\nbcd", 3)
        send(backspace)
        // Stale buffer "a\rbcd": select "bc" for composition; no text changed yet.
        val region = send(SetComposingRegionCommand(2, 4))
        assertEquals(TextRange(1, 3), region.composition)
        assertEquals(TextFieldValue("a🚀d", TextRange(4), TextRange(1, 3)),
            send(SetComposingTextCommand("🚀", 2)))
        assertEquals(TextFieldValue("aZd", TextRange(0)), send(CommitTextCommand("Z", -1)))
    }

    @Test fun verifiedSelectedCompositionReplaysButOpaqueComposingBatchesPassThrough() {
        val initial = TextFieldValue("a\r\nb", TextRange(3))
        val ime = EditProcessor()
        fun stale(): StudioCodeEdits {
            ime.reset(initial, null)
            return StudioCodeEdits(initial).also { it.apply(ime.apply(listOf(backspace))) }
        }
        val edits = stale()
        edits.apply(ime.apply(listOf(SetSelectionCommand(0, 1))))
        val selected = ime.apply(listOf(SetComposingTextCommand("x", 1)))
        assertEquals(TextFieldValue("xb", TextRange(1), TextRange(0, 1)), edits.apply(selected))

        // Another visible range changed in this callback, not the verified old caret.
        val batchEdits = stale()
        val opaque = ime.apply(listOf(SetSelectionCommand(0, 1), SetComposingTextCommand("x", 1)))
        assertSame(opaque, batchEdits.apply(opaque))

        // A composing region that itself contains the residual CR is not a verbatim old span.
        val crossing = stale()
        crossing.apply(ime.apply(listOf(SetComposingRegionCommand(0, 2))))
        val replaced = ime.apply(listOf(SetComposingTextCommand("Q", 1)))
        assertSame(replaced, crossing.apply(replaced))

        // A single callback cannot distinguish Backspace + x from replacing a selected LF.
        val insert = CommitTextCommand("x", 1)
        ime.reset(initial, null)
        val batched = ime.apply(listOf(backspace, insert))
        ime.reset(initial, null)
        assertEquals(ime.apply(listOf(SetSelectionCommand(2, 3), insert)), batched)
        assertSame(batched, StudioCodeEdits(initial).apply(batched))
    }

    @Test fun unrelatedEditsSelectionsAndImeCompositionPassThrough() {
        fun unchanged(previous: TextFieldValue, next: TextFieldValue) =
            assertSame(next, preserveCodeLineBreaks(previous, next))
        val pair = TextFieldValue("a\r\nb", TextRange(3))
        val split = TextFieldValue("a\rb", TextRange(2))
        unchanged(pair, pair.copy(selection = TextRange(1)))
        unchanged(pair.copy(selection = TextRange(2)), split)
        unchanged(pair.copy(selection = TextRange(3, 2)), split)
        unchanged(pair, split.copy(selection = TextRange(2, 3)))
        unchanged(pair.copy(composition = TextRange(0, 1)), split)
        unchanged(pair, split.copy(composition = TextRange(0, 1)))
        unchanged(pair, TextFieldValue("ab", TextRange(1)))
        val joined = pair.copy(selection = TextRange(2))
        unchanged(TextFieldValue("a\rxy\nb", TextRange(2, 4)), joined)
        for (removed in listOf("x\ny", "x\ry", "x\r\ny")) {
            unchanged(TextFieldValue("a\r$removed\nb", TextRange(2 + removed.length)), joined)
        }
        unchanged(pair, TextFieldValue("x\rb", TextRange(2)))
        unchanged(split, TextFieldValue("x\r\nb", TextRange(3)))
        unchanged(split, TextFieldValue("a\r\npasted\nb", TextRange(10)))
    }

    @Test fun outdentKeepsEndInItsLineInEitherSelectionDirection() {
        val text = "header\n    A🚀\n    B\nfooter"
        val unindented = "header\nA🚀\nB\nfooter"
        val ranges = listOf(
            TextRange(11, 17) to TextRange(7, 11),
            TextRange(17, 11) to TextRange(11, 7),
        )
        for ((before, after) in ranges) {
            assertEquals(TextFieldValue(unindented, after), indentCode(TextFieldValue(text, before), remove = true))
        }
    }

    @Test fun outdentPreservesHalfOpenLineBoundaries() {
        val text = "    A\n    B"
        assertEquals(TextFieldValue("A\n    B", TextRange(0, 2)),
            indentCode(TextFieldValue(text, TextRange(4, 6)), remove = true))
        assertEquals(TextFieldValue("A\nB", TextRange(0, 2)),
            indentCode(TextFieldValue(text, TextRange(4, 10)), remove = true))
        assertEquals(TextFieldValue("A\nB", TextRange(0, 3)),
            indentCode(TextFieldValue(text, TextRange(4, 11)), remove = true))
    }

    @Test fun outdentCannotJoinSeparateCrAndLfAcrossABlankLine() {
        for (indent in listOf(" ", "    ", "\t")) {
            val text = "a\r$indent\nb"
            val expected = "a\r\r\nb"
            val next = text.indexOf('b')
            val ranges = listOf(
                TextRange(2, next) to TextRange(2, 4),
                TextRange(next, 2) to TextRange(4, 2),
                TextRange(2, next - 1) to TextRange(2),
                TextRange(0, next - 1) to TextRange(0, 2),
                TextRange(next - 1) to TextRange(2),
            )
            for ((before, after) in ranges) {
                val source = TextFieldValue(text, before)
                val edited = indentCode(source, remove = true)
                assertEquals(TextFieldValue(expected, after), edited)
                assertEquals(StudioCodePosition(2, 1), StudioCodeLines(edited.text).cursorAt(4))
                assertEquals(edited, indentCode(edited, remove = true))
            }
        }
    }

    @Test fun outdentCountsEachProtectedBreakAndLeavesOtherDelimitersAlone() {
        val text = "a\r\r    \n\nb\r\t\n    c\r\n    \n"
        val expected = "a\r\r\r\n\nb\r\r\nc\r\n\n"
        val edited = indentCode(TextFieldValue(text, TextRange(text.length, 0)), remove = true)
        assertEquals(TextFieldValue(expected, TextRange(expected.length, 0)), edited)
        assertEquals(StudioCodeLines(text).lineBreaks, StudioCodeLines(edited.text).lineBreaks)
    }

    @Test fun sparseIndexPreservesUtf16PositionsAtBlockAndNewlineBoundaries() {
        val testTexts = listOf("", "字🚀\r\n\r\n\n\tmore\r",
            ("x".repeat(511) + "\n").repeat(4), "x".repeat(510) + "🚀\r\n" + "\n".repeat(1024),
            "x".repeat(1930) + "终", "x".repeat(511) + "\r\n" + "y".repeat(510) + "\r🚀\r")
        for (text in testTexts) {
            val index = StudioCodeLines(text)
            val starts = listOf(0) + Regex("\\r\\n|\\r|\\n").findAll(text).map { it.range.last + 1 }.toList()
            assertEquals(starts.size - 1, index.lineBreaks)
            for (offset in 0..text.length) {
                val line = starts.indexOfLast { it <= offset }
                assertEquals(StudioCodePosition(line, offset - starts[line] + 1), index.cursorAt(offset))
            }
        }
    }

    @Test fun mixedLineEditsPreserveFileDelimitersAndHalfOpenSelections() {
        for (a in listOf("\r", "\n", "\r\n")) for (b in listOf("\r", "\n", "\r\n")) {
            val text = "first${a}    中🚀${b}\tlast\r"
            val middle = text.indexOf("    ")
            val last = text.indexOf('\t')
            for (range in listOf(TextRange(middle, last), TextRange(last, middle))) {
                val edited = indentCode(TextFieldValue(text, range), true)
                assertEquals("first${a}中🚀${b}\tlast\r", edited.text)
                assertEquals(if (range.reversed) TextRange(last - 4, middle) else TextRange(middle, last - 4), edited.selection)
            }
            // A collapsed selection at the start of the line after a trailing CR is editable too.
            val trailing = indentCode(TextFieldValue(text, TextRange(text.length)), false)
            assertEquals(text + "    ", trailing.text)
            assertEquals(TextRange(text.length + 4), trailing.selection)
        }
    }

    @Test fun loneCrDisplaysAsALineBreakWithoutChangingSourceOffsetsOrWrappedGutterLabels() {
        val source = "// comment\rval x\r\nnext\rlast"
        val display = "// comment\nval x\r\nnext\nlast"
        val index = StudioCodeLines(source)
        val highlight = studioCodeTransformation(Color.Blue, Color.Red, Color.Gray, false)
        for (transform in listOf(highlight, VisualTransformation.None)) {
            val view = index.forDisplay(source, transform).filter(AnnotatedString(source))
            assertEquals(display, view.text.text)
            for (offset in 0..source.length) {
                assertEquals(offset, view.offsetMapping.originalToTransformed(offset))
                assertEquals(offset, view.offsetMapping.transformedToOriginal(offset))
            }
        }
        val starts = intArrayOf(0, 3, 11, 18, 20, 23)
        val actual = buildList {
            forEachStudioGutterLabel(index, starts.size, 100, 0f, 10f, { it.toFloat() }, { starts[it] }) { n, y -> add(n to y) }
        }
        assertEquals(listOf(100 to 0f, 101 to 2f, 102 to 3f, 103 to 5f), actual)
        val standard = "first\r\nnext\n"
        assertSame(standard, StudioCodeLines(standard).text)
        assertSame(highlight, StudioCodeLines(standard).forDisplay(standard, highlight))
    }

    @Test fun gutterSkipsWrappedRowsButNumbersEmptyAndTrailingLines() {
        val text = "long line\r\n\n字🚀\n"
        val starts = intArrayOf(0, 2, 7, 11, 12, 15, text.length)
        val baselines = floatArrayOf(12f, 24f, 36f, 48f, 60f, 72f, 84f)
        val index = StudioCodeLines(text)
        fun actual(top: Float, bottom: Float) = buildList {
            forEachStudioGutterLabel(index, starts.size, 100, top, bottom, { baselines[it] }, { starts[it] }) { n, y ->
                add(n to y)
            }
        }
        for (top in -2..90) for (bottom in top..91 step 5) {
            val expected = buildList {
                var logical = 100
                for (i in starts.indices) {
                    if (baselines[i] > bottom) break
                    if (starts[i] > 0 && text[starts[i] - 1] != '\n') continue
                    if (baselines[i] >= top) add(logical to baselines[i])
                    logical++
                }
            }
            assertEquals("viewport $top–$bottom", expected, actual(top.toFloat(), bottom.toFloat()))
        }
        assertEquals(listOf(100 to 12f, 101 to 48f, 102 to 60f, 103 to 84f), actual(0f, 99f))
    }

    @Test fun bottomOfLargeGutterVisitsOnlyVisibleRowsPlusBinarySearch() {
        val index = StudioCodeLines("a\n".repeat(32_768))
        var baselines = 0
        var starts = 0
        val actual = buildList {
            forEachStudioGutterLabel(index, 32_769, 1, 32_760f, 32_768f,
                { baselines++; it.toFloat() }, { starts++; it * 2 }) { line, _ -> add(line) }
        }
        assertEquals((32_761..32_769).toList(), actual)
        assertTrue(baselines <= 26)
        assertEquals(9, starts)
    }

    @Test fun markupAndCodeColorsKeepOffsetsAndCutoff() {
        val code = "val name = \"🚀\" // guide\r\nfun q() = '字'"
        val markup = "<svg title=\"🚀\"><!-- note\nnext --></svg>"
        fun assertTokens(text: String, isMarkup: Boolean, expected: List<Pair<String, Color>>) {
            val annotated = highlightedCode(text, Color.Blue, Color.Red, Color.Gray, isMarkup)
            assertSame(text, annotated.text)
            assertEquals(expected, annotated.spanStyles.map { text.substring(it.start, it.end) to it.item.color })
        }
        assertTokens(code, false, listOf("val" to Color.Blue, "\"🚀\"" to Color.Red, "// guide\r" to Color.Gray,
            "fun" to Color.Blue, "'字'" to Color.Red))
        assertTokens(markup, true, listOf("<svg" to Color.Blue, "\"🚀\"" to Color.Red,
            "<!-- note\nnext -->" to Color.Gray, "</svg" to Color.Blue))
        assertEquals(1, highlightedCode("val " + "x".repeat(65_532), Color.Blue, Color.Red, Color.Gray).spanStyles.size)
        assertTrue(highlightedCode("val " + "x".repeat(65_533), Color.Blue, Color.Red, Color.Gray).spanStyles.isEmpty())
    }

    @Test fun transformationReusesCurrentTextButNotAnEditedOrLargeDocument() {
        val transform = studioCodeTransformation(Color.Blue, Color.Red, Color.Gray, markup = false)
        val text = AnnotatedString("val editable = 42")
        val original = transform.filter(text)
        assertSame(original, transform.filter(text))
        assertEquals(text.length, original.offsetMapping.transformedToOriginal(text.length))
        val edited = transform.filter(AnnotatedString("var editable = 7"))
        assertNotSame(original, edited)
        assertEquals("var editable = 7", edited.text.text)
        val long = AnnotatedString("var " + "x".repeat(65_537))
        val longView = transform.filter(long)
        assertTrue(longView.text.spanStyles.isEmpty())
        assertNotSame(longView, transform.filter(long))
        assertNotSame(original, transform.filter(text))
    }
}
