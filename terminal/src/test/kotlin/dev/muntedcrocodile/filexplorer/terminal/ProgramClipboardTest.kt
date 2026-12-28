// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

/** Programs change the clipboard with OSC 52, but only where the user sees it, and can never read it. */
class ProgramClipboardTest {
    private var onScreen = true
    private var clipboard = "the user's own text"
    private val told = mutableListOf<Int>()
    private val later = ArrayDeque<Runnable>()
    private val programs = ProgramClipboard({ onScreen }, { clipboard = it }, { told.add(it) }, { task, _ -> later.addLast(task) })

    private val posted = ArrayDeque<Runnable>()
    private val answers = mutableListOf<String>()
    private lateinit var emit: (ByteArray, Int) -> Unit
    private val session = TerminalSession(60, 10).apply {
        post = { posted.addLast(it) }
        clock = { 0 }
        addListener(object : TerminalSession.Listener {
            override fun onCopyToClipboard(text: String) = programs.set(text)
        })
        attach(object : TerminalTransport {
            override fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit) {
                emit = onOutput
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { answers.add(String(bytes, offset, length)) }
            override fun resize(cols: Int, rows: Int) {}
            override fun close() {}
        })
    }

    private fun output(text: String) {
        text.toByteArray().let { emit(it, it.size) }
        while (posted.isNotEmpty()) posted.removeFirst().run()
    }
    private fun copy(text: String) = output("\u001b]52;c;" + Base64.getEncoder().encodeToString(text.toByteArray()) + "\u0007")
    private fun timePasses() = later.removeFirst().run()

    @Test fun theUserIsToldOfEachChange() {
        copy("one")
        assertEquals("one", clipboard)
        assertEquals(listOf(1), told)
        timePasses()
        copy("two")
        assertEquals("two", clipboard)
        assertEquals(listOf(1, 1), told)
    }

    @Test fun manyChangesMakeOneNoticeThatCounts() {
        repeat(500) { copy("text $it") }
        assertEquals("text 499", clipboard)
        assertEquals("only the first is told at once", listOf(1), told)
        assertEquals(1, later.size)
        timePasses()
        assertEquals("the others are not kept quiet", listOf(1, 500), told)
        timePasses()
        assertEquals(listOf(1, 500), told)
        assertTrue(later.isEmpty())
        copy("after a pause")
        assertEquals(listOf(1, 500, 1), told)
    }

    @Test fun aTerminalThatIsNotOnScreenChangesNothing() {
        onScreen = false
        copy("hidden")
        assertEquals("the user's own text", clipboard)
        assertEquals(emptyList<Int>(), told)
        onScreen = true
        output("shown again")
        assertEquals("nothing is kept for later", "the user's own text", clipboard)
    }

    @Test fun aRequestToReadGetsNoAnswerAndChangesNothing() {
        for (which in listOf("c", "p", "", "cs0")) for (end in listOf("\u0007", "\u001b\\")) output("\u001b]52;$which;?$end")
        assertEquals(emptyList<String>(), answers)
        assertEquals("the user's own text", clipboard)
        assertEquals(emptyList<Int>(), told)
    }
}
