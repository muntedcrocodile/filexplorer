// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.view.inputmethod.InputConnection
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class BudgetInputConnectionTest {
    @Test fun commitCannotDeleteCompositionOnAnotherLineBeforeRefusedInsertion() {
        val budget = EditBudget(64L shl 20)
        val original = "abc\n" + "x".repeat(budget.maxLine)
        val content = BoundedContent(original, budget) {}
        var range: Pair<Int, Int>? = null
        var caret = content.length
        val target = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(InputConnection::class.java)) { _, method, args ->
            when (method.name) {
                "setComposingRegion" -> range = args[0] as Int to (args[1] as Int)
                "commitText" -> {
                    val (start, end) = range!!
                    content.delete(start, end)
                    caret -= end - start
                    range = null
                    val position = content.indexer.getCharPosition(caret)
                    content.insert(position.line, position.column, args[0] as CharSequence)
                }
            }
            true
        } as InputConnection
        val ime: InputConnection = BudgetInputConnection(target, content, { true }, { caret to caret }, { range })
        assertTrue(ime.setComposingRegion(0, 3))
        assertFalse(ime.commitText("ok", 1))
        assertFalse(ime.commitText("ok", 1, null))
        assertEquals(original, content.toString())
        assertEquals(0 to 3, range)
        caret = 3
        assertFalse(ime.commitText("\n  ", 1))
        assertEquals(original, content.toString())
        assertTrue(ime.commitText("ok", 1))
        assertEquals("ok" + original.substring(3), content.toString())
    }

    @Test fun refusesBeforeImeCanDeleteOrChangeItsRange() {
        val budget = EditBudget(64L shl 20)
        val original = "a".repeat(budget.maxLine)
        val content = BoundedContent(original, budget) {}
        var range: Pair<Int, Int>? = null
        val delegated = mutableListOf<String>()
        val target = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(InputConnection::class.java)) { _, method, _ ->
            delegated.add(method.name)
            true
        } as InputConnection
        val ime: InputConnection = BudgetInputConnection(target, content, { true }, { 0 to 1 }, { range })
        assertFalse(ime.setComposingText("xx", 1))
        assertFalse(ime.setComposingText("xx", 1, null))
        range = 10 to 11
        assertFalse(ime.commitText("xx", 1))
        assertFalse(ime.commitText("xx", 1, null))
        assertFalse(ime.replaceText(1, 2, "xx", 1, null))
        assertEquals(10 to 11, range)
        assertEquals(original, content.toString())
        assertTrue(delegated.isEmpty())
        assertTrue(ime.setComposingText("x", 1))
        assertEquals(listOf("setComposingText"), delegated)
    }
}
