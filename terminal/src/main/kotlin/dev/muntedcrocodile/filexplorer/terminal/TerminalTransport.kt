// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

/**
 * A byte stream to whatever runs "behind" a terminal: a local PTY, or later an SSH
 * channel. Implementations must be thread safe; callbacks arrive on background threads.
 */
interface TerminalTransport {
    /**
     * Starts the transport with an initial window size. [onOutput] receives raw output
     * (the array may be reused after the callback returns). [onExit] is called exactly
     * once, after the last [onOutput], with the exit status (or a negative value when
     * the status is unknown, e.g. a failed start or a dropped connection).
     */
    fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit)

    /** Queues input for the remote side. Never blocks on the peer; ignored after close/exit. */
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size)

    fun resize(cols: Int, rows: Int)

    /** Terminates the session (hang-up) and releases resources. Idempotent. */
    fun close()
}
