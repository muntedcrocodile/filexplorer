// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

/** JNI bridge. Keep the cancellation pipe alive until all I/O has stopped. */
internal object Pty {
    init { System.loadLibrary("filexplorer_pty") }

    /** Returns master, supervisor pid, request/report pipes (-1 if disabled), startup socket. */
    @JvmStatic external fun spawn(
        path: String, argv: Array<String>, env: Array<String>, cwd: String,
        rows: Int, cols: Int, withSideChannel: Boolean, cancelFd: Int,
    ): IntArray

    @JvmStatic external fun wakeup(): IntArray
    /** Call before waitFor. EOF means an exec attempt without a reported error.
     * Death during exec can also close the socket. Only waitFor establishes exit status. */
    @JvmStatic external fun awaitExec(statusFd: Int, cancelFd: Int, timeoutMs: Int, guardian: Int)
    @JvmStatic external fun resize(fd: Int, rows: Int, cols: Int)
    @JvmStatic external fun waitFor(pid: Int): Int
    @JvmStatic external fun close(fd: Int)
}
