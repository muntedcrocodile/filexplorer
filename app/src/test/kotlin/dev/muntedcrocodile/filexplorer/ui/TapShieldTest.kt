// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TapShieldTest {
    private val shield = TapShield()

    private suspend fun lowerAtOnce() = shield.lower({}) {}
    private fun CoroutineScope.lowerAfter(waited: CompletableDeferred<Unit>) =
        launch(start = CoroutineStart.UNDISPATCHED) { shield.lower({}) { waited.await() } }

    @Test fun tapsAreHeldForAMomentAfterTheQuestionClosed() = runBlocking {
        assertFalse(shield.up)
        shield.opened()
        lowerAtOnce()
        assertTrue(shield.up)
        shield.closed()
        val waited = CompletableDeferred<Unit>()
        val lowering = lowerAfter(waited)
        assertTrue(shield.up)
        waited.complete(Unit)
        lowering.join()
        assertFalse(shield.up)
    }

    @Test fun theNextQuestionKeepsTheShieldUp() = runBlocking {
        shield.opened()
        shield.closed()
        val waited = CompletableDeferred<Unit>()
        val lowering = lowerAfter(waited)
        shield.opened()
        waited.complete(Unit)
        lowering.join()
        assertTrue(shield.up)
        shield.closed()
        lowerAtOnce()
        assertFalse(shield.up)
    }

    @Test fun aQuestionUnderTheOneThatClosedKeepsTheShieldUp() = runBlocking {
        shield.opened()
        shield.opened()
        shield.closed()
        lowerAtOnce()
        assertTrue(shield.up)
        assertEquals(1, shield.questions)
    }
}
