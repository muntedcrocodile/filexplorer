// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import io.github.rosemoe.sora.widget.SoraConnectionFixture
import io.github.rosemoe.sora.widget.compositionBounds
import org.junit.Assert.*
import org.junit.Test

class BudgetInputConnectionTest {
    private val budget = EditBudget(64L shl 20)
    private val full = "x".repeat(budget.maxLine)

    @Test fun commitCannotDeleteCompositionOnAnotherLineBeforeRefusedInsertion() {
        val original = "abc\n$full"
        val content = BoundedContent(original, budget) {}
        val editor = SoraConnectionFixture.create()
        val ime = editor.connect(content)
        assertTrue(ime.setSelection(content.length, content.length))
        assertTrue(ime.setComposingRegion(0, 3))
        assertFalse(ime.commitText("ok", 1))
        assertFalse(ime.commitText("ok", 1, null))
        assertEquals(original, content.toString())
        assertEquals(0 to 3, editor.compositionBounds())
        assertTrue(ime.setSelection(3, 3))
        assertFalse(ime.commitText("\n  ", 1))
        assertTrue(ime.commitText("ok", 1))
        assertEquals("ok\n$full", content.toString())
    }

    @Test fun suggestionCommitWithCaretInsideCompositionReplacesTheWord() {
        val content = BoundedContent("hello wrld", budget) {}
        val editor = SoraConnectionFixture.create()
        val ime = editor.connect(content)
        assertTrue(ime.setSelection(8, 8))
        assertTrue(ime.setComposingRegion(6, 10))
        assertTrue(ime.commitText("world", 1))
        assertEquals("hello world", content.toString())
        assertNull(editor.compositionBounds())
        assertEquals(11 to 11, editor.cursor.left to editor.cursor.right)
    }

    @Test fun overBudgetSuggestionCommitInsideCompositionLeavesTextIntact() {
        val original = full.dropLast(4) + "wrld"
        val content = BoundedContent(original, budget) {}
        val editor = SoraConnectionFixture.create()
        val ime = editor.connect(content)
        val word = original.length - 4
        assertTrue(ime.setSelection(word + 2, word + 2))
        assertTrue(ime.setComposingRegion(word, original.length))
        assertFalse(ime.commitText("world", 1))
        assertFalse(ime.commitText("world", 1, null))
        assertEquals(original, content.toString())
        assertEquals(word to original.length, editor.compositionBounds())
        assertEquals(word + 2, editor.cursor.left)
        assertTrue(ime.commitText("word", 1))
        assertEquals(full.dropLast(4) + "word", content.toString())
    }

    @Test fun selectedOrComposingTextStaysIntactAtBudgetLimit() {
        val content = BoundedContent(full, budget) {}
        val editor = SoraConnectionFixture.create()
        val ime = editor.connect(content)
        assertTrue(ime.setSelection(0, 1))
        assertFalse(ime.setComposingText("xx", 1))
        assertFalse(ime.setComposingText("xx", 1, null))
        assertTrue(ime.setComposingRegion(10, 11))
        assertFalse(ime.replaceText(1, 2, "xx", 1, null))
        assertEquals(10 to 11, editor.compositionBounds())
        assertEquals(full, content.toString())
        assertTrue(ime.replaceText(2, 1, "z", 0, null))
        assertEquals("xz" + full.drop(2), content.toString())
        assertEquals(1, editor.cursor.left)
        assertNull(editor.compositionBounds())
    }

    @Test fun pasteDuringCompositionChecksTheWholeEditBeforeCallingSora() {
        val content = BoundedContent(full, budget) {}
        val editor = SoraConnectionFixture.create()
        val ime = editor.connect(content)
        assertTrue(ime.setSelection(1, 1))
        assertTrue(ime.setComposingRegion(0, 1))
        editor.pasteText("yz")
        assertEquals(full, content.toString())
        assertEquals(0 to 1, editor.compositionBounds())
        editor.pasteText("z")
        assertEquals("z" + full.drop(1), content.toString())
    }

    @Test fun deletingEitherHalfOfCrLfCannotJoinTwoFullLines() {
        val original = "$full\r\n$full"
        val content = BoundedContent(original, budget) {}
        val ime = SoraConnectionFixture.create().connect(content)
        assertTrue(ime.setSelection(full.length, full.length))
        assertFalse(ime.deleteSurroundingText(0, 1))
        content.delete(full.length + 1, full.length + 2)
        assertEquals(original, content.toString())
    }

    @Test fun backspaceDeletesTheSelectionThroughSora() {
        val content = BoundedContent("aX", budget) {}
        val editor = SoraConnectionFixture.create()
        val ime = editor.connect(content)
        assertTrue(ime.setSelection(1, 2))
        assertTrue(ime.deleteSurroundingText(1, 0))
        assertEquals("a", content.toString())
        assertEquals(1 to 1, editor.cursor.left to editor.cursor.right)
    }

    @Test fun backspaceRefusesSelectedNewlineThatWouldOverflowTheJoinedLine() {
        val original = "a\n$full"
        val content = BoundedContent(original, budget) {}
        val editor = SoraConnectionFixture.create()
        val ime = editor.connect(content)
        assertTrue(ime.setSelection(1, 2))
        assertFalse(ime.deleteSurroundingText(1, 0))
        assertFalse(ime.deleteSurroundingTextInCodePoints(1, 0))
        assertFalse(ime.deleteSurroundingText(2, 0))
        assertEquals(original, content.toString())
        assertEquals(1 to 2, editor.cursor.left to editor.cursor.right)
    }

    @Test fun neitherSurroundingDeletionLandsWhenSecondJoinExceedsLimit() {
        for (points in listOf(false, true)) {
            val original = "ab\n$full"
            val content = BoundedContent(original, budget) {}
            val editor = SoraConnectionFixture.create()
            val ime = editor.connect(content)
            assertTrue(ime.setSelection(2, 2))
            assertFalse(if (points) ime.deleteSurroundingTextInCodePoints(1, 1) else ime.deleteSurroundingText(1, 1))
            assertEquals(original, content.toString())
            assertEquals(2, editor.cursor.left)
            assertTrue(ime.deleteSurroundingText(2, 1))
            assertEquals(full, content.toString())
        }
    }

    @Test fun codePointDeletePreservesSelectionAndReplaceMovesRealCursor() {
        val content = BoundedContent("a🦀X🦀b", budget) {}
        val editor = SoraConnectionFixture.create()
        val ime = editor.connect(content)
        assertTrue(ime.setSelection(3, 4))
        assertTrue(ime.deleteSurroundingTextInCodePoints(1, 1))
        assertEquals("aXb", content.toString())
        assertTrue(ime.replaceText(1, 2, "123", 1, null))
        assertEquals("a123b", content.toString())
        assertEquals(4, editor.cursor.left)
    }
}
