// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.os.Process
import android.system.ErrnoException
import android.system.Os
import dev.muntedcrocodile.filexplorer.fs.deleteTree
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.concurrent.thread

/**
 * The local shells' temporary folder: one part for the Android and one for the Linux terminal, the
 * shared memory of Linux and PRoot's own files. It is cleared when the last shell and its jobs have
 * ended, and at the start of the app. Main thread only, where shells start too, so none can start
 * while the folder is moved away. A Linux shell is prepared on another thread, so it counts from
 * then on. The warm-up only makes empty folders, which the next shell makes again. Only the deleting runs in the background.
 */
internal class ShellTemp(
    private val cacheDir: File,
    /** Whether a program that a shell started may still run. Those of an earlier process can take a moment to end. */
    private val othersRun: () -> Boolean = ::otherProcesses,
    private val background: (() -> Unit) -> Unit = { thread(name = "fx-shell-temp", isDaemon = true) { it() } },
) {
    private var live = 0

    /** Takes the number of shells that run or are being prepared now. */
    fun running(shells: Int) {
        val ended = live > 0 && shells == 0
        live = shells
        if (ended) clear()
    }

    fun clear() {
        // Moving a link moves the link itself.
        if (!othersRun()) try {
            Files.move(folder(cacheDir).toPath(), File(cacheDir, OLD + UUID.randomUUID()).toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: IOException) {
            // Usually there is no folder yet. Otherwise the next time clears it.
        }
        // Includes what an interrupted clearing left.
        background { cacheDir.listFiles { file -> file.name.startsWith(OLD) }.orEmpty().forEach(::deleteTree) }
    }

    companion object {
        private const val OLD = "shell-tmp-old-"
        fun folder(cacheDir: File) = File(cacheDir, "shell-tmp")
        /** The TMPDIR of the Android terminal. */
        fun android(cacheDir: File) = File(folder(cacheDir), "android")
        /** The /tmp of Linux. */
        fun linux(cacheDir: File) = File(folder(cacheDir), "linux")
        /** The /dev/shm of Linux. */
        fun memory(cacheDir: File) = File(folder(cacheDir), "shm")
        fun proot(cacheDir: File) = File(folder(cacheDir), "proot")

        /** Android shows an app only its own processes. If that can't be read, assume that one runs. */
        private fun otherProcesses(): Boolean {
            val ids = File("/proc").list()?.mapNotNull(String::toIntOrNull) ?: return true
            return ids.any { id ->
                try {
                    id != Process.myPid() && Os.stat("/proc/$id").st_uid == Process.myUid()
                } catch (_: ErrnoException) {
                    false // ended meanwhile
                }
            }
        }
    }
}
