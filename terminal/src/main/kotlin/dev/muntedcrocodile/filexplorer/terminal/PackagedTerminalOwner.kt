// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import dev.muntedcrocodile.filexplorer.terminal.NativeProtocol.Companion.checkWire
import dev.muntedcrocodile.filexplorer.terminal.NativeProtocol.Companion.number
import dev.muntedcrocodile.filexplorer.terminal.NativeProtocol.Companion.hex

/** Denial only, installed before opening callbacks. No session/admission/close grant. */
private class TerminalOpeningOperation(val owner:Any):ThreadContextElement<TerminalOpeningOperation?>,
    kotlin.coroutines.AbstractCoroutineContextElement(Key),NegativeRetirementContext {
    companion object Key:kotlin.coroutines.CoroutineContext.Key<TerminalOpeningOperation>{
        private val active=ThreadLocal<TerminalOpeningOperation?>();fun onThread()=active.get()
    }
    override fun updateThreadContext(context:kotlin.coroutines.CoroutineContext)=active.get().also{active.set(this)}
    override fun restoreThreadContext(context:kotlin.coroutines.CoroutineContext,oldState:TerminalOpeningOperation?){if(oldState==null)active.remove()else active.set(oldState)}
}
fun hasTerminalRetirementDependencyOnCurrentThread():Boolean=TerminalOpeningOperation.onThread()!=null

/** Application-owned real native7 sessions. No implicit termination or PID-based recovery. */
internal class PackagedTerminalOwner(private val app: Context,
    private val ui: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + ui),
    private val hostFixtureExecutable: (() -> File)? = null,
    private val hostBeforeInputWrite: (suspend () -> Unit)? = null,
    private val hostMemberStoreOpenings:Pair<TerminalMemberStoreOpening,TerminalMemberStoreOpening>?=null) : TerminalOwner {
    private val gate = Any() // identity membership and input intent only; never disk/native waits
    private val opening = Mutex()
    @Volatile private var journal: LocalOwnerJournalStore? = null
    @Volatile private var memberStores:PackagedTerminalMemberStores?=null
    @Volatile private var memberStoreOpening:TerminalPrivateStoreOpening?=null
    @Volatile private var journalFailure: String? = null
    private var inheritedRecords: Set<String> = emptySet()
    private val legacyTerminfo = lazy { AuthoredTerminfo(app, if (hostFixtureExecutable == null) null else { { hostFixtureExecutable.invoke().parentFile.parentFile.toPath().resolve("assets") } }) }
    private val contexts = mutableListOf<Owned>()
    private val leases = IdentityHashMap<SessionLease, Owned>()
    private val writers = IdentityHashMap<InputWriter, Writer>()
    private val intents = IdentityHashMap<InputIntent, Intent>()
    private val tickets = IdentityHashMap<InputTicket, Ticket>()
    private val operations = IdentityHashMap<Any, Operation>()
    private val receipts = IdentityHashMap<Any, Operation>()
    private val observations = IdentityHashMap<ObservationToken, Pair<Owned, CwdObservation>>()
    private val attachments = IdentityHashMap<InitialAttachmentToken, InitialAttachmentFacts>()
    private val commits = IdentityHashMap<NavigationCommitToken, Pair<Operation, NavigationCommitFacts>>()
    private val tabClaims = mutableMapOf<TabId, SessionLease>()
    @Volatile private var accepting = true
    private class Lease : SessionLease
    private class Writer(val context: Owned, val origin: InputOrigin) : InputWriter
    private class Intent(val writer: Writer, val generation: Long, val originalOwner: ShellOwner) : InputIntent
    private class Ticket(val intent: Intent, val bytes: ByteArray) : InputTicket
    private class DirectoryToken : DirectoryOperationToken
    private class OwnershipToken : OwnerOperationToken
    private class DirectoryFinal : DirectoryReceiptToken
    private class OwnershipFinal : OwnerReceiptToken
    private class Observed : ObservationToken
    private class Attachment : InitialAttachmentToken
    private class Commit : NavigationCommitToken
    private enum class DispatchState { DIRECT, WAITING_INPUT, SENDING, SENT, LOCAL_REFUSED, UNKNOWN }
    private class Operation(val context: Owned, val id: Long, val kind: String, val payload: String,
        val directory: DirectoryRequestFacts?, val ownership: OwnerRequest?, val from: ShellOwner, val token: Any) {
        @Volatile var directoryStatus: DirectoryStatus = DirectoryStatus.Sent
        @Volatile var ownershipStatus: OwnershipStatus = OwnershipStatus.Sent
        @Volatile var body: String? = null
        @Volatile var consumed = false
        var ackSent = false
        var finalToken: Any? = null
        // Directory only. Mutation dispatch never waits with actor/gate held.
        var inputBarrier = 0L
        @Volatile var dispatch = DispatchState.DIRECT // WAITING_INPUT -> SENDING -> SENT, or LOCAL_REFUSED/UNKNOWN
        var dispatchFailure: String? = null
        fun settled() = directoryStatus is DirectoryStatus.Final || ownershipStatus is OwnershipStatus.Final ||
            directoryStatus is DirectoryStatus.Refused || ownershipStatus is OwnershipStatus.Refused
    }
    private inner class Owned(val binding: ShellBinding.Local, val lease: Lease, val startup: String) {
        var handle = 0L
        @Volatile var id = SessionId(startup)
        val actor = Mutex()
        val protocol = NativeProtocol()
        @Volatile var position: NativePosition? = null
        @Volatile var observation: CwdObservation? = null
        @Volatile var ready = false
        @Volatile var controlLive = true
        @Volatile var parentExited = false
        @Volatile var exitCode: Int? = null
        @Volatile var outputEof = false
        val intent = AtomicLong()
        var claimedTab: TabId? = null
        var claimedOwner: ShellOwner? = null
        var nextId = 0L
        var sentId = 0L
        var snapshotId = 900000000L
        var snapshot: CompletableDeferred<CwdObservation>? = null
        val entries = java.util.concurrent.ConcurrentHashMap<Long, Operation>()
        val intentOrder = ArrayDeque<Intent>()
        val inputOrder = ArrayDeque<Ticket>() // guarded by gate
        var inputBytes = 0
        var inputUnknown = false
        var firstUnknownInput: Long? = null
        var inFlightInput: Ticket? = null
        val inputActor = Mutex()
        val ledger = OwnerEventLedger()
        val output = Channel<ByteArray>(16)
        val outputObserver = java.util.concurrent.atomic.AtomicBoolean()
        val display = MutableStateFlow<ShellEvent>(ShellEvent.StateChanged(ShellSessionState.Starting))
        var engine: TerminalEngine? = null
        val session = Session(this)
        fun known(): AddressEvidence.Known? = observation?.address as? AddressEvidence.Known
    }
    private fun <T> denied(message: String): Outcome<T> = Outcome.Failed(Failure(FailureCode.DENIED, message))
    private fun <T> failed(message: String): Outcome<T> = Outcome.Failed(Failure(FailureCode.IO, message))
    private fun context(lease: SessionLease): Owned? = synchronized(gate) { leases[lease] }
    private suspend fun store(record: OwnerJournal.Record) = withContext(Dispatchers.IO) {
        try { (journal ?: throw IOException("Owner journal unavailable")).put(record) }
        catch (failure: Exception) { journalFailure = failure.message ?: "Journal uncertain"; throw failure }
    }
    private fun record(op: Operation, stage: String, body: String = op.body ?: "", consumed: Boolean = op.consumed) =
        OwnerJournal.Record("${op.context.id.value}:${op.id}", op.kind, op.context.id.value, op.payload, stage, body, consumed)
    private fun publish(c: Owned, make: (Long) -> OwnerEvent) { c.ledger.append(make) }
    private suspend fun lost(c: Owned, reason: String) {
        if (!c.controlLive) return
        c.controlLive = false
        c.snapshot?.completeExceptionally(IOException("Snapshot unavailable after control loss"))
        try { NativeShell.disconnectControl(c.handle) } catch (_: Exception) {}
        for (op in c.entries.values) if (!op.settled()) {
            op.directoryStatus = DirectoryStatus.Unknown(reason); op.ownershipStatus = OwnershipStatus.Unknown(reason)
            try { store(record(op, "UNKNOWN")) } catch (_: Exception) {}
        }
        c.ledger.lost { OwnerEvent.ControlLost(it, c.id, reason) }
        c.display.value = ShellEvent.StateChanged(if (c.parentExited) { if (c.outputEof) ShellSessionState.Exited(c.id, c.exitCode) else ShellSessionState.Disconnected(c.id, true) } else ShellSessionState.Live(c.id, ShellBoundary.UNKNOWN, c.position?.owner))
    }
    private fun executable(): File {
        val fixture = hostFixtureExecutable
        val dir = File(app.applicationInfo.nativeLibraryDir).canonicalFile
        val binary = (fixture?.invoke() ?: File(dir, "libfilexplorer_zsh.so")).canonicalFile
        checkWire(binary.parentFile == dir && binary.isFile && binary.canExecute() && !binary.canWrite() &&
            !(memberStores?.let{binary.toPath().startsWith(it.privateDataHint())}?:binary.path.startsWith(app.filesDir.canonicalPath + File.separator)), "Installer-managed shell executable required")
        strictUtf8(binary.path, 4095)
        if (fixture == null) {
            checkWire(app.applicationInfo.uid == android.os.Process.myUid() && app.packageName == app.applicationInfo.packageName, "Actual application package identity required")
            val inventory = app.assets.open("filexplorer-shell/inventory.json").use { input ->
                val raw = input.readNBytes(65537); checkWire(raw.size <= 65536, "Shell inventory byte bound"); raw.toString(Charsets.UTF_8)
            }
            val hashes = Regex("\"binary_sha256\"\\s*:\\s*\"([0-9a-f]{64})\"").findAll(inventory).toList()
            checkWire(hashes.size == 1 && binary.length() in 1..8L * 1024 * 1024, "Selected shell inventory required")
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            binary.inputStream().use { stream -> val buffer = ByteArray(8192); while (true) { val n = stream.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            checkWire(actual == hashes.single().groupValues[1], "Installed shell differs from selected-source inventory")
        }
        return binary
    }
    private suspend fun <T> openingOperation(action:suspend()->T):T {
        check(currentCoroutineContext()[TerminalOpeningOperation]==null&&!hasTerminalRetirementDependencyOnCurrentThread()){
            "Actual terminal opening cannot recursively join another opening"
        }
        return withContext(Dispatchers.IO+TerminalOpeningOperation(this)){action()}
    }
    internal suspend fun bindMemberStores(actualGate:PrivateIoGate,parent:PrivateIoMember,binding:PrivateIoStoreBinding,
        originalRoot:Any,hint:Path,retain:(TerminalPrivateStoreOpening)->Unit)=openingOperation{opening.withLock{
        check(journal==null&&memberStores==null&&memberStoreOpening==null&&!legacyTerminfo.isInitialized()&&contexts.isEmpty())
        val assets:(String)->java.io.InputStream={name->AuthoredTerminfo(app,if(hostFixtureExecutable==null)null else {{hostFixtureExecutable.invoke().parentFile.parentFile.toPath().resolve("assets")}}).sourceAsset(name)}
        val capture:(TerminalPrivateStoreOpening)->Unit={actual->memberStoreOpening=actual;retain(actual)}
        val fixture=hostMemberStoreOpenings
        check(fixture==null||hostFixtureExecutable!=null)
        try{
        val stores=if(fixture==null)PackagedTerminalMemberStores.open(actualGate,parent,binding,originalRoot,hint,assets,capture)
            else PackagedTerminalMemberStores.openOwned(actualGate,parent,binding,originalRoot,hint,assets,fixture.first,fixture.second,capture)
        memberStores=stores;journal=stores.journal();inheritedRecords=checkNotNull(journal).snapshot().map{it.key}.toSet()
        }catch(primary:Throwable){journalFailure="Original Native terminal opening remains held";throw primary}
    }}
    internal fun privateStores()=memberStoreOpening?.snapshot()
    internal fun belongsToApplication(actual:android.app.Application)=app===actual
    override suspend fun inspectRecovery(): TerminalRecoveryState = withContext(Dispatchers.IO) { opening.withLock {
        if(hostFixtureExecutable==null&&memberStores==null)return@withLock TerminalRecoveryState.Blocked("Original Application native terminal stores are not bound")
        if (journalFailure != null || memberStoreOpening?.snapshot()?.phase?.let{it !in setOf("OPEN","CLOSED")}==true) return@withLock TerminalRecoveryState.Blocked("Private owner journal uncertain; state retained")
        try {
            val directory = if(memberStores==null)File(app.noBackupFilesDir,"terminal-owner")else null
            if (journal == null && (memberStores!=null||checkNotNull(directory).exists())) { journal = memberStores?.journal()?:OwnerJournal(checkNotNull(directory)); inheritedRecords = journal!!.snapshot().map { it.key }.toSet() }
            TerminalRecoveryState.Ready(recoveryMetadata().map { record ->
                val native = record.receipt.substringBefore(',').takeIf { it in setOf("APPLIED", "FAILED", "COMMITTED", "CANCELLED", "REJECTED") }
                TerminalRecoveryRecord(record.key, record.kind, record.session, record.stage, native, record.consumed)
            })
        } catch (_: Exception) { journalFailure = "Private state unavailable"; TerminalRecoveryState.Blocked("Missing/corrupt private owner state retained; explicit recovery required") }
    } }
    override suspend fun openLease(binding: ShellBinding, size: TerminalSize): Outcome<SessionLease> = openingOperation {
        if (binding !is ShellBinding.Local) return@openingOperation denied("Genuine SSH engine/helper/mapping admission is separate")
        if(hostFixtureExecutable==null&&memberStores==null)return@openingOperation denied("Original Application Native terminal stores required; no legacy fallback")
        opening.withLock {
            try {
                if (!accepting || journalFailure != null) return@withLock failed("Owner journal uncertain; no new admission")
                if (journal == null) { journal = memberStores?.journal()?:OwnerJournal(File(app.noBackupFilesDir, "terminal-owner")); inheritedRecords = journal!!.snapshot().map { it.key }.toSet() }
                synchronized(gate) { checkWire(contexts.count { it.handle > 0L } < 8 && contexts.size < 64 && leases.size < 64, "Retained session/reference capacity") }
                size.validated(); val binary = executable(); val home = strictUtf8(memberStores?.home()?:app.filesDir.canonicalPath, 4095)
                val cwd = strictUtf8(binding.directory.navigationPath.value, 4095)
                val terminfoPath = strictUtf8((memberStores?.prepareTerminfo()?:legacyTerminfo.value.prepare()).toString(), 4095)
                val lease = Lease(); val c = Owned(binding, lease, "opening-${UUID.randomUUID()}")
                store(OwnerJournal.Record(c.startup, "SESSION", c.startup, binding.directory.navigationPath.value, "ADMITTED"))
                synchronized(gate) { contexts.add(c); leases[lease] = c }
                // Owner registration predates launch: cancellation cannot hide a successfully opened PTY.
                withContext(NonCancellable) {
                    try {
                    c.handle = NativeShell.open(strictUtf8(binary.path, 4095), home, cwd, terminfoPath, size.rows, size.columns)
                    val end = System.nanoTime() + 5_000_000_000L
                    while ((!c.ready || c.known() == null) && System.nanoTime() < end && c.controlLive) {
                        NativeShell.read(c.handle, true, 100)?.let { accept(c, it) }
                    }
                    checkWire(c.ready && c.known() != null, "Actual READY/mapped cwd required")
                    store(OwnerJournal.Record(c.startup, "SESSION", c.id.value, binding.directory.navigationPath.value, "LIVE"))
                    } catch (failure: Exception) {
                        if (c.handle > 0) lost(c, failure.message ?: "Startup integration unavailable")
                        throw failure
                    } finally {
                        if (c.handle > 0) {
                            startIo(c)
                            withContext(ui) {
                                c.session.registerAll()
                                c.engine = TerminalEngine(c.session, size, scope)
                            }
                        } else synchronized(gate) { contexts.remove(c); leases.remove(lease) }
                    }
                }
                Outcome.Success(lease)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { failed(failure.message ?: "Packaged shell startup failed; retained owner state is discoverable") }
            catch (_: LinkageError) { failed("Packaged native bridge unavailable for this ABI") }
        }
    }
    private fun startIo(c: Owned) {
        scope.launch(Dispatchers.IO) {
            try { while (isActive && c.controlLive) {
                val bytes = NativeShell.read(c.handle, true, 100)
                if (bytes != null) c.actor.withLock { accept(c, bytes) } else delay(1)
            } } catch (failure: Exception) { c.actor.withLock { lost(c, failure.message ?: "Control ingress lost") } }
        }
        scope.launch(Dispatchers.IO) {
            try { while (isActive) {
                val bytes = NativeShell.read(c.handle, false, 100) ?: continue
                if (bytes.isEmpty()) {
                    c.outputEof = true
                    if (c.parentExited) c.display.value = ShellEvent.StateChanged(ShellSessionState.Exited(c.id, c.exitCode))
                    delay(100); continue // EOF alone is not death; a retained descendant may reopen IO.
                }
                c.outputEof = false
                if (c.parentExited) c.display.value = ShellEvent.StateChanged(ShellSessionState.Disconnected(c.id, true))
                c.output.send(bytes)
            } } catch (_: Exception) { /* Read failure is uncertainty, never process death. */ } finally { c.output.close() }
        }
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                val code = NativeShell.waitNoHang(c.handle)
                if (code != Int.MIN_VALUE) {
                    c.parentExited = true; c.exitCode = code
                    c.ledger.lost { OwnerEvent.ParentExited(it, c.id, code) }
                    c.display.value = ShellEvent.StateChanged(if (c.outputEof) ShellSessionState.Exited(c.id, code) else ShellSessionState.Disconnected(c.id, true)); break
                }
                delay(25)
            }
        }
    }
    override suspend fun availability(location: Location): TerminalAvailability {
        val c = synchronized(gate) { contexts.firstOrNull { it.ready && it.controlLive && !it.parentExited && it.known()?.binding == ShellBinding.Local(location as? Location.Local ?: return TerminalAvailability.Unavailable(ShellUnavailableReason.NO_FILESYSTEM_SHELL, "No admitted local mapping")) } }
        return c?.known()?.let { TerminalAvailability.Available(it.binding) }
            ?: TerminalAvailability.Unavailable(ShellUnavailableReason.INTEGRATION_UNAVAILABLE, "Open/probe the packaged shell before attaching this location")
    }
    override suspend fun refresh(lease: SessionLease): Outcome<CwdObservation> {
        val c = context(lease) ?: return denied("Foreign/released lease")
        return try {
            val request = withContext(Dispatchers.IO) { c.actor.withLock {
                checkWire(c.ready && c.controlLive && !c.parentExited, "No refresh after closed integration")
                c.snapshot ?: CompletableDeferred<CwdObservation>().also {
                    checkWire(c.snapshotId < 999999999, "Snapshot identity exhausted")
                    c.snapshot = it; ++c.snapshotId
                    try { NativeShell.write(c.handle, strictUtf8("SNAPSHOT|${c.snapshotId}|", 64), true) }
                    catch (failure: Exception) { lost(c, failure.message ?: "Snapshot channel lost"); throw failure }
                }
            } }
            Outcome.Success(withTimeout(10000) { request.await() })
        } catch (cancelled: CancellationException) { if (cancelled !is TimeoutCancellationException) throw cancelled; failed("Snapshot still pending; foreground input remains live") }
        catch (_: Exception) { failed("Authenticated observation unavailable; no replay/reattach") }
    }
    override fun retainSurviving(id: SessionId): Outcome<SessionLease> = synchronized(gate) {
        val c = contexts.firstOrNull { it.id == id && it.handle > 0L && !it.outputEof } ?: return denied("No surviving owner; PID metadata is not authority")
        if (leases.size >= 64) return denied("Reference capacity")
        val lease = Lease(); leases[lease] = c; Outcome.Success(lease)
    }
    override fun session(lease: SessionLease): Outcome<TerminalSession> = context(lease)?.let { Outcome.Success(it.session) } ?: denied("Foreign/released lease")
    override suspend fun open(binding: ShellBinding, size: TerminalSize, terminalType: String): Outcome<TerminalSession> {
        if (terminalType != TermuxEmulatorAdapter.TERM) return denied("Unsupported advertised terminal type")
        return when (val opened = openLease(binding, size)) { is Outcome.Failed -> opened; is Outcome.Success -> session(opened.value) }
    }
    override suspend fun reattach(id: SessionId): Outcome<TerminalSession> = synchronized(gate) {
        contexts.firstOrNull { it.id == id && it.handle > 0L && !it.outputEof }?.let { Outcome.Success(it.session) } ?: denied("No surviving owner capability; no commands replayed")
    }
    fun shellPid(lease: SessionLease): Outcome<Int> = context(lease)?.let { Outcome.Success(NativeShell.pid(it.handle)) } ?: denied("Foreign lease")
    fun inputGeneration(lease: SessionLease): Outcome<Long> = context(lease)?.let { Outcome.Success(it.intent.get()) } ?: denied("Foreign lease")
    fun latest(lease: SessionLease): Outcome<CwdObservation> = context(lease)?.observation?.let { Outcome.Success(it) } ?: denied("No owned native observation")
    fun nextNativeId(lease: SessionLease): Outcome<Long> = synchronized(gate) {
        val c = leases[lease] ?: return denied("Foreign/released lease")
        if (c.nextId >= 899999999) return denied("Native ID space exhausted; no reuse")
        Outcome.Success(++c.nextId)
    }
    suspend fun releaseById(id: SessionId): Outcome<Unit> {
        val c = synchronized(gate) { contexts.firstOrNull { it.id == id } } ?: return denied("Unknown retained session")
        return when (val result = release(c.lease)) { is Outcome.Failed -> result; is Outcome.Success -> Outcome.Success(Unit) }
    }
    fun directoryCommit(tab: TabId, operation: DirectoryOperationToken): Outcome<NavigationCommitToken> = synchronized(gate) {
        val op = operations[operation] ?: return denied("Foreign/retired directory operation")
        val final = op.directoryStatus as? DirectoryStatus.Final ?: return denied("Directory result remains pending/unresolved")
        val c = op.context; val observation = c.observation ?: return denied("No ordered cwd observation")
        val known = observation.address as? AddressEvidence.Known ?: return denied("Unknown cwd mapping")
        val target = Location.Local(final.facts.request.target)
        if (!c.controlLive || final.facts.effect != DirectoryEffect.APPLIED || observation.operationId != op.id ||
            known != final.facts.addressAtEffect || known.binding != ShellBinding.Local(target) || c.position?.owner != observation.at.owner ||
            c.position?.epoch != final.facts.afterEffect?.epoch || commits.size >= 64) return denied("Historical/unapplicable directory outcome")
        if (leases[tabClaims[tab]] !== c) return denied("Tab has no admitted owner lease")
        commits.entries.firstOrNull { it.value.first === op && it.value.second.tab == tab }?.let { return Outcome.Success(it.key) }
        val token = Commit(); val facts = NavigationCommitFacts(tab, final.facts.request.navigation, final.facts.request.observed.owner,
            target, TerminalAvailability.Available(known.binding), ShellSessionState.Live(c.id, ShellBoundary.BUSY, observation.at.owner), observation, c.intent.get())
        commits[token] = op to facts
        Outcome.Success(token)
    }
    fun engine(id: SessionId): TerminalEngine? = synchronized(gate) { contexts.firstOrNull { it.id == id }?.engine }
    fun retainedSessions(): List<Pair<SessionId, ShellSessionState>> = synchronized(gate) { contexts.map { it.id to (it.display.value as ShellEvent.StateChanged).state } }
    fun recoveryMetadata(): List<OwnerJournal.Record> = journal?.snapshot()?.map { record ->
        if (record.key !in inheritedRecords) record
        else if (record.receipt.substringBefore(',') in setOf("APPLIED", "FAILED", "COMMITTED", "CANCELLED", "REJECTED"))
            record.copy(stage = "HISTORICAL_FINAL_${record.receipt.substringBefore(',')}")
        else if (record.stage == "REFUSED" || record.receipt.startsWith("CD_") || record.receipt.startsWith("RETAIN_")) record.copy(stage = "HISTORICAL_REFUSED")
        else record.copy(stage = "UNKNOWN_PREVIOUS_OWNER")
    } ?: emptyList()
    override fun registerWriter(lease: SessionLease, origin: InputOrigin): Outcome<InputWriter> = synchronized(gate) {
        val c = leases[lease] ?: return denied("Foreign/released lease")
        if (writers.size >= 64) return denied("Writer capacity")
        val w = Writer(c, origin); writers[w] = w; Outcome.Success(w)
    }
    override fun beginInput(writer: InputWriter): Outcome<InputIntent> = synchronized(gate) {
        val w = writers[writer] ?: return denied("Unregistered writer")
        if (!w.context.ready || w.context.handle == 0L || intents.size + tickets.size + contexts.count { it.inFlightInput != null } >= 128) return denied("Input owner/capacity unavailable")
        if (w.context.intent.get() == Long.MAX_VALUE) return denied("Input intent space exhausted")
        val generation = w.context.intent.incrementAndGet()
        val intent = Intent(w, generation, w.context.position!!.owner); intents[intent] = intent; w.context.intentOrder.add(intent); Outcome.Success(intent)
    }
    override fun abandonInput(intent: InputIntent): Outcome<Unit> = synchronized(gate) {
        val i = intents.remove(intent) ?: return denied("Only an unencoded intent can be abandoned")
        i.writer.context.intentOrder.remove(i); Outcome.Success(Unit)
    }
    override fun enqueueInput(intent: InputIntent, encodedBytes: ByteArray): Outcome<InputTicket> = synchronized(gate) {
        val i = intents[intent] ?: return denied("Foreign/finalized input intent")
        val c = i.writer.context
        if (encodedBytes.size > 16384 || encodedBytes.size > 1024 * 1024 - c.inputBytes) return denied("Input byte capacity; not sent")
        intents.remove(intent)
        val ticket = Ticket(i, encodedBytes.copyOf()); tickets[ticket] = ticket; c.inputOrder.add(ticket); c.inputBytes += encodedBytes.size
        Outcome.Success(ticket)
    }
    override suspend fun flush(ticket: InputTicket): InputWriteOutcome {
        val t = synchronized(gate) { tickets[ticket] } ?: return InputWriteOutcome.Refused(Failure(FailureCode.DENIED, "Foreign/finalized ticket"))
        return withContext(Dispatchers.IO) {
            while (true) {
                val state = synchronized(gate) { if (tickets[t] !== t) -1 else if (t.intent.writer.context.intentOrder.firstOrNull() === t.intent) 1 else 0 }
                if (state < 0) return@withContext InputWriteOutcome.Refused(Failure(FailureCode.DENIED, "Ticket already finalized; no replay"))
                if (state > 0) break
                delay(1)
            }
            t.intent.writer.context.inputActor.withLock {
            val c = t.intent.writer.context
            val allowed = synchronized(gate) {
                if (c.intentOrder.firstOrNull() !== t.intent || tickets[t] !== t) false else { c.intentOrder.removeFirst(); c.inputOrder.remove(t); tickets.remove(t); c.inFlightInput = t; true }
            }
            if (!allowed) return@withLock InputWriteOutcome.Refused(Failure(FailureCode.CONFLICT, "Original PTY FIFO order required"))
            try {
                if (hostFixtureExecutable != null) hostBeforeInputWrite?.invoke() // trusted host syscall-interleaving fixture only
                if (t.bytes.isNotEmpty()) NativeShell.write(c.handle, t.bytes, false)
                InputWriteOutcome.Written
            }
            catch (failure: Exception) {
                synchronized(gate) {
                    c.inputUnknown = true
                    c.firstUnknownInput = minOf(c.firstUnknownInput ?: t.intent.generation, t.intent.generation)
                }
                try { store(OwnerJournal.Record("${c.id.value}:input", "INPUT_UNKNOWN", c.id.value, "", "UNKNOWN")) } catch (_: Exception) {}
                c.ledger.lost { OwnerEvent.InputUnknown(it, c.id, "Write outcome unknown; bytes never replayed") }
                InputWriteOutcome.Unknown("Write outcome unknown; bytes never replayed")
            } finally { synchronized(gate) { c.inFlightInput = null; c.inputBytes -= t.bytes.size } }
        } }
    }
    override suspend fun releaseWriter(writer: InputWriter): Outcome<Unit> = synchronized(gate) {
        val w = writers[writer] ?: return denied("Foreign/released writer")
        if (intents.values.any { it.writer === w } || tickets.values.any { it.intent.writer === w } || w.context.inFlightInput?.intent?.writer === w) return denied("Writer has registered pending input")
        writers.remove(writer); Outcome.Success(Unit)
    }
    override suspend fun release(lease: SessionLease): Outcome<ReleaseDisposition> {
        val c = synchronized(gate) { leases.remove(lease) } ?: return denied("Foreign/released lease")
        return Outcome.Success(ReleaseDisposition.Held(if (c.handle == 0L) "Parent reaped and PTY IO closed; possible escaped-work metadata retained"
            else "References/pending/UNKNOWN/live PTY work retained; no implicit termination"))
    }
    /** Explicit application shutdown request; never called by file-runtime configuration shutdown. */
    suspend fun shutdownDisposition(): ReleaseDisposition {
        if(currentCoroutineContext()[TerminalOpeningOperation]!=null||hasTerminalRetirementDependencyOnCurrentThread())
            return ReleaseDisposition.Held("Actual terminal opening cannot join its own retirement")
        return withContext(Dispatchers.IO){opening.withLock{
            accepting=false
            val storesOpening=memberStoreOpening
            if(storesOpening!=null&&memberStores==null&&storesOpening.closeAndJoin() is Outcome.Failed)
                return@withLock ReleaseDisposition.Held("Original partial Native terminal stores remain held")
            if(storesOpening!=null&&storesOpening.snapshot().phase !in setOf("OPEN","CLOSED"))
                return@withLock ReleaseDisposition.Held("Original uncertain Native terminal stores remain held")
            val held=synchronized(gate){contexts.any{it.handle!=0L}||leases.isNotEmpty()||writers.isNotEmpty()||intents.isNotEmpty()||tickets.isNotEmpty()}
            if(held||recoveryMetadata().isNotEmpty())return@withLock ReleaseDisposition.Held("Owner remains live for referenced/uncertain/escaped work; replacement refused")
            val native=memberStores
            if(native!=null){if(native.close() is Outcome.Failed)return@withLock ReleaseDisposition.Held("Original terminal private stores remain held")}
            else journal?.close()
            journal=null;scope.cancel();ReleaseDisposition.ClosedReaped
        }}
    }
    private suspend fun submit(c: Owned, op: Operation): Outcome<Any> = withContext(Dispatchers.IO) { c.actor.withLock {
        try {
            checkWire(accepting && c.ready && c.controlLive && !c.parentExited && journalFailure == null, "Live integration and durable journal required")
            checkWire(op.id > c.sentId && op.id in 1..899999999 && c.entries.size < 16, "Nonreused ID / outcome capacity")
            strictUtf8(op.payload, 14000); val frame = strictUtf8("${op.kind}|${op.id}|${op.payload}", 16384)
            if (op.directory != null) synchronized(gate) { op.inputBarrier = c.intent.get(); op.dispatch = DispatchState.WAITING_INPUT }
            store(record(op, if (op.directory != null) "ADMITTED_INPUT:${op.inputBarrier}" else "ADMITTED")) // precedes syscall
            c.entries[op.id] = op; c.sentId = op.id; synchronized(gate) { c.nextId = maxOf(c.nextId, op.id) }
            synchronized(gate) { operations[op.token] = op }
            if (op.directory != null) scope.launch(Dispatchers.IO) { dispatchDirectory(c, op, frame) }
            else NativeShell.write(c.handle, frame, true)
            Outcome.Success(op.token)
        } catch (failure: Exception) {
            if (c.entries[op.id] === op) {
                lost(c, failure.message ?: "Request outcome unknown"); Outcome.Success(op.token)
            } else failed(failure.message ?: "Operation admission failed")
        }
    } }
    private fun priorInput(c: Owned, op: Operation): Int = synchronized(gate) {
        when {
            c.firstUnknownInput?.let { it <= op.inputBarrier } == true -> -1
            c.intentOrder.any { it.generation <= op.inputBarrier } ||
                c.inFlightInput?.intent?.generation?.let { it <= op.inputBarrier } == true -> 1
            else -> 0
        }
    }
    /** Actor held, but no input/registry lock across durable IO. This is LOCAL no-send,
     * never a fabricated native CANCELLED/receipt. Local refusals use no native ACK. */
    private suspend fun refuseUnsent(c: Owned, op: Operation, reason: String): Boolean {
        if (op.dispatch != DispatchState.WAITING_INPUT || !c.controlLive) return false
        store(record(op, "REFUSED", reason, true))
        op.dispatch = DispatchState.LOCAL_REFUSED; op.body = reason; op.consumed = true
        op.directoryStatus = DirectoryStatus.Refused(reason)
        publish(c) { OwnerEvent.Directory(it, op.token as DirectoryOperationToken, op.directoryStatus) }
        return true
    }
    private suspend fun dispatchDirectory(c: Owned, op: Operation, frame: ByteArray) {
        try {
            while (currentCoroutineContext().isActive) {
                if (!c.controlLive || c.parentExited || op.dispatch != DispatchState.WAITING_INPUT) return
                if (journalFailure != null) { c.actor.withLock { lost(c, "Owner journal uncertain before directory send") }; return }
                val prior = priorInput(c, op)
                if (prior < 0) { c.actor.withLock { refuseUnsent(c, op, "LOCAL_PRIOR_INPUT_UNKNOWN_NO_SEND") }; return }
                if (prior > 0) { delay(2); continue }
                // Serialize the final drain check with actual write completion (not just maps).
                // These locks cover only bounded checks/control send, never an indefinite wait,
                // disk force or UI roundtrip. New ordinary input remains independently live.
                val result = c.actor.withLock dispatch@{
                    if (!c.controlLive || c.parentExited || op.dispatch != DispatchState.WAITING_INPUT) return@dispatch 2
                    if (journalFailure != null) { op.dispatch = DispatchState.UNKNOWN; op.dispatchFailure = "Owner journal uncertain before directory send"; return@dispatch -1 }
                    // Never hold the input mutex while awaiting actor/journal work; never
                    // wait for input while holding actor. Retry after both are immediately free.
                    if (!c.inputActor.tryLock()) return@dispatch 0
                    try {
                    val recheck = priorInput(c, op)
                    if (recheck != 0) return@dispatch 0
                    op.dispatch = DispatchState.SENDING // cancel cannot pass this actor before REQUEST
                    try {
                        NativeShell.write(c.handle, frame, true); op.dispatch = DispatchState.SENT; 1
                    } catch (failure: Exception) {
                        op.dispatch = DispatchState.UNKNOWN; op.dispatchFailure = failure.message; -1
                    }
                    } finally { c.inputActor.unlock() }
                }
                if (result == 0) { delay(2); continue }
                if (result < 0) c.actor.withLock { lost(c, op.dispatchFailure ?: "Directory dispatch unknown") }
                return
            }
        } catch (failure: Exception) { c.actor.withLock { lost(c, failure.message ?: "Directory dispatch held/unknown") } }
    }
    override suspend fun enqueue(lease: SessionLease, request: DirectoryRequestFacts): Outcome<DirectoryOperationToken> {
        val c = context(lease) ?: return denied("Foreign lease")
        if (c.entries.size >= 16 || request.nativeId <= c.sentId || request.nativeId !in 1..899999999) return denied("Outcome/identity capacity")
        val known = c.known() ?: return denied("Unknown mapping")
        if (request.observed != c.observation?.at || request.source != known || request.observed.owner != c.position?.owner) return denied("Unapplicable observed owner/mapping")
        val token = DirectoryToken()
        val p = request.observed
        val body = "${p.owner.session.value},${p.owner.context},${p.owner.generation},${p.epoch},${p.sequence},${hex(known.logical.value)},${hex(known.physical.value)},${hex(request.target.value)}"
        val op = Operation(c, request.nativeId, "CD_REQUEST", body, request, null, p.owner, token)
        return when (val result = submit(c, op)) { is Outcome.Failed -> result; is Outcome.Success -> Outcome.Success(token) }
    }
    override suspend fun enqueueOwnership(lease: SessionLease, request: OwnerRequest): Outcome<OwnerOperationToken> {
        val c = context(lease) ?: return denied("Foreign lease")
        if (c.entries.size >= 16 || request.nativeId <= c.sentId || request.nativeId !in 1..899999999 || request.destinationContext !in 1..999999999) return denied("Outcome/identity bounds")
        if (request.expected != c.position || request.address != c.known()) return denied("Unapplicable owner/mapping")
        val p = request.expected; val token = OwnershipToken()
        val body = "${p.owner.session.value},${p.owner.context},${p.owner.generation},${p.epoch},${request.destinationContext},${hex(request.address.logical.value)},${hex(request.address.physical.value)}"
        val op = Operation(c, request.nativeId, "${request.operation.name}_CONTEXT", body, null, request, p.owner, token)
        return when (val result = submit(c, op)) { is Outcome.Failed -> result; is Outcome.Success -> Outcome.Success(token) }
    }
    override fun resolve(operation: DirectoryOperationToken): Outcome<DirectoryStatus> = synchronized(gate) { operations[operation]?.takeIf { it.directory != null }?.let { Outcome.Success(it.directoryStatus) } ?: denied("Foreign/retired operation") }
    override fun resolve(operation: OwnerOperationToken): Outcome<OwnershipStatus> = synchronized(gate) { operations[operation]?.takeIf { it.ownership != null }?.let { Outcome.Success(it.ownershipStatus) } ?: denied("Foreign/retired operation") }
    override fun resolve(receipt: DirectoryReceiptToken, request: DirectoryRequestFacts): Outcome<DirectoryReceiptFacts> = synchronized(gate) {
        val op = receipts[receipt] ?: return denied("Foreign/retired final token")
        (op.directoryStatus as? DirectoryStatus.Final)?.takeIf { op.directory == request }?.let { Outcome.Success(it.facts) } ?: denied("Receipt/request mismatch")
    }
    override fun resolve(token: OwnerReceiptToken, request: OwnerRequest): Outcome<OwnerReceipt> = synchronized(gate) {
        val op = receipts[token] ?: return denied("Foreign/retired final token")
        (op.ownershipStatus as? OwnershipStatus.Final)?.takeIf { op.ownership == request }?.let { Outcome.Success(it.facts) } ?: denied("Receipt/request mismatch")
    }
    override fun resolve(token: ObservationToken): Outcome<CwdObservation> = synchronized(gate) { observations[token]?.let { Outcome.Success(it.second) } ?: denied("Foreign/retired observation") }
    override fun retireObservation(token: ObservationToken): Outcome<Unit> = synchronized(gate) {
        if (observations.remove(token) == null) denied("Foreign/retired observation") else Outcome.Success(Unit)
    }
    override suspend fun initialAttachment(tab: TabId, lease: SessionLease, expected: Location): Outcome<InitialAttachmentToken> = withContext(Dispatchers.IO) {
        val c = context(lease) ?: return@withContext denied("Foreign/released lease")
        c.actor.withLock {
            try {
                strictUtf8(tab.value, 256)
                val obs = c.observation ?: return@withLock denied("No READY observation")
                val known = obs.address as? AddressEvidence.Known ?: return@withLock denied("Unknown mapping")
                val priorClaim = journal?.snapshot()?.any { it.kind == "TAB_CLAIM" && it.key == "claim:${tab.value}" } == true
                val allowed = synchronized(gate) { leases[lease] === c && !priorClaim && !tabClaims.containsKey(tab) && c.claimedTab == null && attachments.size < 64 }
                if (!allowed || !c.ready || !c.controlLive || c.parentExited || c.entries.values.any { !it.consumed } ||
                    c.position?.owner != obs.at.owner || obs.at.owner.role == OwnerRole.RETAINED ||
                    known.binding != ShellBinding.Local(expected as? Location.Local ?: return@withLock denied("No local mapping"))) return@withLock denied("Initial mapping/owner/claim unavailable; recovery is explicit")
                store(OwnerJournal.Record("claim:${tab.value}", "TAB_CLAIM", c.id.value, "${c.startup},${obs.at.owner.context},${obs.at.owner.generation},${hex(known.logical.value)},${hex(known.physical.value)}", "CLAIM_ADMITTED"))
                synchronized(gate) {
                    if (leases[lease] !== c) return@synchronized denied("Lease released during claim; metadata retained")
                    val token = Attachment(); tabClaims[tab] = lease; c.claimedTab = tab; c.claimedOwner = obs.at.owner
                    attachments[token] = InitialAttachmentFacts(tab, lease, obs, ShellSessionState.Live(c.id, ShellBoundary.BUSY, obs.at.owner)); Outcome.Success(token)
                }
            } catch (_: Exception) { failed("Initial claim journal unavailable; no token granted") }
        }
    }
    /** Same in-process surviving claim only. Never makes a new claim or changes owner. */
    suspend fun resumeAttachment(tab: TabId, lease: SessionLease, expected: Location): Outcome<InitialAttachmentToken> = withContext(Dispatchers.IO) {
        val c = context(lease) ?: return@withContext denied("No surviving issuer lease")
        c.actor.withLock {
            synchronized(gate) {
                val obs = c.observation ?: return@synchronized denied("No current mapping")
                val known = obs.address as? AddressEvidence.Known ?: return@synchronized denied("Unknown mapping")
                if (tabClaims[tab] !== lease || c.claimedTab != tab || leases[lease] !== c ||
                    !c.ready || !c.controlLive || c.parentExited || journalFailure != null || c.inputUnknown || c.entries.isNotEmpty() ||
                    c.position?.owner != obs.at.owner || obs.at.owner != c.claimedOwner ||
                    obs.at.owner.role == OwnerRole.RETAINED || expected !is Location.Local || known.binding != ShellBinding.Local(expected))
                    return@synchronized denied("Surviving exact tab/lease/owner/mapping required; unresolved work retained")
                // Reissue, do not accumulate valid bootstrap capabilities across subscribers.
                attachments.entries.removeAll { it.value.lease === lease }
                val token = Attachment()
                attachments[token] = InitialAttachmentFacts(tab, lease, obs, ShellSessionState.Live(c.id, ShellBoundary.BUSY, obs.at.owner))
                Outcome.Success(token)
            }
        }
    }
    override fun resolveInitial(token: InitialAttachmentToken, tab: TabId, expected: Location): Outcome<InitialAttachmentFacts> = synchronized(gate) {
        val facts = attachments[token] ?: return denied("Foreign/retired attachment")
        val c = leases[facts.lease] ?: return denied("Attachment lease released")
        val binding = (facts.observation.address as? AddressEvidence.Known)?.binding
        if (facts.tab != tab || c.claimedTab != tab || tabClaims[tab] !== facts.lease || c.observation != facts.observation || !c.ready || !c.controlLive || c.parentExited ||
            c.position?.owner != facts.shell.owner || binding != ShellBinding.Local(expected as? Location.Local ?: return denied("No local mapping"))) return denied("Stale attachment/tab/owner/path")
        Outcome.Success(facts)
    }
    override fun resolve(token: NavigationCommitToken, tab: TabId, request: NavigationRequestId): Outcome<NavigationCommitFacts> = synchronized(gate) {
        val (op, facts) = commits[token] ?: return denied("Foreign/retired navigation token")
        val c = op.context
        val final = op.directoryStatus as? DirectoryStatus.Final ?: return denied("No final directory receipt")
        if (facts.tab != tab || facts.request != request || operations[op.token] !== op || leases[tabClaims[tab]] !== c ||
            c.observation != facts.lastObserved || c.position?.owner != facts.lastObserved?.at?.owner ||
            c.position?.epoch != final.facts.afterEffect?.epoch || !c.controlLive || c.parentExited) return denied("Stale/unapplicable navigation capability")
        Outcome.Success(facts)
    }
    override suspend fun cancel(operation: DirectoryOperationToken): Outcome<Unit> = command(operation, "CD_CANCEL")
    override suspend fun cancel(operation: OwnerOperationToken): Outcome<Unit> = command(operation, "RETAIN_CANCEL")
    private suspend fun command(token: Any, kind: String, body: String = ""): Outcome<Unit> = withContext(Dispatchers.IO) {
        val op = synchronized(gate) { operations[token] ?: receipts[token] } ?: return@withContext denied("Foreign/retired operation")
        op.context.actor.withLock {
            if (!op.context.controlLive) return@withLock failed("Control lost; outcome held, no further request")
            if (op.directory != null && kind == "CD_CANCEL" && op.dispatch == DispatchState.WAITING_INPUT) {
                try { refuseUnsent(op.context, op, "LOCAL_CANCELLED_BEFORE_SEND"); return@withLock Outcome.Success(Unit) }
                catch (_: Exception) { lost(op.context, "Local cancellation journal uncertain"); return@withLock failed("Cancellation custody uncertain") }
            }
            if (op.consumed || op.ackSent || op.dispatch == DispatchState.LOCAL_REFUSED) return@withLock denied("Final already consumed/locally refused; no further send")
            try { checkWire(op.context.controlLive, "No request after channel loss"); store(record(op, "CANCEL_SUBMITTED")); NativeShell.write(op.context.handle, strictUtf8("$kind|${op.id}|$body", 16384), true); Outcome.Success(Unit) }
            catch (failure: Exception) { lost(op.context, failure.message ?: "Control lost"); failed("Control outcome unknown") }
        }
    }
    override suspend fun consume(receipt: DirectoryReceiptToken): Outcome<Unit> = consumeAny(receipt, "CD_ACK")
    override suspend fun consume(receipt: OwnerReceiptToken): Outcome<Unit> = consumeAny(receipt, "RETAIN_ACK")
    private suspend fun consumeAny(token: Any, kind: String): Outcome<Unit> {
        val op = synchronized(gate) { receipts[token] } ?: return denied("Foreign/retired receipt")
        return withContext(Dispatchers.IO) { op.context.actor.withLock {
            if (!op.settled() || op.consumed || op.ackSent) return@withLock denied("Final already consumed/pending ACK")
            try {
                checkWire(op.context.controlLive, "No ACK after channel loss")
                store(record(op, "FINAL_BEFORE_CONSUME")); op.ackSent = true
                NativeShell.write(op.context.handle, strictUtf8("$kind|${op.id}|${op.body ?: throw IOException("No final body")}", 16384), true)
                Outcome.Success(Unit)
            } catch (failure: Exception) { lost(op.context, failure.message ?: "Consume outcome unknown"); failed("Consume outcome unknown; final retained") }
        } }
    }

    override suspend fun retire(operation: DirectoryOperationToken): Outcome<DirectoryStatus> {
        val op = synchronized(gate) { operations[operation] } ?: return denied("Foreign/retired operation")
        return when (val result = retireAny(op)) { is Outcome.Failed -> result; is Outcome.Success -> Outcome.Success(op.directoryStatus) }
    }
    override suspend fun retire(operation: OwnerOperationToken): Outcome<OwnershipStatus> {
        val op = synchronized(gate) { operations[operation] } ?: return denied("Foreign/retired operation")
        return when (val result = retireAny(op)) { is Outcome.Failed -> result; is Outcome.Success -> Outcome.Success(op.ownershipStatus) }
    }
    private suspend fun retireAny(op: Operation): Outcome<Unit> = withContext(Dispatchers.IO) { op.context.actor.withLock {
        if (!op.consumed || !op.settled()) return@withLock denied("Pending/UNKNOWN/unconsumed outcome held")
        try {
            journal!!.retire(record(op, "").key, OwnerJournal.Record("${op.context.id.value}:retired:${op.id}", "TOMBSTONE", op.context.id.value, op.payload, "RETIRED_FINAL", op.body ?: "", true))
            synchronized(gate) { operations.remove(op.token); op.finalToken?.let { receipts.remove(it) }; commits.entries.removeAll { it.value.first === op } }
            op.context.entries.remove(op.id); Outcome.Success(Unit)
        } catch (_: Exception) { journalFailure = "Retirement journal uncertain"; failed("Retirement uncertain; knowledge retained") }
    } }
    override suspend fun observeOwner(lease: SessionLease, afterCursor: Long, emit: suspend (OwnerEvent) -> Unit): Outcome<Unit> {
        val c = context(lease) ?: return denied("Foreign/released lease")
        val reader = try { c.ledger.register(afterCursor) } catch (_: Exception) { return failed("Owner event cursor gap/capacity") }
        try { while (currentCoroutineContext().isActive) {
            val event = c.ledger.next(reader)
            if (event == null) {
                if (!c.controlLive) return failed("Owner stream ended; unresolved outcomes retained")
                delay(5)
            } else { emit(event); c.ledger.delivered(reader, event) }
        } } finally { c.ledger.release(reader) }
        return Outcome.Success(Unit)
    }
    override suspend fun observe(lease: SessionLease, afterCursor: Long, emit: suspend (DirectoryReported) -> Unit): Outcome<Unit> =
        observeOwner(lease, afterCursor) { if (it is OwnerEvent.Directory) emit(DirectoryReported(it.cursor, it.operation, it.status)) }

    private inner class Session(val c: Owned) : TerminalSession, RegisteredTerminalInput {
        override val id: SessionId get() = c.id
        private val registered = mutableMapOf<InputOrigin, InputWriter>()
        fun releaseRegistered() { for (w in registered.values.toList()) {
            synchronized(gate) { if (intents.values.none { it.writer === w } && tickets.values.none { it.intent.writer === w } && c.inFlightInput?.intent?.writer !== w) writers.remove(w) }
        }; registered.clear() }
        fun registerAll() { for (origin in InputOrigin.entries) beginWriter(origin) }
        private fun beginWriter(origin: InputOrigin): InputWriter? = synchronized(gate) { registered[origin] ?: (registerWriter(c.lease, origin) as? Outcome.Success)?.value?.also { registered[origin] = it } }
        override fun beginInput(origin: InputOrigin): Outcome<InputIntent> {
            val w = beginWriter(origin)
                ?: return denied("Writer registration unavailable")
            return this@PackagedTerminalOwner.beginInput(w)
        }
        override fun abandonInput(intent: InputIntent) = this@PackagedTerminalOwner.abandonInput(intent)
        override fun encodeInput(intent: InputIntent, encodedBytes: ByteArray) = enqueueInput(intent, encodedBytes)
        override suspend fun flushInput(ticket: InputTicket) = flush(ticket)
        override suspend fun writeInput(encodedBytes: ByteArray): Outcome<Unit> = denied("Registered input intent/ticket required")
        override suspend fun resize(size: TerminalSize): Outcome<Unit> = withContext(Dispatchers.IO) {
            try { size.validated(); NativeShell.resize(c.handle, size.rows, size.columns, size.pixelWidth, size.pixelHeight); Outcome.Success(Unit) }
            catch (_: Exception) { failed("PTY resize failed") }
        }
        override suspend fun observeOutput(emit: suspend (ByteArray) -> Unit): Outcome<Unit> {
            if (!c.outputObserver.compareAndSet(false, true)) return denied("Raw PTY already has its retained emulator consumer")
            try { for (bytes in c.output) emit(bytes); return Outcome.Success(Unit) }
            finally { c.outputObserver.set(false) }
        }
        override suspend fun observeEvents(emit: suspend (ShellEvent) -> Unit): Outcome<Unit> { c.display.collect { emit(it) } }
        override suspend fun requestDirectory(requestId: NavigationRequestId, location: Location): Outcome<Unit> {
            val observation = c.observation ?: return denied("No native observation")
            val known = observation.address as? AddressEvidence.Known ?: return denied("Unknown mapping")
            val target = (location as? Location.Local)?.navigationPath ?: return denied("Cross-context saga required")
            val next = synchronized(gate) { ++c.nextId }
            return when (val result = enqueue(c.lease, DirectoryRequestFacts(requestId, next, observation.at, known, target))) {
                is Outcome.Failed -> result; is Outcome.Success -> Outcome.Success(Unit)
            }
        }
        override suspend fun requestSafeBoundary(requestId: NavigationRequestId): Outcome<Unit> = denied("Use typed native ownership operations; no reusable SAFE reservation")
        override suspend fun close(): Outcome<Unit> = when (val result = release(c.lease)) { is Outcome.Failed -> result; is Outcome.Success -> Outcome.Success(Unit) }
    }

    private suspend fun accept(c: Owned, bytes: ByteArray) {
        val frame = c.protocol.parse(bytes)
        when (frame.kind) {
            "READY" -> { checkWire(!c.ready && frame.id == 0L && frame.body == "5.9.2-native7", "Supported native7 READY"); synchronized(gate) { checkWire(contexts.none { it !== c && it.id == frame.at.owner.session }, "Duplicate native session incarnation") }; c.ready = true; c.id = frame.at.owner.session }
            "CWD", "CWD_QUERY" -> {
                if (frame.kind == "CWD_QUERY") checkWire(c.snapshot != null && frame.id == c.snapshotId, "Uncorrelated snapshot")
                if (frame.kind == "CWD" && frame.id != 0L) checkWire(c.entries[frame.id]?.directory != null, "Unadmitted CD observation")
                val b = frame.body.split(','); checkWire(b.size == 4, "CWD framing")
                val address = NativeProtocol.mapping(b[1], b[2], b[3]) { logical -> ShellBinding.Local(Location.Local(AbsolutePath(logical))) }
                val observation = CwdObservation(frame.at, address, frame.id.takeIf { it != 0L && it < 900000000 })
                publishObservation(c, observation)
                if (frame.kind == "CWD_QUERY") { c.snapshot?.complete(observation); c.snapshot = null }
            }
            else -> acceptOperation(c, frame)
        }
        c.protocol.commit(frame); c.position = frame.at
        if (c.ready && !c.parentExited) c.display.value = ShellEvent.StateChanged(ShellSessionState.Live(c.id, ShellBoundary.BUSY, frame.at.owner))
    }
    private suspend fun publishObservation(c: Owned, observation: CwdObservation, emit: Boolean = true): ObservationToken {
        val at = observation.at
        val payload = when (val address = observation.address) {
            is AddressEvidence.Known -> "${at.owner.context},${at.owner.generation},${at.epoch},${at.sequence},${hex(address.logical.value)},${hex(address.physical.value)}"
            is AddressEvidence.Unknown -> "${at.owner.context},${at.owner.generation},${at.epoch},${at.sequence},UNKNOWN"
        }
        store(OwnerJournal.Record(c.startup, "SESSION_OBSERVATION", at.owner.session.value, payload, if (c.parentExited) "PARENT_EXITED_MEMBERS_UNKNOWN" else "OBSERVED"))
        c.observation = observation; c.position = observation.at
        val token = Observed()
        synchronized(gate) { checkWire(observations.size < 256, "Observation authority capacity; explicit retirement required"); observations[token] = c to observation }
        if (emit) publish(c) { OwnerEvent.Observed(it, observation, token) }
        return token
    }
    private suspend fun acceptOperation(c: Owned, f: NativeFrame) {
        val op = c.entries[f.id] ?: throw IOException("Unadmitted native operation report")
        when {
            f.kind.startsWith("CD_") -> acceptDirectory(c, op, f)
            f.kind.startsWith("RETAIN_") -> acceptOwnership(c, op, f)
            f.kind == "UNKNOWN" -> Unit // readiness is unknown, pending remains pending
            else -> throw IOException("Unsupported native operation report")
        }
    }
    private suspend fun acceptDirectory(c: Owned, op: Operation, f: NativeFrame) {
        val request = op.directory ?: throw IOException("Wrong request kind")
        if (f.kind in setOf("CD_INVALID", "CD_STALE", "CD_SLOT_BUSY", "CD_BUSY", "CD_STALE_ADMISSION", "CD_MAPPING_CHANGED", "CD_CONFLICT")) {
            checkWire(op.directoryStatus == DirectoryStatus.Sent && f.body.isEmpty(), "Uncorrelated protocol refusal")
            store(record(op, "REFUSED", f.kind, true)); op.body = f.kind; op.consumed = true; op.directoryStatus = DirectoryStatus.Refused(f.kind)
        } else {
            checkWire(f.kind in setOf("CD_QUEUED", "CD_RESULT", "CD_TOO_LATE", "CD_CONSUMED"), "Unsupported CD report")
            val b = f.body.split(','); checkWire(b.size == 16, "CD receipt framing")
            val n = (2..11).map { number(b[it], true) }
            checkWire(n[0] == request.observed.owner.context && n[1] == request.observed.owner.generation &&
                n[2] == request.observed.epoch && n[3] == request.observed.sequence && n[4] >= n[2] && n[5] >= n[3] && n[5] < f.at.sequence &&
                b[15] == hex(request.target.value), "Original CD owner/position/target/admission")
            val address = NativeProtocol.mapping(b[12], b[13], b[14]) { ShellBinding.Local(Location.Local(AbsolutePath(it))) }
            val effected = b[0] in setOf("APPLIED", "FAILED")
            val previous = op.directoryStatus as? DirectoryStatus.Final
            if (effected) {
                checkWire(n[6] >= n[4] && n[7] > n[6] && n[8] >= n[5] && n[8] < f.at.sequence &&
                    (b[0] == "APPLIED" && b[1] == "CD_APPLIED" && n[9] == 0L || b[0] == "FAILED" && b[1] == "CD_FAILED" && n[9] != 0L), "CD effect evidence")
                if (previous == null) checkWire(f.at.owner == request.observed.owner && f.at.epoch == n[7] && f.at.sequence == n[8] + 1, "First CD effect envelope")
            } else {
                checkWire(n.drop(6).all { it == 0L } && b[12] == "UNKNOWN" && b[13].isEmpty() && b[14].isEmpty() &&
                    (b[0] == "QUEUED" && b[1] == "NO_EFFECT" || b[0] == "CANCELLED" && b[1] == "CANCELLED_BEFORE_EFFECT" ||
                        b[0] == "REJECTED" && b[1] in setOf("STALE_OWNER", "SOURCE_CWD_CHANGED")), "Pre-effect CD evidence")
            }
            if (previous != null) checkWire(op.body == f.body, "Conflicting historical CD final")
            if (f.kind == "CD_QUEUED") checkWire(b[0] == "QUEUED" && previous == null, "Queued CD stage")
            else checkWire(b[0] != "QUEUED", "Final CD stage")
            if (f.kind == "CD_TOO_LATE") checkWire(effected, "Late cancellation is historical effect")
            if (f.kind == "CD_CONSUMED") {
                checkWire(previous != null && op.ackSent && op.body == f.body, "Correlated consume required")
                store(record(op, "CONSUMED", consumed = true)); op.consumed = true
                publish(c) { OwnerEvent.ConsumeReported(it, op.id) }; return
            }
            if (previous == null) {
                if (b[0] == "QUEUED") {
                    store(record(op, "QUEUED", f.body)); op.directoryStatus = DirectoryStatus.Queued(NativePosition(request.observed.owner, n[5], n[4]))
                } else {
                    val facts = DirectoryReceiptFacts(request, f.at, NativePosition(request.observed.owner, n[5], n[4]),
                        n[6].takeIf { effected }, if (effected) NativePosition(request.observed.owner, n[8], n[7]) else null,
                        DirectoryEffect.valueOf(b[0]), n[9].toInt().takeIf { effected }, address, b[1])
                    val token = DirectoryFinal(); store(record(op, b[0], f.body)); c.position = f.at
                    op.body = f.body; op.finalToken = token; op.directoryStatus = DirectoryStatus.Final(facts, token)
                    synchronized(gate) { receipts[token] = op }
                }
            }
        }
        publish(c) { OwnerEvent.Directory(it, op.token as DirectoryOperationToken, op.directoryStatus) }
    }
    private suspend fun acceptOwnership(c: Owned, op: Operation, f: NativeFrame) {
        val request = op.ownership ?: throw IOException("Wrong ownership request kind")
        var transferred: Pair<ObservationToken, CwdObservation>? = null
        if (f.kind in setOf("RETAIN_INVALID", "RETAIN_STALE", "RETAIN_BUSY", "RETAIN_SLOT_BUSY", "RETAIN_CONFLICT")) {
            checkWire(op.ownershipStatus == OwnershipStatus.Sent && f.body.isEmpty(), "Uncorrelated ownership refusal")
            store(record(op, "REFUSED", f.kind, true)); op.body = f.kind; op.consumed = true; op.ownershipStatus = OwnershipStatus.Refused(f.kind)
        } else {
            checkWire(f.kind in setOf("RETAIN_QUEUED", "RETAIN_RESULT", "RETAIN_TOO_LATE", "RETAIN_CONSUMED"), "Unsupported ownership report")
            val b = f.body.split(','); checkWire(b.size == 10, "Ownership receipt framing")
            val n = (2..7).map { number(b[it], true) }
            checkWire(n[0] == op.from.context && n[1] == op.from.generation, "Admitted from owner")
            val previous = op.ownershipStatus as? OwnershipStatus.Final
            var to: ShellOwner? = null; var address: AddressEvidence.Known? = null
            if (b[0] == "COMMITTED") {
                val effect = when (request.operation) { OwnerOperation.RETAIN -> "OWNER_TRANSFERRED"; OwnerOperation.ATTACH -> "TARGET_ATTACHED"; OwnerOperation.DETACH -> "TARGET_DETACHED"; OwnerOperation.REJOIN -> "SOURCE_REJOINED" }
                val role = when (request.operation) { OwnerOperation.RETAIN, OwnerOperation.DETACH -> OwnerRole.RETAINED; OwnerOperation.ATTACH -> OwnerRole.ATTACHED; OwnerOperation.REJOIN -> OwnerRole.ACTIVE }
                val accepts = when (request.operation) { OwnerOperation.RETAIN -> request.expected.owner.role in setOf(OwnerRole.ACTIVE, OwnerRole.ATTACHED); OwnerOperation.ATTACH -> request.expected.owner.role == OwnerRole.ACTIVE; OwnerOperation.DETACH -> request.expected.owner.role == OwnerRole.ATTACHED; OwnerOperation.REJOIN -> request.expected.owner.role == OwnerRole.RETAINED }
                checkWire(accepts && b[1] == effect && n[0] == request.expected.owner.context && n[1] == request.expected.owner.generation &&
                    n[2] == request.destinationContext && n[3] == n[1] + 1 && n[4] == request.expected.epoch && n[5] >= request.expected.sequence && n[5] < f.at.sequence &&
                    b[8] == hex(request.address.logical.value) && b[9] == hex(request.address.physical.value), "Ownership kind/payload/effect/mapping")
                to = ShellOwner(request.expected.owner.session, n[2], n[3], role); address = request.address
                if (previous == null) checkWire(f.at.owner == to && f.at.epoch == n[4] && f.at.sequence == n[5] + 1, "First ownership effect envelope")
            } else {
                checkWire(n[2] == request.destinationContext && n.drop(3).all { it == 0L } && b[8].isEmpty() && b[9].isEmpty() &&
                    (b[0] == "QUEUED" && b[1] == "NO_EFFECT" || b[0] == "CANCELLED" && b[1] == "CANCELLED_BEFORE_EFFECT" ||
                        b[0] == "REJECTED" && b[1] in setOf("STALE_SESSION", "STALE_OWNER", "STALE_EPOCH", "MAPPING_UNKNOWN_OR_CHANGED")), "Pre-effect owner evidence")
            }
            if (previous != null) checkWire(op.body == f.body, "Conflicting historical ownership final")
            if (f.kind == "RETAIN_QUEUED") checkWire(b[0] == "QUEUED" && previous == null, "Ownership queued type") else checkWire(b[0] != "QUEUED", "Ownership final type")
            if (f.kind == "RETAIN_TOO_LATE") checkWire(b[0] == "COMMITTED", "Late ownership cancel")
            if (f.kind == "RETAIN_CONSUMED") {
                checkWire(previous != null && op.ackSent && op.body == f.body, "Correlated owner consume required")
                store(record(op, "CONSUMED", consumed = true)); op.consumed = true
                publish(c) { OwnerEvent.ConsumeReported(it, op.id) }; return
            }
            if (previous == null) {
                if (b[0] == "QUEUED") {
                    store(record(op, "QUEUED", f.body)); op.ownershipStatus = OwnershipStatus.Queued
                } else {
                    val facts = OwnerReceipt(request, f.at, OwnershipEffect.valueOf(b[0]), op.from, to, n[4].takeIf { to != null }, n[5].takeIf { to != null }, address, b[1])
                    val token = OwnershipFinal(); store(record(op, b[0], f.body))
                    if (to != null && address != null) {
                        val observation = CwdObservation(f.at, address, op.id)
                        transferred = publishObservation(c, observation, false) to observation
                    }
                    c.position = f.at; op.body = f.body; op.finalToken = token
                    op.ownershipStatus = OwnershipStatus.Final(facts, token); synchronized(gate) { receipts[token] = op }
                }
            }
        }
        publish(c) { OwnerEvent.Ownership(it, op.token as OwnerOperationToken, op.ownershipStatus) }
        transferred?.let { (token, observation) -> publish(c) { OwnerEvent.Observed(it, observation, token) } }
    }
}
