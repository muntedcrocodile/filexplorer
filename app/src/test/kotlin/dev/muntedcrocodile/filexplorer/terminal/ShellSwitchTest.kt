// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.content.ContextWrapper
import dev.muntedcrocodile.filexplorer.terminal.ShellKind.ANDROID
import dev.muntedcrocodile.filexplorer.terminal.ShellKind.LINUX
import dev.muntedcrocodile.filexplorer.ui.Fx
import dev.muntedcrocodile.filexplorer.ui.TEXT_CONTRAST
import dev.muntedcrocodile.filexplorer.ui.assertContrast
import dev.muntedcrocodile.filexplorer.ui.plainSurfaces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellSwitchTest {
    @Test fun theKeyOfTheMenuShowsWhichShellIsChosen() {
        assertEquals(Fx.accentText, ANDROID.keyTint)
        assertEquals(LINUX.tint, LINUX.keyTint) // as on the Terminal button
        for (kind in ShellKind.entries) assertContrast(TEXT_CONTRAST, kind.label, kind.keyTint, plainSurfaces)
    }

    @Test fun rightIsAndroidAndLeftIsLinux() {
        assertEquals(ANDROID, swipeTarget(LINUX, 64f, 1000))
        assertEquals(LINUX, swipeTarget(ANDROID, -64f, 1000))
        assertNull(swipeTarget(ANDROID, 300f, 100))
        assertNull(swipeTarget(LINUX, -300f, 100))
    }

    @Test fun aShortSwipeCountsOnlyWhenItIsQuick() {
        assertNull(swipeTarget(ANDROID, -63f, 1000))
        assertEquals(LINUX, swipeTarget(ANDROID, -24f, 60))
        assertNull(swipeTarget(ANDROID, -24f, 61))
        assertNull(swipeTarget(ANDROID, -23f, 1))
        assertNull(swipeTarget(ANDROID, 0f, 0))
        // What the picture shows while the finger is still down.
        assertNull(swipeTarget(ANDROID, -63f, Long.MAX_VALUE))
        assertEquals(LINUX, swipeTarget(ANDROID, -64f, Long.MAX_VALUE))
    }

    @Test fun theMarkerGoesToTheOtherHalfWithTheSwipe() {
        assertEquals(0f, markerAt(ANDROID, 0f, 400f))
        assertEquals(1f, markerAt(LINUX, 0f, 400f))
        assertEquals(0.5f, markerAt(ANDROID, -100f, 400f))
        assertEquals(0.5f, markerAt(LINUX, 100f, 400f))
        assertEquals(0f, markerAt(ANDROID, 100f, 400f))
        assertEquals(1f, markerAt(LINUX, -100f, 400f))
        assertEquals(1f, markerAt(ANDROID, -400f, 400f))
    }

    @Test fun aSwipeFromTheEdgeIsTheSystemsBackGesture() {
        assertTrue(inBackArea(59f, 1000, 60, 80))
        assertFalse(inBackArea(60f, 1000, 60, 80))
        assertFalse(inBackArea(920f, 1000, 60, 80))
        assertTrue(inBackArea(921f, 1000, 60, 80))
        // With three buttons there is no such gesture.
        assertFalse(inBackArea(0f, 1000, 0, 0))
    }

    @Test fun choosingKeepsTheOtherShellAndStartsInItsFolder() {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val tab = "choose"
        try {
            val android = TerminalRegistry.getOrStart(context, tab, "/here")
            assertEquals(listOf("On screen", "Not started yet"), ShellKind.entries.map { TerminalRegistry.state(tab, it) })
            TerminalRegistry.choose(context, tab, LINUX, "/here")
            val linux = TerminalRegistry.get(tab)
            assertNotSame(android, linux)
            assertEquals(LINUX, TerminalRegistry.kind(tab))
            assertEquals(listOf("Still running", "On screen"), ShellKind.entries.map { TerminalRegistry.state(tab, it) })
            TerminalRegistry.choose(context, tab, ANDROID, "/elsewhere")
            assertSame(android, TerminalRegistry.get(tab))
            assertEquals(listOf(android, linux), TerminalRegistry.all(tab))
            TerminalRegistry.choose(context, tab, LINUX, "/here")
            TerminalRegistry.close(tab)
            // A pane that is drawn once more after this must not see another kind and start a shell of it.
            assertEquals(LINUX, TerminalRegistry.kind(tab))
            assertEquals(emptyList<LocalShellSession>(), TerminalRegistry.all(tab))
        } finally {
            TerminalRegistry.close(tab)
        }
    }

    @Test fun bothSignsAreEasyToSee() = ShellKind.entries.forEach { assertContrast(TEXT_CONTRAST, it.label, it.tint, plainSurfaces) }
}
