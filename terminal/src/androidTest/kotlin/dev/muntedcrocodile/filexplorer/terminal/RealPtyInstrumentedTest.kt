@file:Suppress("DEPRECATION")
package dev.muntedcrocodile.filexplorer.terminal

import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.ByteArrayOutputStream

/** Actual installed packaged executable/PTY under app identity. COMPILED ONLY; runtime gate unrun. */
class RealPtyInstrumentedTest : InstrumentationTestCase() {
    private val size = TerminalSize(80, 24, 640, 480)
    private class PackagedFixture(val handle: Long) : PtyTransport {
        val protocol = NativeProtocol()
        var nativePosition: NativePosition? = null
        var cwd: List<String>? = null
        var exitCode: Int? = null
        var eof = false
        private var pending = ByteArray(0)
        suspend fun control(kind: String, id: Long, body: String = "") = withContext(Dispatchers.IO) {
            NativeShell.write(handle, strictUtf8("$kind|$id|$body", 16384), true); Unit
        }
        suspend fun report(kind: String, id: Long): NativeFrame = withTimeout(8000) {
            while (true) {
                val bytes = withContext(Dispatchers.IO) { NativeShell.read(handle, true, 100) } ?: continue
                val frame = protocol.parse(bytes); protocol.commit(frame); nativePosition = frame.at
                if (frame.kind == "CWD" || frame.kind == "CWD_QUERY") cwd = frame.body.split(',')
                if (frame.kind == kind && frame.id == id) return@withTimeout frame
            }
            @Suppress("UNREACHABLE_CODE") error("Missing report")
        }
        override suspend fun read(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
            while (pending.isEmpty() && !eof) {
                val bytes = NativeShell.read(handle, false, 100) ?: continue
                if (bytes.isEmpty()) eof = true else pending = bytes
            }
            if (eof && pending.isEmpty()) return@withContext -1
            val n = minOf(buffer.size, pending.size); pending.copyInto(buffer, 0, 0, n); pending = pending.copyOfRange(n, pending.size); n
        }
        override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) { NativeShell.write(handle, bytes, false); Unit }
        override suspend fun resize(size: TerminalSize) = withContext(Dispatchers.IO) { NativeShell.resize(handle, size.rows, size.columns, size.pixelWidth, size.pixelHeight) }
        override suspend fun awaitExit(): Int = withContext(Dispatchers.IO) {
            while (exitCode == null) { val value = NativeShell.waitNoHang(handle); if (value != Int.MIN_VALUE) exitCode = value else delay(10) }
            exitCode!!
        }
        override suspend fun close() {
            // Test-only resource release after actual exit+EOF; never signal/inject into uncertain work.
            if (exitCode == null) return
            withTimeout(3000) { val buffer = ByteArray(4096); while (read(buffer) >= 0) Unit }
            withContext(Dispatchers.IO) { BoundedPtyFixture.closeExitedIo(handle) }
        }
    }
    private suspend fun open(): PackagedFixture {
        val context = instrumentation.targetContext
        val dir = java.io.File(context.applicationInfo.nativeLibraryDir).canonicalFile
        val executable = java.io.File(dir, "libfilexplorer_zsh.so").canonicalFile
        check(executable.parentFile == dir && executable.isFile && executable.canExecute() && !executable.canWrite())
        check(!executable.path.startsWith(context.filesDir.canonicalPath + "/"))
        val fixture = withContext(Dispatchers.IO) { PackagedFixture(NativeShell.open(strictUtf8(executable.path, 4095), strictUtf8(context.filesDir.canonicalPath, 4095), strictUtf8(context.filesDir.canonicalPath, 4095), strictUtf8(AuthoredTerminfo(context).prepare().toString(), 4095), size.rows, size.columns)) }
        check(fixture.report("READY", 0).body == "5.9.2-native7")
        fixture.control("SNAPSHOT", 900000000); fixture.report("CWD_QUERY", 900000000)
        check(fixture.cwd!![1] == "KNOWN")
        return fixture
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
    fun testPackagedShellControllingTtyStateRawEchoEofAndResize() = runBlocking {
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
    fun testNative7QueuedCdDoesNotStealBuiltinReadInput() = runBlocking {
        val transport = open()
        try {
            val at = transport.nativePosition!!; val cwd = transport.cwd!!
            transport.send("stty -echo; printf '\\nREADY\\n'\n")
            transport.until("\r\nREADY\r\n")
            transport.send("FX_KEEP=alive; printf 'READ_READY\\n'; IFS= read -r value; printf 'USER:%s\\n' \"\$value\"; printf 'OLD:%s\\n' \"\$PWD\"\n")
            transport.until("READ_READY\r\n")
            val body = "${at.owner.session.value},${at.owner.context},${at.owner.generation},${at.epoch},${at.sequence},${cwd[2]},${cwd[3]},2f"
            transport.control("CD_REQUEST", 1, body)
            transport.send("foreground-still-live\n")
            val user = transport.until("OLD:${instrumentation.targetContext.filesDir.canonicalPath}\r\n")
            assertTrue(user.contains("USER:foreground-still-live\r\n"))
            val outcome = transport.report("CD_RESULT", 1)
            assertTrue(outcome.body.startsWith("APPLIED,CD_APPLIED,"))
            transport.control("CD_ACK", 1, outcome.body); transport.report("CD_CONSUMED", 1)
            transport.send("printf 'KEEP:%s:%s\\n' \"\$FX_KEEP\" \"\$PWD\"\n")
            transport.until("KEEP:alive:/\r\n")
            transport.send("exit 0\n"); assertEquals(0, withTimeout(5000) { transport.awaitExit() })
        } finally { transport.close() }
    }
    /** Standalone test APK only: actual Application/kernel source, not a fabricated
     * Runtime root or a full-app graph seal. Retain before Native/FS; unknown/live
     * fixture custody is never reset/force-closed for another test. */
    private class StandaloneOwnerRoot {
        var opening:PrivateIoGateOpening?=null
        var gate:PrivateIoGate?=null
        var androidRoot:PrivateIoAndroidRootOpening?=null
        var member:PrivateIoMember?=null
        var lockOpening:PrivateIoFileOpening?=null
        var lock:PrivateIoFile?=null
        var terminalOpening:TerminalPrivateStoreOpening?=null
    }
    private suspend fun bindStandaloneOwnerIfNeeded(owner:LocalTerminalSessions){
        if(owner.inspectPrivateStores()!=null)return // actual App composition already owns it
        val application=instrumentation.targetContext.applicationContext as android.app.Application
        val info=application.applicationInfo
        val packageName=application.packageName;val uid=info.uid
        check(info.packageName==packageName&&uid==android.os.Process.myUid())
        val data=if(application.isDeviceProtectedStorage)checkNotNull(info.deviceProtectedDataDir)else checkNotNull(info.dataDir)
        val actual=StandaloneOwnerRoot().also{standaloneRoots+=it} // BEFORE Native/library/FS
        val gate=PrivateIoGate.open{actual.opening=it};actual.gate=gate
        val member=gate.enrollAndroidApplicationRoot(packageName,uid,data){actual.androidRoot=it};actual.member=member
        val lock=member.claimFile("terminal-instrumentation.owner",PrivateIoFilePurpose.OWNER_LOCK){actual.lockOpening=it};actual.lock=lock
        val binding=member.bindStore(lock,actual)
        owner.bindPrivateStores(application,gate,member,binding,actual,Path.of(data).resolve("no_backup")){actual.terminalOpening=it}
    }
    fun testSessionOwnerReattachesAndRejectsNonlocalContexts() = runBlocking {
        val context = instrumentation.targetContext
        val owner = LocalTerminalSessions.get(context)
        bindStandaloneOwnerIfNeeded(owner)
        val directory = Location.Local(AbsolutePath(context.filesDir.absolutePath))
        assertTrue(owner.availability(directory) is TerminalAvailability.Unavailable) // no structural probe masquerading as actual admission
        assertTrue(owner.availability(Location.Document("content://fixture/doc", "content://fixture/root")) is TerminalAvailability.Unavailable)
        assertTrue(owner.availability(Location.Archive(directory, "/")) is TerminalAvailability.Unavailable)
        assertTrue(owner.availability(Location.Local(AbsolutePath("/does-not-exist-filexplorer"))) is TerminalAvailability.Unavailable)
        val opened = owner.open(ShellBinding.Local(directory), size, TermuxEmulatorAdapter.TERM) as Outcome.Success
        val id = opened.value.id
        try {
            assertTrue(owner.availability(directory) is TerminalAvailability.Available)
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
            owner.release(id) // reference release preserves genuine input and retained engine
            assertSame(opened.value, (owner.reattach(id) as Outcome.Success).value)
            instrumentation.runOnMainSync { owner.engine(id)!!.send(TerminalInput.CommitText("exit")); owner.engine(id)!!.send(TerminalInput.Key(TerminalKey.ENTER)) }
            withTimeout(5000) { while (owner.retainedSessions().none { it.first == id && it.second is ShellSessionState.Exited }) delay(10) }
        } finally { /* No implicit fixture kill on failed/unknown ownership. */ }
        assertTrue(owner.reattach(id) is Outcome.Failed)
    }
    companion object { private val standaloneRoots=mutableListOf<StandaloneOwnerRoot>() }

}

/** Only this bounded test fixture invokes raw IO disposal; never a general session close. */
internal object BoundedPtyFixture { @JvmStatic external fun closeExitedIo(handle: Long) }
