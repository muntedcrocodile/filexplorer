// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class RepeatedMessageTest {
    @After fun clear() { AppState.toast = null }

    @Test fun theSameTextAgainCountsAsNewOnlyWhileItIsShown() {
        AppState.toast = null
        val before = AppState.toastRepeats
        AppState.show("changed")
        assertEquals(before, AppState.toastRepeats)
        AppState.show("changed")
        assertEquals(before + 1, AppState.toastRepeats)
        AppState.show("other")
        AppState.toast = null
        AppState.show("other")
        assertEquals(before + 1, AppState.toastRepeats)
        assertEquals("other", AppState.toast)
    }
}
