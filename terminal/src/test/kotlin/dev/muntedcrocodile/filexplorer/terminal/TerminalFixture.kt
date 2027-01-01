// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTestCase.MockTerminalOutput

/** An emulator that has shown [text]. */
internal fun newEmulator(
    columns: Int = 40, rows: Int = 8, text: String = "", history: Int = 200, output: MockTerminalOutput = MockTerminalOutput(),
) = TerminalEmulator(output, columns, rows, history, object : TerminalSessionClient {}).apply { show(text) }

internal fun TerminalEmulator.show(text: String) = text.toByteArray().let { append(it, it.size) }

/** A program that prints and ends when the test says so. */
internal class FakeTransport : TerminalTransport {
    private lateinit var onOutput: (ByteArray, Int) -> Unit
    lateinit var exit: (Int) -> Unit
    val input = mutableListOf<String>()
    val sizes = mutableListOf<Pair<Int, Int>>()
    override fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit) {
        this.onOutput = onOutput
        exit = onExit
    }
    override fun write(bytes: ByteArray, offset: Int, length: Int) { input += String(bytes, offset, length) }
    override fun resize(cols: Int, rows: Int) { sizes += cols to rows }
    override fun close() {}
    fun output(text: String) = text.toByteArray().let { onOutput(it, it.size) }
}
