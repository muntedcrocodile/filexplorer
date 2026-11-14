// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

/** JNI bridge to a real pseudo-terminal (see src/main/cpp/pty.c). */
object Pty {
    init { System.loadLibrary("filexplorer_pty") }

    /** Returns [masterFd, pid, sideChannelFd (-1 when not requested)]. */
    @JvmStatic external fun spawn(
        path: String, argv: Array<String>, env: Array<String>, cwd: String,
        rows: Int, cols: Int, withSideChannel: Boolean,
    ): IntArray

    @JvmStatic external fun resize(fd: Int, rows: Int, cols: Int)
    @JvmStatic external fun waitFor(pid: Int): Int
    @JvmStatic external fun hangup(pid: Int)
    @JvmStatic external fun close(fd: Int)
    @JvmStatic external fun foregroundGroup(fd: Int): Int
}
