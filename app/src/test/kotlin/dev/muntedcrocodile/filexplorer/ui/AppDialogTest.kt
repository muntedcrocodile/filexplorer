// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.ScrollState
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDialogTest {
    /** Otherwise its buttons could be under the finger while its text is out of sight. */
    @Test fun aNewQuestionStartsAtTheTopAlsoDuringADrag() = runBlocking {
        val scroll = ScrollState(500)
        val drag = launch(start = CoroutineStart.UNDISPATCHED) { scroll.scroll(MutatePriority.UserInput) { awaitCancellation() } }
        ScrollingDialog(scroll, 100.dp).toTop()
        assertEquals(0, scroll.value)
        drag.join() // The drag was ended, so it cannot scroll back.
    }

    /** On its side, a phone of 360 dp keeps about 120 dp above the keyboard. */
    @Test fun theKeyboardTakesTheRoomOfADialog() {
        assertFalse(lowForText(360.dp, 1f))
        assertTrue(lowForText(360.dp, 1f, keyboard = 236.dp))
        assertFalse(lowForText(740.dp, 1f, keyboard = 300.dp))
    }

    @Test fun aListLeavesRoomToDragTheDialogBy() {
        for (height in listOf(240, 360, 412, 599)) assertTrue("$height", listHeight(height.dp) < height.dp * 0.4f)
    }
}
