// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SavedForTest {
    private val typed = with(savedFor<String>("tab a")) { SaverScope { true }.save(mutableStateOf("%H:%M")) }!!

    @Test fun typedTextComesBackForTheSameSubject() {
        assertEquals("%H:%M", savedFor<String>("tab a").restore(typed)?.value)
    }

    @Test fun anotherSubjectStartsOver() = assertNull(savedFor<String>("tab b").restore(typed))
}
