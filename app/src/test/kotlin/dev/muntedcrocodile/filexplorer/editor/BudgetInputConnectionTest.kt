// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.view.inputmethod.InputConnection
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class BudgetInputConnectionTest {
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
