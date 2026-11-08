package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class EmulatorAdapterTest {
    private val replies = ByteArrayOutputStream()
    private val emulator = TermuxEmulatorAdapter(TerminalSize(80, 24, 0, 0)) { replies.write(it) }
    private fun output(text: String) = emulator.acceptOutput(text.toByteArray())
    private fun input(event: TerminalInput): ByteArray = ByteArrayOutputStream().also { out -> emulator.handleInput(event) { out.write(it) } }.toByteArray()
    private fun text(event: TerminalInput) = input(event).toString(Charsets.UTF_8)

    @Test fun cursorAndPasteUseCurrentModes() {
        assertEquals("\u001b[A", text(TerminalInput.Key(TerminalKey.UP)))
        output("\u001b[?1h\u001b[?2004h")
        assertEquals("\u001bOA", text(TerminalInput.Key(TerminalKey.UP)))
        assertEquals("\u001b[1;5A", text(TerminalInput.Key(TerminalKey.UP, Modifiers(control = true))))
        assertEquals("\u001b[200~one\rtwo\u001b[201~", text(TerminalInput.Paste("one\ntwo")))
        // Bracketed paste terminators inside clipboard text cannot escape their envelope.
        assertEquals("\u001b[200~[201~\u001b[201~", text(TerminalInput.Paste("\u001b[201~")))
        output("\u001b[?1l\u001b[?2004l")
        assertEquals("\u001b[A", text(TerminalInput.Key(TerminalKey.UP)))
    }
    @Test fun compositionProducesNoInputOrEchoUntilCommit() {
        assertArrayEquals(byteArrayOf(), input(TerminalInput.Compose("に", 1, 1)))
        assertArrayEquals(byteArrayOf(), input(TerminalInput.Compose("日本🙂", 4, 4)))
        assertEquals("", emulator.screen.screen.transcriptText.trim())
        assertEquals("日本🙂", text(TerminalInput.CommitText("日本🙂")))
        assertNull(emulator.composition)
        assertEquals("", emulator.screen.screen.transcriptText.trim())
        assertArrayEquals(byteArrayOf(3), input(TerminalInput.CommitText("c", Modifiers(control = true))))
        assertArrayEquals(byteArrayOf(4), input(TerminalInput.CommitText("d", Modifiers(control = true))))
        assertArrayEquals(byteArrayOf(26), input(TerminalInput.CommitText("z", Modifiers(control = true))))
        assertEquals("\u001bx", text(TerminalInput.CommitText("x", Modifiers(alt = true))))
    }
    @Test fun alternateScreenQueriesAndResizeAreRealEmulatorState() {
        output("normal\u001b[?1049h\u001b[2J\u001b[HTUI")
        assertTrue(emulator.screen.isAlternateBufferActive)
        assertTrue(emulator.screen.screen.transcriptText.contains("TUI"))
        output("\u001b[6n")
        assertEquals("\u001b[1;4R", replies.toString("UTF-8"))
        output("\u001b[?1049l")
        assertFalse(emulator.screen.isAlternateBufferActive)
        assertTrue(emulator.screen.screen.transcriptText.contains("normal"))
        assertFalse(emulator.screen.screen.transcriptText.contains("TUI"))
        emulator.resize(TerminalSize(100, 30, 800, 600))
        assertEquals(100, emulator.screen.mColumns)
        assertEquals(30, emulator.screen.mRows)
    }
    @Test fun everyCoreExtraKeyHasEncoding() {
        for (row in terminalExtraKeyRows) for (key in row) when (key) {
            is ExtraKey.Key -> assertTrue(input(TerminalInput.Key(key.key)).isNotEmpty())
            is ExtraKey.Text -> assertEquals(key.text, text(TerminalInput.CommitText(key.text)))
            else -> Unit
        }
        assertEquals("\u001b[H", text(TerminalInput.Key(TerminalKey.HOME)))
        assertEquals("\u001b[F", text(TerminalInput.Key(TerminalKey.END)))
        assertEquals("\u001b[5~", text(TerminalInput.Key(TerminalKey.PAGE_UP)))
        assertEquals("\u001b[6~", text(TerminalInput.Key(TerminalKey.PAGE_DOWN)))
    }
}
