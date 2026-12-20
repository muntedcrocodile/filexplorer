// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run the production JNI entry points in a disposable JVM with an outer deadline. */
class PtyHostTest {
    @Test fun nativeStartupResizeCancellationAndReaping() {
        assumeTrue(File("/dev/ptmx").exists() && File("/proc/self/fd").isDirectory)
        val dir = Files.createTempDirectory("fx-pty").toFile()
        val jdk = File(checkNotNull(System.getProperty("java.home")))
        fun run(vararg args: String) {
            val log = File(dir, "log")
            val child = ProcessBuilder(*args).redirectErrorStream(true).redirectOutput(log).start()
            try {
                assertTrue("timeout: ${args.first()}", child.waitFor(60, TimeUnit.SECONDS))
                assertEquals(log.readText(), 0, child.exitValue())
            } finally {
                if (child.isAlive) child.destroyForcibly()
            }
        }
        try {
            run("cc", "-shared", "-fPIC", "-Wall", "-Wextra", "-Werror",
                "-I$jdk/include", "-I$jdk/include/linux", "src/main/cpp/pty.c",
                "-o", "$dir/libfilexplorer_pty.so")
            val cp = listOf(PtyProbe::class.java, Pty::class.java, Unit::class.java)
                .joinToString(File.pathSeparator) { File(checkNotNull(it.protectionDomain).codeSource.location.toURI()).path }
            run("python3", "-c", """
                import os, resource, sys
                soft, hard = resource.getrlimit(resource.RLIMIT_NOFILE)
                high = 70000 if hard >= 70001 else min(900, soft - 1)
                if high >= soft:
                    resource.setrlimit(resource.RLIMIT_NOFILE, (high + 1, hard))
                os.dup2(os.open('/dev/null', os.O_RDONLY), high, inheritable=True)
                resource.setrlimit(resource.RLIMIT_NOFILE, (min(512, high), hard))
                os.execv(sys.argv[1], sys.argv[1:] + [str(high)])
            """.trimIndent(), "$jdk/bin/java", "-XX:-MaxFDLimit", "-Djava.library.path=$dir",
                "-cp", cp, PtyProbe::class.java.name, dir.path)
        } finally {
            dir.deleteRecursively()
        }
    }
}

object PtyProbe {
    @JvmStatic fun main(args: Array<String>) {
        val dir = File(args[0])
        val high = args[1]
        check(File("/proc/self/fd/$high").exists())

        fun launch(script: String, cwd: String = dir.path, path: String = "/bin/sh",
                   sync: Boolean = false, natural: Boolean = false, timeout: Int = 5000, cancel: Boolean = false,
                   failure: String? = null, ready: (Int) -> Unit = {}): Int {
            val wake = Pty.wakeup()
            val fds = Pty.spawn(path, arrayOf("sh", "-c", script), arrayOf("PATH=/bin:/usr/bin"),
                cwd, 24, 80, sync, wake[0])
            try {
                if (cancel) Pty.close(wake[1])
                try {
                    Pty.awaitExec(fds[4], wake[0], timeout)
                    check(failure == null) { "Expected $failure" }
                    ready(fds[0])
                    if (natural) return Pty.waitFor(fds[1])
                } catch (e: IOException) {
                    check(failure != null && e.message.orEmpty().contains(failure)) { e.toString() }
                }
            } finally {
                if (!cancel) Pty.close(wake[1])
                for (fd in listOf(wake[0], fds[0], fds[2], fds[3], fds[4])) Pty.close(fd)
            }
            return Pty.waitFor(fds[1])
        }

        fun await(name: String): String {
            val file = File(dir, name)
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (System.nanoTime() < end) {
                if (file.exists() && file.length() > 0) return file.readText().trim()
                Thread.sleep(10)
            }
            error("No $name from child")
        }

        check(launch("exit 17", natural = true) == 17)
        launch(":", cwd = "$dir/missing", failure = "chdir")
        launch(":", path = "$dir/missing", failure = "execve")
        launch("sleep 30", timeout = 0, failure = "startup")
        launch("sleep 30", cancel = true, failure = "startup")
        val job = """
            set -m
            trap '' HUP
            test ! -e /proc/$$/fd/$high || exit 41
            test -p /proc/$$/fd/3 && test -p /proc/$$/fd/4 || exit 42
            stty size > initial
            while [ ! -f resized ]; do sleep 0.02; done
            stty size > size
            sleep 30 &
            echo $! > background
            sh -c 'echo $$ > foreground; exec sleep 30'
        """.trimIndent()
        val status = launch(job, sync = true) { master ->
            check(await("initial") == "24 80")
            Pty.resize(master, 32, 95)
            File(dir, "resized").createNewFile()
            check(await("size") == "32 95")
            await("foreground")
        }
        check(status == 137) { "Expected KILL, got $status" }
        for (name in listOf("foreground", "background")) {
            val pid = await(name)
            check(!File("/proc/$pid").exists()) { "unreaped $name job $pid" }
        }
    }
}
