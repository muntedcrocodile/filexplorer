// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/** Does what a terminal needs before the user opens one, so that its prompt appears sooner. */
internal object ShellWarmUp {
    fun start(context: Context) {
        val app = context.applicationContext
        thread(name = "shell-warm-up", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            for (shell in listOf(LocalShell.Fish, Linux.Fish)) try {
                if (!shell.ready(app)) {
                    // Not again behind the user's back.
                    if (Linux.files(app).wasRemoved) continue
                    shell.makeReady(app)
                }
                shell.prepare(app)
            } catch (e: IOException) {
                // The terminal tries again and shows the reason.
                Log.w("FXTerminal", "${shell.name} could not be prepared: ${e.message}")
            }
            // Reading the programs once brings them into memory, where the first start finds them.
            val buffer = ByteArray(1 shl 18)
            for (name in listOf("fish", "atuin", "proot", "proot_loader")) try {
                File(app.applicationInfo.nativeLibraryDir, "libfilexplorer_$name.so").inputStream().use { while (it.read(buffer) >= 0) Unit }
            } catch (_: IOException) {
                // Only a matter of speed.
            }
        }
    }
}
