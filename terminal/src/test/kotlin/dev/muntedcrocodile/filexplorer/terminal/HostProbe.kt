// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** The Linux subreaper owns the process tree. The JVM owns its scratch directory. */
internal fun runProbe(dir: File, seconds: Long, vararg command: String) {
    val log = File(dir, "probe.log")
    val builder = ProcessBuilder("python3", "tools/host_probe.py", *command)
    builder.environment()["TMPDIR"] = dir.absolutePath
    val supervisor = builder.redirectErrorStream(true).redirectOutput(log).start()
    try {
        assertTrue("timeout: " + command.first(), supervisor.waitFor(seconds, TimeUnit.SECONDS))
        assertEquals(log.readText(), 0, supervisor.exitValue())
    } finally {
        if (supervisor.isAlive) {
            supervisor.destroy() // SIGTERM requests cleanup, including on interrupted waits.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var interrupted = false
            while (supervisor.isAlive && System.nanoTime() < deadline) {
                try {
                    supervisor.waitFor(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            check(!supervisor.isAlive && supervisor.exitValue() in listOf(0, 124)) { "Probe cleanup failed" }
        }
    }
}
