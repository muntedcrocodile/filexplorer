// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

/** JNI bridge to a real pseudo-terminal (see src/main/cpp/pty.c). */
object Pty {
    init { System.loadLibrary("filexplorer_pty") }

    /**
     * Forks [path] on a new PTY as a session leader with the PTY as its controlling terminal.
     *
     * Returns `[masterFd, pid, toShellFd, fromShellFd]`. When [withSideChannel] is true the
     * child receives fd 3 (read end of the app->shell pipe) and fd 4 (write end of the
     * shell->app pipe); the parent keeps `toShellFd`/`fromShellFd`. Otherwise both are -1.
     * All returned descriptors are close-on-exec in the app process.
     */
    @JvmStatic external fun spawn(
        path: String, argv: Array<String>, env: Array<String>, cwd: String,
        rows: Int, cols: Int, withSideChannel: Boolean,
    ): IntArray

    @JvmStatic external fun resize(fd: Int, rows: Int, cols: Int)

    /** Blocks until [pid] exits; returns its exit status, or 128 + signal number. */
    @JvmStatic external fun waitFor(pid: Int): Int

    /** SIGHUP to the session's process group. */
    @JvmStatic external fun hangup(pid: Int)

    /** Sends [signal] to the process group led by [pid]. */
    @JvmStatic external fun signalGroup(pid: Int, signal: Int)
    @JvmStatic external fun close(fd: Int)
    @JvmStatic external fun foregroundGroup(fd: Int): Int

    const val SIGKILL = 9
}
