// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class ClipboardNoticeTest {
    @Test fun saysHowOften() {
        assertEquals("A program in the terminal changed the clipboard", clipboardNotice(1))
        assertEquals("Programs in the terminal changed the clipboard 12 times", clipboardNotice(12))
    }
}
