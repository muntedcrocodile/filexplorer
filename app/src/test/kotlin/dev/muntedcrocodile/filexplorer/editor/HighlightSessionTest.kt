// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import org.junit.Assert.*
import org.junit.Test
import dev.muntedcrocodile.filexplorer.assertCompileWithIcu
import java.util.concurrent.CancellationException

class HighlightSessionTest {
    @Test fun failureDisablesGrammarAndResetsStateOnce() {
        var calls = 0
        var warnings = 0
        val session = HighlightSession({ _, _ -> calls++; throw ExceptionInInitializerError() }) { warnings++ }
        repeat(100) {
            val line = session.line("/*", 1)
            assertEquals(0, line.endState)
            assertTrue(line.tokens.isEmpty())
        }
        assertEquals(1, calls)
        assertEquals(1, warnings)
    }

    @Test fun fatalAndCancellationFailuresEscape() {
        for (error in listOf(OutOfMemoryError(), StackOverflowError(), CancellationException())) {
            val session = HighlightSession({ _, _ -> throw error }) { fail("Unexpected fallback") }
            assertSame(error, assertThrows(error.javaClass) { session.line("", 0) })
        }
    }

    @Test fun allGrammarPatternsCompileWithIcu() = assertCompileWithIcu(SyntaxPattern.entries.map { it.source })
}
