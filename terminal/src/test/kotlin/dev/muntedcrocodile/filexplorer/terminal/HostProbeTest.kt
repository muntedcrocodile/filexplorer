// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.File
import java.nio.file.Files
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class HostProbeTest {
    @Test fun interruptReapsDetachedJobIgnoringHangupAndRemovesScratchDirectory() {
        assumeTrue(File("/proc/thread-self/children").canRead())
        val dir = Files.createTempDirectory("fx-cancel").toFile()
        val record = File(dir, "child")
        val attempt = FutureTask {
            try {
                runProbe(dir, 30, "python3", "-c", """
                    import os, signal, time, tempfile
                    if os.fork() == 0:
                        os.setsid()
                        signal.signal(signal.SIGHUP, signal.SIG_IGN)
                        scratch = tempfile.mkdtemp()
                        with open(os.path.join(os.environ['TMPDIR'], 'child'), 'w') as f:
                            print(os.getpid(), scratch, file=f)
                    time.sleep(60)
                """.trimIndent())
                false
            } catch (_: InterruptedException) {
                true
            } finally {
                check(dir.deleteRecursively())
            }
        }
        val worker = thread(isDaemon = true) { attempt.run() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val child = try {
            while (record.length() == 0L && System.nanoTime() < deadline) Thread.sleep(10)
            record.readText().trim().split(" ", limit = 2)
        } finally {
            worker.interrupt()
        }
        assertTrue(attempt.get(12, TimeUnit.SECONDS))
        assertFalse(File("/proc/" + child.first()).exists())
        assertFalse(File(child.last()).exists())
        assertFalse(dir.exists())
    }
}
