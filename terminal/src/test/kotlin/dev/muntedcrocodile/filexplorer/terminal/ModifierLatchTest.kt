// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.terminal.ModifierLatch.State
import dev.muntedcrocodile.filexplorer.terminal.TerminalKeys.Extra
import org.junit.Assert.assertEquals
import org.junit.Test

class ModifierLatchTest {
    @Test fun tapAppliesToNextKeyOnly() {
        val m = ModifierLatch()
        var changes = 0
        m.addListener { changes++ }
        m.tap(Extra.CTRL)
        assertEquals(State.ONCE, m.ctrl)
        assertEquals(true to false, m.consume())
        assertEquals(State.OFF, m.ctrl)
        assertEquals(false to false, m.consume())
        assertEquals(2, changes)
    }

    @Test fun tapTwiceDisarms() {
        val m = ModifierLatch()
        m.tap(Extra.ALT); m.tap(Extra.ALT)
        assertEquals(false to false, m.consume())
    }

    @Test fun lockPersistsUntilToggledAndCombines() {
        val m = ModifierLatch()
        m.lock(Extra.CTRL)
        m.tap(Extra.ALT)
        assertEquals(true to true, m.consume())
        assertEquals(true to false, m.consume())
        assertEquals(State.LOCKED, m.ctrl)
        m.lock(Extra.CTRL)
        assertEquals(State.OFF, m.ctrl)
    }

    @Test fun nonModifierKeysAreIgnored() {
        val m = ModifierLatch()
        m.tap(Extra.ESC)
        assertEquals(State.OFF, m.ctrl)
        assertEquals(State.OFF, m.alt)
    }
}
