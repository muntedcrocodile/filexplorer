// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run the production JNI entry points in a disposable JVM with an outer deadline. */
class PtyHostTest {
    @Test fun hiddenChildrenGetIndependentGraceAndThrottledDiscoveryAlongsideStuckJobs() {
        assumeTrue(File("/proc/thread-self/children").canRead())
        val dir = Files.createTempDirectory("fx-guardian").toFile()
        val jdk = File(checkNotNull(System.getProperty("java.home")))
        try {
            runProbe(dir, 60, "cc", "-Wall", "-Wextra", "-Werror",
                "-I$jdk/include", "-I$jdk/include/linux", "src/test/cpp/guardian_test.c",
                "-Wl,--wrap=open,--wrap=syscall,--wrap=waitpid,--wrap=waitid,--wrap=kill,--wrap=clock_gettime,--wrap=poll",
                "-o", "$dir/guardian_test")
            runProbe(dir, 30, "$dir/guardian_test")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun nativeStartupResizeCancellationAndReaping() {
        assumeTrue(File("/proc/thread-self/children").canRead())
        assumeTrue(File("/dev/ptmx").exists() && File("/proc/self/fd").isDirectory)
        val dir = Files.createTempDirectory("fx-pty").toFile()
        val jdk = File(checkNotNull(System.getProperty("java.home")))
        fun run(vararg args: String) = runProbe(dir, 90, *args)
        try {
            run("cc", "-DFX_PTY_TEST", "-shared", "-fPIC", "-Wall", "-Wextra", "-Werror",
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
            """.trimIndent(), "$jdk/bin/java", "-Xcheck:jni", "-XX:-MaxFDLimit", "-Djava.library.path=$dir",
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
                   sync: Boolean = false, natural: Boolean = false, rows: Int = 24,
                   failure: String? = null, ready: (Int) -> Unit = {}): Int {
            val wake = Pty.wakeup()
            val fds = Pty.spawn(path, arrayOf("sh", "-c", script), arrayOf("PATH=/bin:/usr/bin"),
                cwd, rows, 80, sync, wake[0])
            var result = -1
            var reaped = false
            try {
                try {
                    Pty.awaitExec(fds[4], wake[0], 5000, fds[1])
                    check(failure == null) { "Expected $failure" }
                    ready(fds[0])
                    if (natural) {
                        result = Pty.waitFor(fds[1])
                        reaped = true
                    }
                } catch (e: IOException) {
                    check(failure != null && e.message.orEmpty().contains(failure)) { e.toString() }
                }
            } finally {
                Pty.close(wake[1])
                if (!reaped) result = Pty.waitFor(fds[1])
                for (fd in listOf(wake[0], fds[0], fds[2], fds[3], fds[4])) Pty.close(fd)
            }
            return result
        }

        fun stalledBootstrap(guardian: Boolean, cancel: Boolean) {
            val wake = Pty.wakeup()
            val fds = Pty.spawn("/bin/sh", arrayOf("sh", "-c", "exit 40"), emptyArray(),
                dir.path, if (guardian) 901 else 902, 80, true, wake[0])
            val pid = fds[1]
            val timeout = if (cancel) 15000 else if (guardian) 300 else 5000
            val attempt = FutureTask {
                try {
                    Pty.awaitExec(fds[4], wake[0], timeout, pid)
                    error("stalled bootstrap succeeded")
                } catch (e: IOException) {
                    e.message.orEmpty()
                }
            }
            var closed = false
            var stalled = ""
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            val waiter = thread(start = false, isDaemon = true) { attempt.run() }
            try {
                // The shell needs the release handshake. For a stalled guardian
                // we can observe SIGSTOP before even starting the timeout.
                if (!guardian) waiter.start()
                while (System.nanoTime() < end && !attempt.isDone) {
                    val target = if (guardian) pid.toString() else File("/proc/$pid/task/$pid/children").readText().trim()
                    if (target.isNotEmpty() && File("/proc/$target/status").readText().contains("State:\tT")) {
                        stalled = target
                        break
                    }
                    Thread.sleep(5)
                }
                check(stalled.isNotEmpty() && !attempt.isDone) { "No pending bootstrap (guardian=$guardian, cancel=$cancel)" }
                if (guardian) waiter.start()
                if (cancel) {
                    Pty.close(wake[1])
                    closed = true
                }
                val error = attempt.get(8, TimeUnit.SECONDS)
                check(error.contains(if (cancel) "canceled" else "timed out", ignoreCase = true)) { error }
            } finally {
                if (!closed) Pty.close(wake[1])
                if (waiter.state == Thread.State.NEW) waiter.start()
                waiter.join(8000)
                check(!waiter.isAlive)
                val result = Pty.waitFor(pid)
                for (fd in listOf(wake[0], fds[0], fds[2], fds[3], fds[4])) Pty.close(fd)
                check(result == 137 && !File("/proc/$pid").exists() && !File("/proc/$stalled").exists())
                check(System.nanoTime() < end)
            }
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

        check(launch("test ! -e /proc/$$/fd/3 && test ! -e /proc/$$/fd/4 && exit 17", natural = true) == 17)
        @Suppress("UNCHECKED_CAST")
        val bad = arrayOf("sh", null, "truncated") as Array<String>
        for (argsBad in listOf(true, false)) {
            val argv = if (argsBad) bad else arrayOf("sh")
            val env = if (argsBad) emptyArray() else bad
            val failure = runCatching { Pty.spawn("/bin/sh", argv, env, dir.path, 24, 80, true, -1) }
            check(failure.exceptionOrNull() is IOException)
        }
        launch(":", cwd = "$dir/missing", failure = "chdir")
        launch(":", path = "$dir/missing", sync = true, failure = "execve")
        for (guardian in listOf(true, false)) {
            stalledBootstrap(guardian, cancel = false)
            stalledBootstrap(guardian, cancel = true)
        }
        val trap = "trap 'echo hup >> signals' HUP; echo ready > armed; while :; do sleep 0.04; done"
        check(launch(trap) { await("armed") } == 137)
        check(await("signals") == "hup")
        // No task/children support and no visible PID listing. This adopted
        // process still has to receive HUP and be reaped after escalation.
        val orphan = """
            python3 -c '
            import ctypes, os, signal, time
            os.setsid()
            ctypes.CDLL(None).prctl(4, 0, 0, 0, 0)
            signal.signal(signal.SIGHUP, lambda *_: open("adopted-hup", "a").write("hup"))
            open("adopted", "w").write(str(os.getpid()))
            time.sleep(30)' &
            while [ ! -s adopted ]; do sleep 0.02; done
            exit 17
        """.trimIndent()
        check(launch(orphan, natural = true, rows = 903) == 17)
        check(await("adopted-hup") == "hup")
        check(!File("/proc/" + await("adopted")).exists())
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
