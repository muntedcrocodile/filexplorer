// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import android.content.ContextWrapper
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors

class InputCapacityHostTest {
    private fun <T> ok(result: Outcome<T>): T = (result as? Outcome.Success)?.value ?: error("$result")
    @Test fun rejectedEngineEncodingAbandonsOnlyUnencodedIntentAndFreshBytesFlow() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true")
        val root = Files.createTempDirectory("fx-input-capacity-").toFile()
        val files = File(root,"files").apply { mkdir() }; val backup = File(root,"noBackup").apply { mkdir() }
        val executor = Executors.newSingleThreadExecutor(); val ui = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob()+ui)
        val context = object:ContextWrapper(null) { override fun getFilesDir()=files;override fun getNoBackupFilesDir()=backup
            override fun getApplicationInfo()=android.content.pm.ApplicationInfo().also { it.nativeLibraryDir=File(System.getProperty("filexplorer.host.fixture"),"installed-lib").path }
        }
        val owner = PackagedTerminalOwner(context,ui,scope,hostFixtureExecutable={ File(System.getProperty("filexplorer.host.fixture"),"installed-lib/libfilexplorer_zsh.so") })
        val custody = HostPtyFixtureCustody(owner)
        try {
            val script = File(files,"consume.py")
            script.writeText("""import os,termios
old=termios.tcgetattr(0); raw=termios.tcgetattr(0); raw[3]&=~(termios.ECHO|termios.ICANON); termios.tcsetattr(0,termios.TCSANOW,raw)
try:
 print('CAPACITY_READY',flush=True)
 tail=b''
 while b'FRESH_FLOW' not in tail:
  tail=(tail+os.read(0,65536))[-65545:]
 print('FRESH_BYTES_RECEIVED',flush=True)
finally: termios.tcsetattr(0,termios.TCSANOW,old)
""")
            val lease=ok(owner.openLease(ShellBinding.Local(Location.Local(AbsolutePath(files.path))),TerminalSize(100,24,0,0)))
            custody.capture()
            val session=ok(owner.session(lease));val engine=withContext(ui){owner.engine(session.id)!!}
            suspend fun text(marker:String)=withTimeout(8000){while(!withContext(ui){engine.emulator.screen.screen.transcriptText.lineSequence().any{it==marker}})delay(2)}
            withContext(ui){assertTrue(engine.send(TerminalInput.CommitText("/usr/bin/python3 '${script.path}'\r")))}
            text("CAPACITY_READY")
            val writer=ok(owner.registerWriter(lease,InputOrigin.PASTE))
            val tickets=(1..64).map { ok(owner.enqueueInput(ok(owner.beginInput(writer)),ByteArray(16384){'x'.code.toByte()})) }
            withContext(ui){
                engine.extraKey(ExtraKey.AltLatch)
                assertFalse(engine.send(TerminalInput.CommitText("z"))) // owner bytes full, engine queue empty
                assertTrue(engine.modifiers.alt);assertNotNull(engine.lastFailure)
                engine.extraKey(ExtraKey.AltLatch)
            }
            for(ticket in tickets) {
                // A short PTY write is UNKNOWN and not replayed. Either result frees its
                // admitted ticket; this test never assumes missing bytes were delivered.
                val result=owner.flush(ticket);assertTrue(result is InputWriteOutcome.Written || result is InputWriteOutcome.Unknown)
            }
            ok(owner.releaseWriter(writer))
            withContext(ui){assertTrue(engine.send(TerminalInput.CommitText("FRESH_FLOW")))}
            text("FRESH_BYTES_RECEIVED") // old bug: blocked forever behind lost unencoded intent
            withContext(ui){assertTrue(engine.send(TerminalInput.CommitText("exit\r")))}
            withTimeout(8000){while(owner.retainedSessions().none{it.first==session.id && it.second is ShellSessionState.Exited})delay(5)}
            ok(owner.release(lease)); Unit
        } finally {
            // Host-test custody only. Keep production IO/reaper alive until explicit fixture
            // termination/reap finishes, including deliberate old-code timeout experiments.
            try { withContext(NonCancellable + Dispatchers.IO) { terminateOwnedFixture(root); custody.close() } }
            finally { scope.cancel();ui.close();executor.shutdownNow() }
        }
    }
    private fun terminateOwnedFixture(root: File) {
        val directory = File(root,"files").canonicalFile.toPath()
        val script = directory.resolve("consume.py").toString()
        val jvm = ProcessHandle.current().pid()
        fun owned(): List<ProcessHandle> = ProcessHandle.allProcesses().use { processes ->
            processes.filter { process ->
                try {
                    val cwd = java.nio.file.Path.of("/proc",process.pid().toString(),"cwd").toRealPath()
                    val args = process.info().arguments().orElse(emptyArray())
                    cwd == directory && (process.parent().map { it.pid() == jvm }.orElse(false) || args.contains(script))
                } catch (_: Exception) { false }
            }.toList()
        }
        val selected = owned()
        val direct = selected.filter { it.parent().map { p -> p.pid()==jvm }.orElse(false) }
        val children = selected.filterNot { it in direct }
        fun finish(processes: List<ProcessHandle>) {
            processes.forEach { if (it.isAlive) it.destroy() }
            val deadline=System.nanoTime()+500_000_000L
            while(processes.any { it.isAlive } && System.nanoTime()<deadline) Thread.sleep(5)
            processes.forEach { if (it.isAlive) it.destroyForcibly() }
        }
        finish(children); finish(direct)
        // Native owner waitNoHang reaps its direct child; do not cancel that worker first.
        val deadline=System.nanoTime()+2_000_000_000L
        while(direct.any { it.isAlive } && System.nanoTime()<deadline) Thread.sleep(5)
        check(direct.none { it.isAlive } && owned().isEmpty()) { "Exact input-capacity fixture child/reap still held" }
    }
}
