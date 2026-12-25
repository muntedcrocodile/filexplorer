// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PromptGuardTest {
    /** Equal to every other prompt of the same name. */
    private data class Prompt(val name: String)

    private val guard = PromptGuard<Prompt>()
    private val given = mutableListOf<String>()

    private suspend fun read(prompt: Prompt) = guard.show(prompt, {}) {}
    private fun tap(prompt: Prompt, answer: String) = guard.answer(prompt) { given += answer }

    @Test fun secondHalfOfADoubleTapDoesNotAnswerTheNextPrompt() = runBlocking {
        val first = Prompt("first")
        val next = Prompt("next")
        read(first)
        assertTrue(tap(first, "yes"))
        // Before the dialog has caught up with the next prompt.
        assertFalse(tap(next, "yes"))
        val waited = CompletableDeferred<Unit>()
        val showing = launch(start = CoroutineStart.UNDISPATCHED) { guard.show(next, {}) { waited.await() } }
        assertFalse(tap(next, "yes"))
        // Nor does it answer the one before.
        assertFalse(tap(first, "again"))
        assertEquals(listOf("yes"), given)
        waited.complete(Unit)
        showing.join()
        // It can always be answered in the end.
        assertTrue(tap(next, "no"))
        assertEquals(listOf("yes", "no"), given)
    }

    @Test fun promptsAreToldApartByIdentity() = runBlocking {
        read(Prompt("same"))
        assertFalse(tap(Prompt("same"), "yes"))
        assertTrue(given.isEmpty())
    }

    @Test fun aCoveredPromptMustBeReadAgain() = runBlocking {
        val only = Prompt("only")
        read(only)
        guard.covered()
        assertFalse(tap(only, "yes"))
        read(only)
        assertTrue(tap(only, "yes"))
    }

    @Test fun anAnswerThatEndsNothingCanBeGivenAgain() = runBlocking {
        val only = Prompt("only")
        read(only)
        assertTrue(tap(only, "refused"))
        assertTrue(tap(only, "accepted"))
    }
}
