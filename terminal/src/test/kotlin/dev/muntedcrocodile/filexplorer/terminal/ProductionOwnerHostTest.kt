package dev.muntedcrocodile.filexplorer.terminal

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors

/** Actual production Kotlin owner/JNI + source-built Linux zsh. NOT Android execution. */
class ProductionOwnerHostTest {
    private fun <T> success(outcome: Outcome<T>): T = (outcome as? Outcome.Success)?.value ?: error("Unexpected refusal: $outcome")
    private class Fixture : AutoCloseable {
        val root = Files.createTempDirectory("fx-real-owner-").toFile()
        val files = File(root, "家🙂\nhome").apply { mkdir() }
        val noBackup = File(root, "noBackup").apply { mkdir() }
        private val executor = Executors.newSingleThreadExecutor()
        val ui = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + ui)
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = files
            override fun getNoBackupFilesDir() = noBackup
            override fun getApplicationInfo() = ApplicationInfo().also { it.nativeLibraryDir = File(System.getProperty("filexplorer.host.fixture"), "installed-lib").path }
        }
        val owner = PackagedTerminalOwner(context, ui, scope, hostFixtureExecutable = { File(context.applicationInfo.nativeLibraryDir, "libfilexplorer_zsh.so") })
        override fun close() { scope.cancel(); ui.close(); executor.shutdownNow() }
    }
    private suspend fun until(test: suspend () -> Boolean) = withTimeout(8000) { while (!test()) delay(5) }
    private suspend fun Fixture.text(id: SessionId, expected: String) = until {
        withContext(ui) { owner.engine(id)!!.emulator.screen.screen.transcriptText.lineSequence().any { it == expected || expected.startsWith("READ:") && it.startsWith(expected) } }
    }
    private suspend fun Fixture.input(lease: SessionLease, text: String, origin: InputOrigin = InputOrigin.KEY) {
        val writer = success(owner.registerWriter(lease, origin))
        val intent = success(owner.beginInput(writer)); val ticket = success(owner.enqueueInput(intent, text.toByteArray()))
        assertEquals(InputWriteOutcome.Written, owner.flush(ticket)); success(owner.releaseWriter(writer))
    }
    private suspend fun Fixture.open(): Pair<SessionLease, TerminalSession> {
        val lease = success(owner.openLease(ShellBinding.Local(Location.Local(AbsolutePath(files.canonicalPath))), TerminalSize(80, 24, 0, 0)))
        return lease to success(owner.session(lease))
    }
    private suspend fun Fixture.finish(lease: SessionLease, session: TerminalSession) {
        input(lease, "exit\r"); until { owner.retainedSessions().any { it.first == session.id && it.second is ShellSessionState.Exited } }
        success(owner.release(lease))
    }
    @Test fun actualOwnerBootstrapCdStoreAndRegisteredEngineInput() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true")
        Fixture().use { f ->
            val (lease, session) = f.open(); val known = success(f.owner.latest(lease)); val directory = (known.address as AddressEvidence.Known).binding
            val unavailable = TerminalAvailability.Unavailable(ShellUnavailableReason.INTEGRATION_UNAVAILABLE, "bootstrap")
            val tab = TabState(TabId("actual"), NavigationState((directory as ShellBinding.Local).directory), terminal = unavailable)
            val token = success(f.owner.initialAttachment(tab.id, lease, tab.navigation.current))
            val ingress = TerminalNavigationIngress(f.owner, f.owner)
            val live = ingress.attached(tab, token).tab; assertTrue(live.shell is ShellSessionState.Live)
            assertEquals(ShellBoundary.BUSY, (live.shell as ShellSessionState.Live).boundary)
            assertTrue(f.owner.resolveInitial(object : InitialAttachmentToken {}, tab.id, tab.navigation.current) is Outcome.Failed)
            assertTrue(f.owner.resolveInitial(token, TabId("wrong"), tab.navigation.current) is Outcome.Failed)
            val seen = mutableListOf<OwnerEvent>()
            val observer = f.scope.launch { f.owner.observeOwner(lease, 0) { synchronized(seen) { seen.add(it) } } }
            f.input(lease, "FX_KEEP=alive; fx_keep(){ print -r -- FUNCTION_LIVE; }; printf 'READ_READY\\n'; IFS= read -r x; printf 'READ:%s:%s\\n' \"\$x\" \"\$PWD\"\r")
            f.text(session.id, "READ_READY")
            val observed = success(f.owner.latest(lease)); val target = File(f.files, "target").apply { mkdir() }
            val request = DirectoryRequestFacts(NavigationRequestId("real-cd"), success(f.owner.nextNativeId(lease)), observed.at, observed.address as AddressEvidence.Known, AbsolutePath(target.canonicalPath))
            val operation = success(f.owner.enqueue(lease, request))
            assertTrue(success(f.owner.resolve(operation)) !is DirectoryStatus.Final)
            f.input(lease, "literal \$(not-executed)\r", InputOrigin.PASTE)
            f.text(session.id, "READ:literal \$(not-executed)")
            until { success(f.owner.resolve(operation)) is DirectoryStatus.Final }
            val final = success(f.owner.resolve(operation)) as DirectoryStatus.Final
            assertEquals(DirectoryEffect.APPLIED, success(f.owner.resolve(final.receipt, request)).effect)
            assertTrue(f.owner.resolve(object : DirectoryReceiptToken {}, request) is Outcome.Failed)
            val commit = success(f.owner.directoryCommit(tab.id, operation))
            val pending = TabNavigation.request(live, request.navigation, Location.Local(request.target)).tab
            assertEquals(Location.Local(request.target), ingress.confirmed(pending, commit).tab.navigation.current)
            f.input(lease, "print -r -- \"KEEP:\$FX_KEEP\"; fx_keep\r")
            f.text(session.id, "KEEP:alive"); f.text(session.id, "FUNCTION_LIVE")
            // Genuine input after native CD can invalidate the old final as current commit authority.
            f.input(lease, "cd /; printf 'NEW_CWD\\n'\r"); f.text(session.id, "NEW_CWD")
            until { (success(f.owner.latest(lease)).address as? AddressEvidence.Known)?.logical?.value == "/" }
            assertTrue(f.owner.resolve(commit, tab.id, request.navigation) is Outcome.Failed)
            success(f.owner.consume(final.receipt)); until { f.owner.recoveryMetadata().any { it.key.endsWith(":${request.nativeId}") && it.consumed } }
            success(f.owner.retire(operation)); assertTrue(f.owner.resolve(final.receipt, request) is Outcome.Failed)
            assertTrue(f.owner.recoveryMetadata().any { it.stage == "RETIRED_FINAL" && it.receipt.startsWith("APPLIED,") })
            observer.cancelAndJoin(); f.finish(lease, session)
            assertTrue(f.owner.shutdownDisposition() is ReleaseDisposition.Held) // escaped-work metadata is not fabricated as dead
        }
    }
    @Test fun actualTwoHandlesOldIntentSurvivesRetainAndControlLossKeepsInputLive() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true")
        Fixture().use { f ->
            val (source, a) = f.open(); val (target, b) = f.open()
            val before = success(f.owner.latest(source)); val other = success(f.owner.latest(target))
            assertEquals(1, before.at.owner.context); assertEquals(1, other.at.owner.context); assertNotEquals(before.at.owner.session, other.at.owner.session)
            val writer = success(f.owner.registerWriter(source, InputOrigin.IME)); val n = success(f.owner.inputGeneration(source))
            val intent = success(f.owner.beginInput(writer)); assertEquals(n + 1, success(f.owner.inputGeneration(source)))
            val request = OwnerRequest(NavigationRequestId("retain"), success(f.owner.nextNativeId(source)), OwnerOperation.RETAIN, before.at, 77, before.address as AddressEvidence.Known)
            val op = success(f.owner.enqueueOwnership(source, request)); until { success(f.owner.resolve(op)) is OwnershipStatus.Final }
            val final = success(f.owner.resolve(op)) as OwnershipStatus.Final
            assertEquals(77, success(f.owner.latest(source)).at.owner.context)
            val ticket = success(f.owner.enqueueInput(intent, "printf 'ORIGINAL_PTY\\n'\r".toByteArray()))
            assertEquals(InputWriteOutcome.Written, f.owner.flush(ticket)); assertTrue(f.owner.flush(ticket) is InputWriteOutcome.Refused)
            f.text(a.id, "ORIGINAL_PTY"); assertFalse(withContext(f.ui) { f.owner.engine(b.id)!!.emulator.screen.screen.transcriptText.contains("ORIGINAL_PTY") })
            success(f.owner.consume(final.receipt)); until { f.owner.recoveryMetadata().any { it.key.endsWith(":${request.nativeId}") && it.consumed } }; success(f.owner.retire(op))
            success(f.owner.releaseWriter(writer))
            val obs = success(f.owner.latest(source)); f.input(source, "exec ")
            val cd = DirectoryRequestFacts(NavigationRequestId("unknown"), success(f.owner.nextNativeId(source)), obs.at, obs.address as AddressEvidence.Known, AbsolutePath("/"))
            val pending = success(f.owner.enqueue(source, cd)); until { success(f.owner.resolve(pending)) is DirectoryStatus.Queued }
            f.input(source, "/usr/bin/cat\r"); until { success(f.owner.resolve(pending)) is DirectoryStatus.Unknown }
            assertTrue(f.owner.retire(pending) is Outcome.Failed)
            f.input(source, "LIVE_AFTER_LOSS\r"); f.text(a.id, "LIVE_AFTER_LOSS")
            assertTrue(success(f.owner.release(source)) is ReleaseDisposition.Held)
            // Existing engine-owned writers remain pinned after lease release; explicit fixture-user EOF ends cat.
            withContext(f.ui) { assertTrue(f.owner.engine(a.id)!!.send(TerminalInput.CommitText("\u0004"))) }
            until { f.owner.retainedSessions().any { it.first == a.id && it.second is ShellSessionState.Exited } }
            f.finish(target, b)
        }
    }
    @Test fun actualRefreshOwnershipKindsBusyCancelAndPreEncodingFifo() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true")
        Fixture().use { f ->
            val (lease, session) = f.open()
            val writer = success(f.owner.registerWriter(lease, InputOrigin.PASTE))
            val first = success(f.owner.beginInput(writer)); val second = success(f.owner.beginInput(writer))
            val b = success(f.owner.enqueueInput(second, "printf 'ORDER_B\\n'\r".toByteArray()))
            val pending = f.scope.async { f.owner.flush(b) }
            assertNull(withTimeoutOrNull(40) { pending.await() })
            val a = success(f.owner.enqueueInput(first, "printf 'ORDER_A\\n'\r".toByteArray()))
            assertEquals(InputWriteOutcome.Written, f.owner.flush(a)); assertEquals(InputWriteOutcome.Written, pending.await())
            f.text(session.id, "ORDER_A"); f.text(session.id, "ORDER_B")
            assertTrue(withContext(f.ui) { val text = f.owner.engine(session.id)!!.emulator.screen.screen.transcriptText; text.indexOf("\nORDER_A\n") < text.indexOf("\nORDER_B\n") })
            success(f.owner.releaseWriter(writer))
            val original = success(f.owner.refresh(lease))
            val tab = TabId("stale-bootstrap")
            val attachment = success(f.owner.initialAttachment(tab, lease, (original.address as AddressEvidence.Known).binding.let { (it as ShellBinding.Local).directory }))
            suspend fun operation(kind: OwnerOperation, destination: Long): Pair<OwnerOperationToken, OwnershipStatus.Final> {
                val observation = success(f.owner.refresh(lease))
                val request = OwnerRequest(NavigationRequestId("kind-$destination"), success(f.owner.nextNativeId(lease)), kind, observation.at, destination, observation.address as AddressEvidence.Known)
                val token = success(f.owner.enqueueOwnership(lease, request)); until { success(f.owner.resolve(token)) is OwnershipStatus.Final }
                return token to (success(f.owner.resolve(token)) as OwnershipStatus.Final)
            }
            suspend fun consume(pair: Pair<OwnerOperationToken, OwnershipStatus.Final>) {
                success(f.owner.consume(pair.second.receipt))
                until { f.owner.recoveryMetadata().any { it.key.endsWith(":${pair.second.facts.request.nativeId}") && it.consumed } }
                success(f.owner.retire(pair.first))
            }
            val retained = operation(OwnerOperation.RETAIN, 77); assertEquals(OwnerRole.RETAINED, retained.second.facts.to!!.role); consume(retained)
            assertTrue(f.owner.resolveInitial(attachment, tab, (original.address as AddressEvidence.Known).binding.let { (it as ShellBinding.Local).directory }) is Outcome.Failed)
            val observed = success(f.owner.refresh(lease)); f.input(lease, "print -r -- BUSY:")
            val busy = OwnerRequest(NavigationRequestId("busy-rejoin"), success(f.owner.nextNativeId(lease)), OwnerOperation.REJOIN, observed.at, 78, observed.address as AddressEvidence.Known)
            val queued = success(f.owner.enqueueOwnership(lease, busy)); until { success(f.owner.resolve(queued)) is OwnershipStatus.Queued }
            success(f.owner.cancel(queued)); until { success(f.owner.resolve(queued)) is OwnershipStatus.Final }
            val cancelled = success(f.owner.resolve(queued)) as OwnershipStatus.Final
            assertEquals(OwnershipEffect.CANCELLED, cancelled.facts.outcome); consume(queued to cancelled)
            f.input(lease, "done\r"); f.text(session.id, "BUSY:done")
            consume(operation(OwnerOperation.REJOIN, 79)); consume(operation(OwnerOperation.ATTACH, 80)); consume(operation(OwnerOperation.DETACH, 81))
            assertEquals(OwnerRole.RETAINED, success(f.owner.latest(lease)).at.owner.role)
            f.finish(lease, session)
        }
    }
}
