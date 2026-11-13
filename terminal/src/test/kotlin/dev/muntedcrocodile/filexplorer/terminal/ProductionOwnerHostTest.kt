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
    private class Fixture(beforeWrite: (suspend () -> Unit)? = null) : AutoCloseable {
        val root = Files.createTempDirectory("fx-real-owner-").toFile()
        val files = File(root, "家🙂\nhome").apply { mkdir() }
        val noBackup = File(root, "no备份🙂Backup").apply { mkdir() }
        private val executor = Executors.newSingleThreadExecutor()
        val ui = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + ui)
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = files
            override fun getNoBackupFilesDir() = noBackup
            override fun getApplicationInfo() = ApplicationInfo().also { it.nativeLibraryDir = File(System.getProperty("filexplorer.host.fixture"), "installed-lib").path }
        }
        val owner = PackagedTerminalOwner(context, ui, scope, hostFixtureExecutable = { File(context.applicationInfo.nativeLibraryDir, "libfilexplorer_zsh.so") }, hostBeforeInputWrite = beforeWrite)
        val custody = HostPtyFixtureCustody(owner)
        override fun close() { try { custody.close() } finally { scope.cancel(); ui.close(); executor.shutdownNow() } }
    }
    private suspend fun until(test: suspend () -> Boolean) = withTimeout(8000) { while (!test()) delay(5) }
    private suspend fun Fixture.text(id: SessionId, expected: String) = until {
        withContext(ui) { owner.engine(id)!!.emulator.screen.screen.transcriptText.lineSequence().any { it == expected || expected.startsWith("READ:") && it.startsWith(expected) } }
    }
    private suspend fun Fixture.input(lease: SessionLease, text: String, origin: InputOrigin = InputOrigin.KEY) {
        custody.capture()
        val writer = success(owner.registerWriter(lease, origin))
        val intent = success(owner.beginInput(writer)); val ticket = success(owner.enqueueInput(intent, text.toByteArray()))
        assertEquals(InputWriteOutcome.Written, owner.flush(ticket)); success(owner.releaseWriter(writer))
    }
    private suspend fun Fixture.open(): Pair<SessionLease, TerminalSession> {
        val lease = success(owner.openLease(ShellBinding.Local(Location.Local(AbsolutePath(files.canonicalPath))), TerminalSize(80, 24, 0, 0)))
        custody.capture()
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
            success(f.owner.consume(final.receipt)); until { f.owner.recoveryMetadata().any { it.key=="${request.observed.owner.session.value}:${request.nativeId}" && it.consumed } }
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
            success(f.owner.consume(final.receipt)); until { f.owner.recoveryMetadata().any { it.key=="${request.expected.owner.session.value}:${request.nativeId}" && it.consumed } }; success(f.owner.retire(op))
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
                until { f.owner.recoveryMetadata().any { it.key=="${pair.second.facts.request.expected.owner.session.value}:${pair.second.facts.request.nativeId}" && it.consumed } }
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
    @Test fun actualWorkspaceQueuedCdShellOriginAndPolicyReopenPreserveSameSession() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true")
        Fixture().use { f ->
            val initial = File(f.files, "source").apply { mkdir() }
            val target = File(f.files, "target").apply { mkdir() }
            fun location(file: File) = Location.Local(AbsolutePath(file.canonicalPath))
            var denied: Location? = null
            var enumerations = 0
            val unsupported = java.lang.reflect.Proxy.newProxyInstance(FileWorkspace::class.java.classLoader, arrayOf(FileWorkspace::class.java)) { _, method, _ -> error("Unexpected ${method.name}") } as FileWorkspace
            val files = object : FileWorkspace by unsupported {
                fun entry(location: Location): DirectoryEntry {
                    val path = java.nio.file.Path.of((location as Location.Local).navigationPath.value)
                    val a = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
                    return DirectoryEntry(location, path.fileName.toString(), EntryMetadata(type = Metadata.Reported(if (a.isDirectory) EntryType.DIRECTORY else EntryType.REGULAR_FILE)),
                        ObjectEvidence(a.fileKey().toString(), a.lastModifiedTime().toString()))
                }
                override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = Outcome.Success(entry(location))
                override suspend fun parent(location: Location): Outcome<ParentNavigation> = Outcome.Success(ParentNavigation.Boundary(BoundaryKind.ACCESS_LIMIT, "Bounded fixture"))
                override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
                    enumerations++
                    if (location == denied) return Outcome.Failed(Failure(FailureCode.DENIED, "Fixture denies enumeration", location))
                    val dir = File((location as Location.Local).navigationPath.value)
                    emit(ListingEvent.Entries(dir.listFiles()!!.map { entry(location(it)) }))
                    return Outcome.Success(Unit)
                }
            }
            val driver = dev.muntedcrocodile.filexplorer.workspace.SameShellWorkspaceDriver(f.owner, f.owner::latest, f.owner::nextNativeId, f.owner::directoryCommit, f.owner::resumeAttachment)
            val store = File(f.noBackup, "workspace").toPath()
            var controller = success(dev.muntedcrocodile.filexplorer.workspace.WorkspaceController.open(files,
                dev.muntedcrocodile.filexplorer.workspace.FileWorkspaceStore(store), terminal = driver))
            val tab = success(controller.openTab(location(initial)))
            success(controller.enableTerminal(tab, TerminalSize(80,24,0,0)))
            val session = success(driver.sourceSession(tab)); val lease = success(f.owner.retainSurviving(session.id))
            f.input(lease, "FX_WORK=kept; fx_work(){ print -r -- FUNCTION_KEPT; }; print -r -- WORK_READ; IFS= read -r value; print -r -- READ:yes\r")
            f.text(session.id, "WORK_READ")
            val before = enumerations; denied = location(target)
            val task = success(controller.navigate(tab, location(target)))
            delay(50)
            assertEquals(location(initial), controller.state.value.tabs.single().state.navigation.current)
            assertEquals(before, enumerations)
            f.input(lease, "literal answer\r")
            f.text(session.id, "READ:yes")
            val result = withTimeout(8000) { task.await() }
            assertTrue(result.navigationCommitted)
            assertEquals(dev.muntedcrocodile.filexplorer.workspace.ListingStatus.DENIED, result.listing.status)
            assertEquals(location(target), controller.state.value.tabs.single().state.navigation.current)
            until { f.owner.recoveryMetadata().any { it.stage == "RETIRED_FINAL" } }
            f.input(lease, "print -r -- KEEP:\$FX_WORK; fx_work\r")
            f.text(session.id, "KEEP:kept"); f.text(session.id, "FUNCTION_KEPT")
            controller.shutdown()
            controller = success(dev.muntedcrocodile.filexplorer.workspace.WorkspaceController.open(files,
                dev.muntedcrocodile.filexplorer.workspace.FileWorkspaceStore(store), terminal = driver))
            assertNotNull(controller.state.value.tabs.single().heldTerminal)
            success(controller.enableTerminal(tab, TerminalSize(80,24,0,0)))
            assertEquals(session.id, success(driver.sourceSession(tab)).id)
            // Genuine shell-origin CWD is reported before builtin read completes.
            f.input(lease, "cd "+quote(initial.canonicalPath)+"; print -r -- ORIGIN_READ; read -r answer\r")
            f.text(session.id, "ORIGIN_READ")
            until { controller.state.value.tabs.single().state.navigation.current == location(initial) && controller.state.value.tabs.single().listing.status == dev.muntedcrocodile.filexplorer.workspace.ListingStatus.COMPLETE }
            f.input(lease, "continue\r")
            success(controller.closeTab(tab))
            assertTrue(controller.state.value.retainedTerminals.any { it.session == session.id })
            f.input(lease, "cd "+quote(target.canonicalPath)+"; print -r -- HELD_INPUT_LIVE\r"); f.text(session.id, "HELD_INPUT_LIVE")
            until { controller.state.value.retainedTerminals.any { it.session == session.id && it.binding == ShellBinding.Local(location(target)) } }
            controller.shutdown(); f.finish(lease, session)
        }
    }
    @Test fun actualAuthoredAndStandardNcursesTuiKeysResizeCprAndQueuedSameShellCd() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true" && (System.getProperty("filexplorer.host.fixture") ?: "").endsWith("interop-host"))
        Fixture().use { f ->
            val script = File(f.files, "interactive_curses.py")
            script.writeBytes(javaClass.getResourceAsStream("/terminfo/interactive_curses.py")!!.readBytes())
            for (mode in listOf("authored", "system")) {
                val (lease, session) = f.open()
                val target = File(f.files, "target-$mode").apply { mkdir() }
                f.input(lease, "/usr/bin/python3 " + quote(script.path) + " " + quote(f.files.path) + " $mode\r")
                until {
                    val failure=File(f.files,"$mode.failure");check(!failure.isFile) { failure.readText() }
                    File(f.files,"$mode.ready").isFile
                }
                until { withContext(f.ui) { f.owner.engine(session.id)!!.emulator.screen.let { it.isAlternateBufferActive && it.screen.getSelectedText(3,2,10,2)=="REAL_TUI" } } }
                withContext(f.ui) {
                    val e=f.owner.engine(session.id)!!;val screen=e.emulator.screen
                    assertEquals(6 to 8,screen.cursorRow to screen.cursorCol)
                    val style=screen.screen.getStyleAt(2,3)
                    assertEquals(196,com.termux.terminal.TextStyle.decodeForeColor(style));assertEquals(21,com.termux.terminal.TextStyle.decodeBackColor(style))
                    assertTrue(com.termux.terminal.TextStyle.decodeEffect(style) and com.termux.terminal.TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE != 0)
                    assertEquals("─",screen.screen.getSelectedText(3,4,3,4))
                }
                val observed=success(f.owner.latest(lease))
                val request=DirectoryRequestFacts(NavigationRequestId("curses-$mode"),success(f.owner.nextNativeId(lease)),observed.at,observed.address as AddressEvidence.Known,AbsolutePath(target.canonicalPath))
                val operation=success(f.owner.enqueue(lease,request))
                delay(50) // foreground wait need not read control until it returns; SENT is pending too
                assertTrue(success(f.owner.resolve(operation)).let { it is DirectoryStatus.Sent || it is DirectoryStatus.Queued })
                withContext(f.ui) {
                    val e=f.owner.engine(session.id)!!
                    for (key in listOf(TerminalKey.UP,TerminalKey.HOME,TerminalKey.END,TerminalKey.PAGE_UP,TerminalKey.PAGE_DOWN,TerminalKey.DELETE)) assertTrue(e.send(TerminalInput.Key(key)))
                    assertTrue(e.hardwareKey(android.view.KeyEvent.KEYCODE_F1,Modifiers(),false))
                    assertTrue(e.send(TerminalInput.CommitText("🙂")));assertTrue(e.send(TerminalInput.Paste("é")))
                }
                until { File(f.files,"$mode.keys").isFile }
                assertTrue(success(f.owner.resolve(operation)).let { it is DirectoryStatus.Sent || it is DirectoryStatus.Queued })
                withContext(f.ui) { f.owner.engine(session.id)!!.resize(TerminalSize(100,30,0,0)) }
                f.text(session.id,"TUI_DONE_$mode")
                until { success(f.owner.resolve(operation)) is DirectoryStatus.Final }
                val final=success(f.owner.resolve(operation)) as DirectoryStatus.Final
                assertEquals(DirectoryEffect.APPLIED,success(f.owner.resolve(final.receipt,request)).effect)
                val report=File(f.files,"$mode.json").readText()
                assertTrue(report.contains("\"term\": \"xterm-256color\""))
                assertTrue(report.contains(if(mode=="authored") "loaded_authored_capability_verified" else "loaded_system_capability_distinct"))
                assertTrue(report.contains("1b5b353b3652"));assertTrue(report.contains("[30, 100]"))
                // JSON-escaped newline/non-BMP spelling still records the actual unchanged cwd.
                assertTrue(report.contains("cwd_before"));assertTrue(report.contains("cwd_after"))
                withContext(f.ui) {
                    val screen=f.owner.engine(session.id)!!.emulator.screen
                    assertFalse(screen.isAlternateBufferActive);assertTrue(screen.screen.transcriptText.contains("MAIN_RESTORED"))
                }
                success(f.owner.consume(final.receipt));until { f.owner.recoveryMetadata().any { it.key=="${request.observed.owner.session.value}:${request.nativeId}" && it.consumed } };success(f.owner.retire(operation))
                f.finish(lease,session)
            }
        }
    }
    private fun quote(text: String) = "'" + text.replace("'", "'\"'\"'") + "'"

    @Test fun actualResumeAttachmentRejectsForeignChangedOwnerAndPendingAndInvalidatesOldToken() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true")
        Fixture().use { f ->
            val (lease, session) = f.open(); val location = Location.Local(AbsolutePath(f.files.canonicalPath)); val tab = TabId("resume")
            val old = success(f.owner.initialAttachment(tab, lease, location))
            assertTrue(f.owner.resumeAttachment(TabId("other"), lease, location) is Outcome.Failed)
            assertTrue(f.owner.resumeAttachment(tab, object:SessionLease{}, location) is Outcome.Failed)
            val resumed = success(f.owner.resumeAttachment(tab, lease, location))
            assertTrue(f.owner.resolveInitial(old, tab, location) is Outcome.Failed)
            success(f.owner.resolveInitial(resumed, tab, location))
            val obs = success(f.owner.latest(lease)); f.input(lease, "print -r -- PARTIAL:")
            val request = DirectoryRequestFacts(NavigationRequestId("pending-resume"),success(f.owner.nextNativeId(lease)),obs.at,obs.address as AddressEvidence.Known,AbsolutePath("/"))
            val op = success(f.owner.enqueue(lease, request))
            until { success(f.owner.resolve(op)) is DirectoryStatus.Queued }
            assertTrue(f.owner.resumeAttachment(tab,lease,location) is Outcome.Failed)
            success(f.owner.cancel(op));until { success(f.owner.resolve(op)) is DirectoryStatus.Final }
            val final = success(f.owner.resolve(op)) as DirectoryStatus.Final
            success(f.owner.consume(final.receipt));until { f.owner.recoveryMetadata().any { it.key=="${request.observed.owner.session.value}:${request.nativeId}" && it.consumed } };success(f.owner.retire(op))
            f.input(lease,"done\r");f.text(session.id,"PARTIAL:done")
            val observed=success(f.owner.refresh(lease))
            val retain=OwnerRequest(NavigationRequestId("changed-owner"),success(f.owner.nextNativeId(lease)),OwnerOperation.RETAIN,observed.at,77,observed.address as AddressEvidence.Known)
            val owned=success(f.owner.enqueueOwnership(lease,retain));until { success(f.owner.resolve(owned)) is OwnershipStatus.Final }
            assertTrue(f.owner.resumeAttachment(tab,lease,location) is Outcome.Failed)
            val retained=success(f.owner.resolve(owned)) as OwnershipStatus.Final
            success(f.owner.consume(retained.receipt));until { f.owner.recoveryMetadata().any { it.key=="${retain.expected.owner.session.value}:${retain.nativeId}" && it.consumed } };success(f.owner.retire(owned))
            val next=success(f.owner.refresh(lease))
            val rejoin=OwnerRequest(NavigationRequestId("changed-active-owner"),success(f.owner.nextNativeId(lease)),OwnerOperation.REJOIN,next.at,78,next.address as AddressEvidence.Known)
            val active=success(f.owner.enqueueOwnership(lease,rejoin));until { success(f.owner.resolve(active)) is OwnershipStatus.Final }
            val rejoined=success(f.owner.resolve(active)) as OwnershipStatus.Final
            success(f.owner.consume(rejoined.receipt));until { f.owner.recoveryMetadata().any { it.key=="${rejoin.expected.owner.session.value}:${rejoin.nativeId}" && it.consumed } };success(f.owner.retire(active))
            assertEquals(OwnerRole.ACTIVE,success(f.owner.latest(lease)).at.owner.role)
            assertTrue(f.owner.resumeAttachment(tab,lease,location) is Outcome.Failed) // new active generation is not old claim
            f.finish(lease,session)
        }
    }

    @Test fun actualDirectoryBarrierDrainsUnencodedQueuedAndInFlightPriorInputWithoutBlockingLaterIntent() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true")
        val block=java.util.concurrent.atomic.AtomicBoolean(false)
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        Fixture(beforeWrite={if(block.compareAndSet(true,false)){entered.complete(Unit);release.await()}}).use { f ->
            try {
                val (lease,session)=f.open();val target=File(f.files,"barrier-target").apply{mkdir()}
                val writer=success(f.owner.registerWriter(lease,InputOrigin.IME))
                val intent=success(f.owner.beginInput(writer));val observed=success(f.owner.latest(lease))
                val request=DirectoryRequestFacts(NavigationRequestId("barrier"),success(f.owner.nextNativeId(lease)),observed.at,observed.address as AddressEvidence.Known,AbsolutePath(target.path))
                val op=success(f.owner.enqueue(lease,request))
                delay(40);assertEquals(DirectoryStatus.Sent,success(f.owner.resolve(op)))
                // Actual authenticated native snapshot remains available while dispatch waits.
                assertEquals(observed.address,success(f.owner.refresh(lease)).address)
                val command="[[ \$PWD == "+quote(f.files.path)+" ]] && print -r -- PRIOR_INPUT_OLD_CWD\r"
                val ticket=success(f.owner.enqueueInput(intent,command.toByteArray()))
                block.set(true);val flushing=f.scope.async {f.owner.flush(ticket)}
                withTimeout(4000){entered.await()}
                assertTrue(f.owner.releaseWriter(writer) is Outcome.Failed) // removed maps still IN FLIGHT
                assertEquals(observed.address,success(f.owner.refresh(lease)).address)
                assertEquals(DirectoryStatus.Sent,success(f.owner.resolve(op)))
                val later=success(f.owner.beginInput(writer)) // after admission: must NOT reserve/freeze input
                release.complete(Unit);assertEquals(InputWriteOutcome.Written,flushing.await())
                f.text(session.id,"PRIOR_INPUT_OLD_CWD")
                until{success(f.owner.resolve(op)) is DirectoryStatus.Final}
                val final=success(f.owner.resolve(op)) as DirectoryStatus.Final;assertEquals(DirectoryEffect.APPLIED,final.facts.effect)
                val next="[[ \$PWD == "+quote(target.path)+" ]] && print -r -- LATER_INPUT_NEW_CWD\r"
                assertEquals(InputWriteOutcome.Written,f.owner.flush(success(f.owner.enqueueInput(later,next.toByteArray()))))
                f.text(session.id,"LATER_INPUT_NEW_CWD")
                success(f.owner.consume(final.receipt));until{f.owner.recoveryMetadata().any{it.key=="${request.observed.owner.session.value}:${request.nativeId}"&&it.consumed}};success(f.owner.retire(op))
                success(f.owner.releaseWriter(writer));f.finish(lease,session)
            } finally {release.complete(Unit)}
        }
    }
    @Test fun actualDirectoryBarrierLocalCancelAbandonAndLossNeverSendCancelAheadOfRequest() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true")
        Fixture().use { f ->
            val (lease,session)=f.open();val writer=success(f.owner.registerWriter(lease,InputOrigin.PASTE))
            val target=File(f.files,"cancel-target").apply{mkdir()}
            suspend fun enqueue(name:String):Pair<DirectoryOperationToken,DirectoryRequestFacts>{
                val o=success(f.owner.latest(lease));val r=DirectoryRequestFacts(NavigationRequestId(name),success(f.owner.nextNativeId(lease)),o.at,o.address as AddressEvidence.Known,AbsolutePath(target.path))
                return success(f.owner.enqueue(lease,r)) to r
            }
            val held=success(f.owner.beginInput(writer));val (cancelled,request)=enqueue("local-cancel")
            success(f.owner.cancel(cancelled));until{success(f.owner.resolve(cancelled)) is DirectoryStatus.Refused}
            assertEquals("LOCAL_CANCELLED_BEFORE_SEND",(success(f.owner.resolve(cancelled)) as DirectoryStatus.Refused).reason)
            success(f.owner.abandonInput(held));delay(30)
            assertEquals(ShellBinding.Local(Location.Local(AbsolutePath(f.files.path))),(success(f.owner.refresh(lease)).address as AddressEvidence.Known).binding)
            assertTrue(success(f.owner.retire(cancelled)) is DirectoryStatus.Refused) // no native receipt/ACK exists
            val abandoned=success(f.owner.beginInput(writer));val (applied,r)=enqueue("abandon-progress")
            success(f.owner.abandonInput(abandoned));until{success(f.owner.resolve(applied)) is DirectoryStatus.Final}
            val final=success(f.owner.resolve(applied)) as DirectoryStatus.Final;assertEquals(DirectoryEffect.APPLIED,final.facts.effect)
            success(f.owner.consume(final.receipt));until{f.owner.recoveryMetadata().any{it.key=="${r.observed.owner.session.value}:${r.nativeId}"&&it.consumed}};success(f.owner.retire(applied))
            val lossIntent=success(f.owner.beginInput(writer));val (unknown,_) = enqueue("loss-before-send")
            f.custody.disconnectControl();until{success(f.owner.resolve(unknown)) is DirectoryStatus.Unknown}
            assertTrue(f.owner.cancel(unknown) is Outcome.Failed);success(f.owner.abandonInput(lossIntent))
            assertTrue(f.owner.retire(unknown) is Outcome.Failed)
            success(f.owner.releaseWriter(writer));f.input(lease,"print -r -- RAW_LIVE_AFTER_CONTROL_LOSS\r");f.text(session.id,"RAW_LIVE_AFTER_CONTROL_LOSS")
            assertTrue(f.owner.recoveryMetadata().any{it.key=="${request.observed.owner.session.value}:retired:${request.nativeId}"&&it.stage=="RETIRED_FINAL"})
            f.finish(lease,session)
        }
    }
    @Test fun actualPriorUnknownPtyWriteRefusesAutomaticCdButOrdinaryInputRemainsLive() = runBlocking {
        assumeTrue(System.getProperty("filexplorer.host.owner") == "true")
        Fixture().use { f ->
            val (lease,session)=f.open();val script=File(f.files,"raw-block.py")
            script.writeText("""import os,termios,time,signal
old=termios.tcgetattr(0);raw=termios.tcgetattr(0);raw[3]&=~(termios.ECHO|termios.ICANON);termios.tcsetattr(0,termios.TCSANOW,raw)
def stop(sig,frame):raise SystemExit(0)
signal.signal(signal.SIGTERM,stop)
try:
 print('RAW_BLOCKED',flush=True)
 while True:time.sleep(1)
finally:
 termios.tcflush(0,termios.TCIFLUSH);termios.tcsetattr(0,termios.TCSANOW,old)
 print('RAW_STOPPED',flush=True)
""")
            f.input(lease,"/usr/bin/python3 "+quote(script.path)+"\r");f.text(session.id,"RAW_BLOCKED")
            val writer=success(f.owner.registerWriter(lease,InputOrigin.PASTE));var unknown=false
            for(i in 1..64) {
                val ticket=success(f.owner.enqueueInput(success(f.owner.beginInput(writer)),ByteArray(16384){'x'.code.toByte()}))
                if(f.owner.flush(ticket) is InputWriteOutcome.Unknown){unknown=true;break}
            }
            assertTrue("Nonreading PTY must reach a bounded short/EAGAIN write",unknown)
            val observed=success(f.owner.latest(lease));val target=File(f.files,"unknown-target").apply{mkdir()}
            val request=DirectoryRequestFacts(NavigationRequestId("prior-unknown"),success(f.owner.nextNativeId(lease)),observed.at,observed.address as AddressEvidence.Known,AbsolutePath(target.path))
            val op=success(f.owner.enqueue(lease,request));until{success(f.owner.resolve(op)) is DirectoryStatus.Refused}
            assertEquals("LOCAL_PRIOR_INPUT_UNKNOWN_NO_SEND",(success(f.owner.resolve(op)) as DirectoryStatus.Refused).reason)
            success(f.owner.retire(op));f.custody.stopKnownScript(script.path);f.text(session.id,"RAW_STOPPED")
            assertEquals(observed.address,success(f.owner.refresh(lease)).address)
            success(f.owner.releaseWriter(writer));f.input(lease,"print -r -- INPUT_LIVE_AFTER_UNKNOWN\r");f.text(session.id,"INPUT_LIVE_AFTER_UNKNOWN")
            f.finish(lease,session)
        }
    }

}
