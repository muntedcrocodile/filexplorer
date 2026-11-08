@file:Suppress("DEPRECATION")
package dev.muntedcrocodile.filexplorer.terminal

import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.ByteArrayOutputStream

/** Run on app identity, not adb shell identity. Compiled here; run on a phone. */
class RealPtyInstrumentedTest : InstrumentationTestCase() {
    private val size = TerminalSize(80, 24, 640, 480)
    private suspend fun open(): LocalPtyTransport {
        val context = instrumentation.targetContext
        return LocalPtyTransport.open(context.filesDir.absolutePath, context.filesDir.absolutePath, context.cacheDir.absolutePath, size)
    }
    private suspend fun PtyTransport.send(text: String) = write(text.toByteArray())
    private suspend fun PtyTransport.until(token: String): String = withTimeout(10000) {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val n = read(buffer)
            check(n >= 0) { "PTY unexpectedly closed" }
            result.write(buffer, 0, n)
            if (result.toString("UTF-8").contains(token)) return@withTimeout result.toString("UTF-8")
            check(result.size() < 1024 * 1024) { "Unexpected unbounded PTY output" }
        }
        @Suppress("UNREACHABLE_CODE") ""
    }
    fun testSystemShellControllingTtyStateRawEchoEofAndResize() = runBlocking {
        val pty = open()
        try {
            pty.send("stty -echo; printf '\\nREADY\\n'\n")
            pty.until("\r\nREADY\r\n")
            pty.send("test -t 0 && test -t 1 && test -t 2 && test -r /dev/tty && printf 'TTY_OK\\n'\n")
            pty.until("TTY_OK\r\n")
            pty.send("FX_STATE=persistent\n")
            pty.send("printf 'STATE:%s\\n' \"\$FX_STATE\"\n")
            pty.until("STATE:persistent\r\n")
            pty.send("stty -icanon -echo min 1 time 0; printf 'RAW_READY\\n'; dd bs=1 count=1 2>/dev/null | od -An -tu1; stty sane; stty -echo; printf 'RAW_DONE\\n'\n")
            pty.until("RAW_READY\r\n")
            pty.write(byteArrayOf(81))
            assertTrue(pty.until("RAW_DONE\r\n").contains("81"))
            pty.send("printf 'SECRET_READY\\n'; read -r hidden; printf 'SECRET_LENGTH:%s\\n' \"\${#hidden}\"\n")
            pty.until("SECRET_READY\r\n")
            pty.send("never-echo-this\n")
            assertFalse(pty.until("SECRET_LENGTH:15\r\n").contains("never-echo-this"))
            pty.send("printf 'EOF_READY\\n'; read -r value; printf 'READ_STATUS:%s\\n' \"\$?\"\n")
            pty.until("EOF_READY\r\n")
            pty.write(byteArrayOf(4))
            pty.until("READ_STATUS:1\r\n")
            pty.resize(TerminalSize(101, 37, 808, 592))
            pty.send("stty size; printf 'SIZE_DONE\\n'\n")
            assertTrue(pty.until("SIZE_DONE\r\n").contains("37 101"))
            pty.send("exit 7\n")
            assertEquals(7, withTimeout(5000) { pty.awaitExit() })
        } finally { withContext(NonCancellable) { pty.close() } }
    }
    fun testSafeNavigationFailureDoesNotStealBuiltinReadInput() = runBlocking {
        val transport = open()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val session = LocalTerminalSession(transport, scope)
        val output = Channel<ByteArray>(16)
        val observer = scope.launch { session.observeOutput { output.send(it) } }
        suspend fun until(token: String): String = withTimeout(10000) {
            val data = ByteArrayOutputStream()
            while (true) {
                data.write(output.receive())
                if (data.toString("UTF-8").contains(token)) return@withTimeout data.toString("UTF-8")
            }
            @Suppress("UNREACHABLE_CODE") ""
        }
        try {
            session.writeInput("stty -echo; printf '\\nREADY\\n'\n".toByteArray())
            until("\r\nREADY\r\n")
            session.writeInput("printf 'READ_READY\\n'; read -r value; printf 'USER:%s\\n' \"\$value\"\n".toByteArray())
            until("READ_READY\r\n")
            val destination = Location.Local(AbsolutePath("/"))
            assertTrue(session.requestDirectory(NavigationRequestId("busy"), destination) is Outcome.Failed)
            assertTrue(session.requestSafeBoundary(NavigationRequestId("boundary")) is Outcome.Failed)
            session.writeInput("foreground-still-live\n".toByteArray())
            until("USER:foreground-still-live\r\n")
            session.writeInput("pwd; printf 'CWD_DONE\\n'\n".toByteArray())
            assertTrue(until("CWD_DONE\r\n").contains(instrumentation.targetContext.filesDir.absolutePath))
        } finally { session.close(); observer.cancelAndJoin(); scope.cancel() }
    }
    fun testSessionOwnerReattachesAndRejectsNonlocalContexts() = runBlocking {
        val context = instrumentation.targetContext
        val owner = LocalTerminalSessions.get(context)
        val directory = Location.Local(AbsolutePath(context.filesDir.absolutePath))
        assertTrue(owner.availability(directory) is TerminalAvailability.Available)
        assertTrue(owner.availability(Location.Document("content://fixture/doc", "content://fixture/root")) is TerminalAvailability.Unavailable)
        assertTrue(owner.availability(Location.Archive(directory, "/")) is TerminalAvailability.Unavailable)
        assertTrue(owner.availability(Location.Local(AbsolutePath("/does-not-exist-filexplorer"))) is TerminalAvailability.Unavailable)
        val opened = owner.open(ShellBinding.Local(directory), size, TermuxEmulatorAdapter.TERM) as Outcome.Success
        val id = opened.value.id
        try {
            assertSame(opened.value, (owner.reattach(id) as Outcome.Success).value)
            instrumentation.runOnMainSync {
                val engine = owner.engine(id)!!
                val first = FileXplorerTerminalView(context)
                first.bind(engine); first.unbind()
                val replacement = FileXplorerTerminalView(context)
                replacement.bind(owner.engine(id)!!)
                assertSame(engine, owner.engine(id))
                replacement.unbind()
            }
        } finally { owner.release(id) }
        assertTrue(owner.reattach(id) is Outcome.Failed)
    }
}
