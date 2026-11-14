package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class PrivateIoGatePhase { OPENING, DENY_ALL, CLOSING, CLOSED, CLOSE_FAILED }
data class PrivateIoGateSnapshot(val phase: PrivateIoGatePhase, val ownedResources: Int,
    val unconfirmedResources: Int, val failure: Failure?)

/** Actual opening captured before library/native/filesystem IO. Facts expose no paths,
 * descriptors or authority. A failed close never becomes healthy on a later no-op. */
class PrivateIoGateOpening internal constructor() {
    @Volatile private var actual: PrivateIoGate? = null
    private var closedBeforeAttach = false
    @Synchronized internal fun attach(gate: PrivateIoGate) {
        check(actual == null && !closedBeforeAttach); actual = gate
    }
    fun snapshot(): PrivateIoGateSnapshot = actual?.snapshot()
        ?: synchronized(this) { PrivateIoGateSnapshot(if (closedBeforeAttach) PrivateIoGatePhase.CLOSED else PrivateIoGatePhase.OPENING, 0, 0, null) }
    suspend fun closeAndJoin(): Outcome<Unit> {
        val owner = synchronized(this) { actual.also { if (it == null) closedBeforeAttach = true } }
        val negative = kotlinx.coroutines.currentCoroutineContext().fold(false) { deny, element -> deny || element is NegativeRetirementContext }
        if (negative || owner?.onSeekThread() == true) return Outcome.Failed(Failure(FailureCode.IO, "Cannot retire private root from owned operation"))
        return withContext(NonCancellable + Dispatchers.IO) {
            if (owner != null) { val joined = owner.closeSeekActors(); if (joined is Outcome.Failed) return@withContext joined }
            owner?.closeNow() ?: Outcome.Success(Unit)
        }
    }
}

/** Concrete process singleton. Opening DOES NOT enable a generic Local port. Actual
 * graph membership/sealing is separately coordinated; positive support remains false. */
class PrivateIoGate private constructor(private val opening: PrivateIoGateOpening) {
    internal val monitor = Any()
    private val closure = ReentrantLock()
    internal var nativeId = 0L; private set
    private var phase = PrivateIoGatePhase.OPENING
    private var failure: Failure? = null
    private var root: PrivateIoMember? = null
    private var selectedPrivateRouter: LocalPrivateReadRouter? = null
    private var evidenceContext: LocalStrictEvidenceContext? = null
    private var nativeLocal:NativeLocalIo?=null
    internal fun retainNativeLocal(actual:NativeLocalIo,context:LocalStrictEvidenceContext)=synchronized(monitor){
        requireEvidence(context);check(nativeLocal==null);nativeLocal=actual
    }
    private val resources = ArrayList<PrivateIoResource>()
    private val dispositions = java.util.IdentityHashMap<PrivateContentDisposition, Unit>()
    private val metadataDispositions = java.util.IdentityHashMap<PrivateMetadataDisposition,Unit>()
    internal fun retainMetadataDisposition(owner:PrivateMetadataDisposition)=synchronized(monitor){usable();check(dispositions.size+managedDispositions.size+treeDispositions.size+metadataDispositions.size+incompleteDispositions.size<32);metadataDispositions[owner]=Unit}
    internal fun retireMetadataDisposition(owner:PrivateMetadataDisposition)=synchronized(monitor){metadataDispositions.remove(owner);Unit}
    private val incompleteDispositions=java.util.IdentityHashMap<NativeIncompleteTreeDisposition,Unit>()
    internal fun retainIncompleteDisposition(actual:NativeIncompleteTreeDisposition)=synchronized(monitor){usable();check(dispositions.size+managedDispositions.size+treeDispositions.size+metadataDispositions.size+incompleteDispositions.size<32);incompleteDispositions[actual]=Unit}
    internal fun retireIncompleteDisposition(actual:NativeIncompleteTreeDisposition)=synchronized(monitor){check(incompleteDispositions.remove(actual)!=null);Unit}
    private val treeDispositions = java.util.IdentityHashMap<ManagedTreeDisposition, Unit>()
    internal fun retainTreeDisposition(owner:ManagedTreeDisposition)=synchronized(monitor){usable();check(dispositions.size+managedDispositions.size+treeDispositions.size+metadataDispositions.size+incompleteDispositions.size<32);treeDispositions[owner]=Unit}
    internal fun retireTreeDisposition(owner:ManagedTreeDisposition)=synchronized(monitor){treeDispositions.remove(owner);Unit}
    private val managedDispositions = java.util.IdentityHashMap<ManagedInputDisposition, Unit>()
    private val treeSourceWorks=java.util.IdentityHashMap<NativeTreeSourceWork,Unit>()
    internal fun retainTreeSourceWork(actual:NativeTreeSourceWork)=synchronized(monitor){usable();check(treeSourceWorks.size<1);treeSourceWorks[actual]=Unit}
    internal fun requireTreeSourceWork(actual:NativeTreeSourceWork)=synchronized(monitor){check(treeSourceWorks.containsKey(actual))}
    internal fun retireTreeSourceWork(actual:NativeTreeSourceWork)=synchronized(monitor){check(actual.rootMayRetire());check(treeSourceWorks.remove(actual)!=null);Unit}
    fun inspectTreeSourceWorks():List<NativeTreeSourceWorkSnapshot> = synchronized(monitor){treeSourceWorks.keys.toList()}.map{it.snapshot()}
    private val seekActors = java.util.IdentityHashMap<OwnedPrivateSeekable, Unit>()
    internal fun retainDisposition(owner: PrivateContentDisposition) = synchronized(monitor) { usable(); check(dispositions.size + managedDispositions.size + treeDispositions.size + metadataDispositions.size + incompleteDispositions.size < 32); dispositions[owner] = Unit }
    internal fun retireDisposition(owner: PrivateContentDisposition) = synchronized(monitor) { dispositions.remove(owner); Unit }
    internal fun retainManagedDisposition(owner: ManagedInputDisposition) = synchronized(monitor) { usable(); check(dispositions.size + managedDispositions.size + treeDispositions.size + metadataDispositions.size + incompleteDispositions.size < 32); managedDispositions[owner] = Unit }
    internal fun retireManagedDisposition(owner: ManagedInputDisposition) = synchronized(monitor) { managedDispositions.remove(owner); Unit }
    internal fun retainSeek(owner: OwnedPrivateSeekable) = synchronized(monitor) { usable(); check(seekActors.size < 32); seekActors[owner] = Unit }
    internal fun retireSeek(owner: OwnedPrivateSeekable) = synchronized(monitor) { seekActors.remove(owner); Unit }
    internal fun onSeekThread(): Boolean = synchronized(monitor) { nativeLocal?.onThread()==true || incompleteDispositions.keys.any{it.onOperationThread()} || treeSourceWorks.keys.any{it.onOperationThread()} || seekActors.keys.any { it.onOperationThread() } || treeDispositions.keys.any{it.onOperationThread()} || metadataDispositions.keys.any{it.onOperationThread()} }
    internal suspend fun closeSeekActors(): Outcome<Unit> {
        // Refuse new factories/actors/FD reservations BEFORE snapshotting actual
        // children. A child must not slip between that snapshot and root closure.
        synchronized(monitor) { if (phase == PrivateIoGatePhase.DENY_ALL) phase = PrivateIoGatePhase.CLOSING }
        for(work in synchronized(monitor){treeSourceWorks.keys.toList()}){
            if(work.closeAndJoin() is Outcome.Failed||!work.rootMayRetire())return Outcome.Failed(Failure(FailureCode.IO,"Actual tree source work/namespace retained"))
            synchronized(monitor){treeSourceWorks.remove(work)}
        }
        nativeLocal?.let{if(it.closeAndJoin() is Outcome.Failed){synchronized(monitor){failedClose()};return Outcome.Failed(Failure(FailureCode.IO,"Actual Local work remains unconfirmed"))}}
        for(owner in synchronized(monitor){metadataDispositions.keys.toList()})if(owner.closeAndJoin() is Outcome.Failed){synchronized(monitor){failedClose()};return Outcome.Failed(Failure(FailureCode.IO,"Actual metadata disposition remains unconfirmed"))}
        for(owner in synchronized(monitor){treeDispositions.keys.toList()})if(owner.closeAndJoin() is Outcome.Failed){synchronized(monitor){failedClose()};return Outcome.Failed(Failure(FailureCode.IO,"Actual TREE disposition remains unconfirmed"))}
        for (owner in synchronized(monitor) { managedDispositions.keys.toList() }) if (owner.closeAndJoin() is Outcome.Failed) {
            synchronized(monitor) { failedClose() }
            return Outcome.Failed(Failure(FailureCode.IO, "Actual managed disposition remains unconfirmed"))
        }
        val disposing = synchronized(monitor) { dispositions.keys.toList() }
        for (owner in disposing) if (owner.closeAndJoin() is Outcome.Failed) {
            synchronized(monitor) { failedClose() }
            return Outcome.Failed(Failure(FailureCode.IO, "Actual private disposition remains unconfirmed"))
        }
        val actual = synchronized(monitor) { seekActors.keys.toList() }
        actual.forEach { it.abort() }
        for (owner in actual) if (owner.closeAndJoin() is Outcome.Failed) {
            synchronized(monitor) { failedClose() }
            return Outcome.Failed(Failure(FailureCode.IO, "Actual private codec work remains unconfirmed"))
        }
        return Outcome.Success(Unit)
    }
    companion object {
        fun open(retain: (PrivateIoGateOpening) -> Unit): PrivateIoGate {
            val opening = PrivateIoGateOpening()
            retain(opening) // BEFORE library/native/FS acquisition.
            val gate = PrivateIoGate(opening); opening.attach(gate)
            synchronized(gate.monitor) {
                NativePrivateIo.load()
                gate.nativeId = nativeHandle(NativePrivateIo.create0())
                gate.phase = PrivateIoGatePhase.DENY_ALL
            }
            return gate
        }
    }
    internal fun usable() { check(phase == PrivateIoGatePhase.DENY_ALL && nativeId > 0 && failure == null) { "Private IO owner unavailable" } }
    internal fun reserve(resource: PrivateIoResource) = synchronized(monitor) {
        usable(); check(resources.size < 64) { "Private IO resource capacity reached" }
        resources += resource // BEFORE native slot allocation; no descriptor yet.
        resource.token = nativeHandle(NativePrivateIo.reserve0(nativeId))
    }
    internal fun selectPrivateRouter(router: LocalPrivateReadRouter, context: LocalStrictEvidenceContext) = synchronized(monitor) {
        usable(); require(evidenceContext === context); check(selectedPrivateRouter == null)
        selectedPrivateRouter = router
    }
    internal fun requireEvidence(context: LocalStrictEvidenceContext) = synchronized(monitor) { usable(); check(evidenceContext === context) }
    /** Binding continuity ONLY, never a whole-graph seal or absence-of-plain-IO proof. */
    fun validateStoreBinding(binding: PrivateIoStoreBinding, actualStore: Any) = synchronized(monitor) {
        usable(); binding.validate(this, actualStore)
    }
    internal fun forget(resource: PrivateIoResource) { resources.remove(resource) }
    internal fun failedClose() {
        if (failure == null) failure = Failure(FailureCode.IO, "Private descriptor closure remains unconfirmed")
    }
    fun snapshot(): PrivateIoGateSnapshot = synchronized(monitor) {
        PrivateIoGateSnapshot(phase, resources.size, resources.count { it.failedClose }, failure)
    }
    /** Android bootstrap ONLY. Inputs are facts frozen by App's actual private
     * Application owner, never caller authority or a generic user-path exception. */
    fun enrollAndroidApplicationRoot(packageName: String, expectedUid: Int, dataDir: String,
        retainOpening: (PrivateIoAndroidRootOpening) -> Unit): PrivateIoMember {
        require(packageName.length in 1..255 && expectedUid >= 0)
        val packageBytes = privatePathBytes("/$packageName").let { it.copyOfRange(1, it.size) }
        val path = privatePathBytes(dataDir)
        val owner = synchronized(monitor) {
            usable(); check(root == null)
            val member = PrivateIoMember(this, 0, Location.Local(AbsolutePath(dataDir.trimEnd('/') + "/no_backup")))
            root = member
            PrivateIoAndroidRootOpening(this, member).also {
                reserve(it.appDirectory); reserve(it.platformAnchor); reserve(member.resource)
            }
        }
        retainOpening(owner)
        synchronized(monitor) {
            owner.appDirectory.requireOpen(); owner.platformAnchor.requireOpen(); owner.member.resource.requireOpen()
            nativeResult(NativePrivateIo.androidRoot0(owner.appDirectory.token, owner.platformAnchor.token, packageBytes, expectedUid, path))
            nativeResult(NativePrivateIo.child0(owner.member.resource.token, owner.appDirectory.token, "no_backup".toByteArray(Charsets.US_ASCII), true))
            nativeResult(NativePrivateIo.androidChild0(owner.member.resource.token, owner.appDirectory.token, expectedUid))
            val actual = owner.member.resource.stat(true)
            actual.requireDirectory()
            val parent = owner.appDirectory.stat(true); parent.requireDirectory()
            check(parent.values[4] == expectedUid.toLong() && parent.values[2].toInt() and 0x1FF == 0x1C0) { "Actual app parent privacy changed" }
            val permissions = actual.values[2].toInt() and 0x1FF
            check(actual.values[4] == expectedUid.toLong() && permissions in setOf(0x1C0, 0x1F9)) { "Private no_backup owner/access invalid" }
            owner.recordFacts(parent, actual)
        }
        return owner.member
    }
    /** Once-only exact root. No realpath/canonical lookup and no ordinary FD here. */
    fun enrollRoot(path: Path, retain: (PrivateIoMember) -> Unit): PrivateIoMember {
        val bytes = privatePathBytes(path.toString())
        val member = synchronized(monitor) {
            usable(); check(root == null) { "Private root already registered" }
            PrivateIoMember(this, 0, Location.Local(AbsolutePath(path.toString()))).also { root = it; reserve(it.resource) }
        }
        retain(member)
        return synchronized(monitor) {
            member.resource.requireOpen()
            nativeResult(NativePrivateIo.open0(member.resource.token, bytes, true))
            member.resource.stat(true).requireDirectory(); member
        }
    }
    /** Bounded actual kernel context, retained before IO; missing/uncertain fails closed. */
    fun initializeEvidence(retain: (PrivateIoEvidenceOpening) -> Unit): LocalStrictEvidenceContext {
        val owner = synchronized(monitor) {
            usable(); check(evidenceContext == null)
            PrivateIoEvidenceOpening(this).also { reserve(it.resource) }
        }
        retain(owner)
        synchronized(monitor) { owner.resource.requireOpen() }
        return run {
            val bytes = ByteArray(38)
            try {
                val count = NativePrivateIo.boot0(owner.resource.token, bytes)
                if (count < 0) nativeError(-count)
                check(count == 37 && bytes[36] == 10.toByte())
                val text = String(bytes, 0, 36, Charsets.US_ASCII)
                require(java.util.UUID.fromString(text).toString() == text)
                if (owner.resource.closeNow() is Outcome.Failed) nativeError(5)
                LocalStrictEvidenceContext(this, text).also { synchronized(monitor) { usable(); evidenceContext = it } }
            } finally { bytes.fill(0) }
        }
    }
    internal fun ownerMayClose(resource: PrivateIoResource): Boolean = synchronized(monitor) {
        failure == null && resources.none { it !== resource && it.kind == PrivateIoResourceKind.AUXILIARY }
    }
    internal fun closeNow(): Outcome<Unit> = closure.withLock {
        val plan = synchronized(monitor) {
            if (phase == PrivateIoGatePhase.CLOSED) return Outcome.Success(Unit)
            phase = PrivateIoGatePhase.CLOSING
            resources.toList().asReversed()
        }
        // No registry/inspection lock across raw close. All aux must settle BEFORE
        // intentionally attempting ANY primary lock. Unknown closure retains exclusion.
        for (resource in plan.filter { it.kind == PrivateIoResourceKind.AUXILIARY }) resource.closeNow()
        if (synchronized(monitor) { failure != null || resources.any { it.kind == PrivateIoResourceKind.AUXILIARY } })
            return closeRefused()
        for (resource in plan.filter { it.kind == PrivateIoResourceKind.METADATA }) resource.closeNow()
        if (synchronized(monitor) { failure != null || resources.any { it.kind != PrivateIoResourceKind.OWNER_LOCK } })
            return closeRefused()
        for (resource in plan.filter { it.kind == PrivateIoResourceKind.OWNER_LOCK }) {
            if (resource.closeNow() is Outcome.Failed) return closeRefused()
        }
        val id = synchronized(monitor) {
            if (failure != null || resources.isNotEmpty()) return closeRefused()
            nativeId
        }
        if (id > 0 && (try { NativePrivateIo.closeGate0(id) } catch (_: Throwable) { -1 }) != 0) return closeRefused()
        return synchronized(monitor) { nativeId = 0; phase = PrivateIoGatePhase.CLOSED; Outcome.Success(Unit) }
    }
    private fun closeRefused(): Outcome<Unit> = synchronized(monitor) {
        failedClose(); phase = PrivateIoGatePhase.CLOSE_FAILED; Outcome.Failed(failure!!)
    }
    suspend fun closeAndJoin(): Outcome<Unit> = opening.closeAndJoin()
}

/** Purpose selects a bounded operation, not caller-supplied graph authority. */
enum class PrivateIoFilePurpose { SNAPSHOT_READ, SNAPSHOT_UPDATE, TEMP_NEW, OWNER_LOCK }

class PrivateIoMember internal constructor(internal val gate: PrivateIoGate, private val depth: Int, internal val sourceLocation: Location.Local) {
    internal val resource = PrivateIoResource(gate, PrivateIoResourceKind.METADATA)
    fun child(rawName: String, createIfMissing: Boolean = false, retain: (PrivateIoMember) -> Unit): PrivateIoMember {
        val bytes = privateComponentBytes(rawName)
        val child = synchronized(gate.monitor) {
            gate.usable(); resource.requireOpen(); require(depth < 16)
            PrivateIoMember(gate, depth + 1, Location.Local(AbsolutePath(sourceLocation.navigationPath.value.trimEnd('/') + "/" + rawName))).also { gate.reserve(it.resource) }
        }
        retain(child)
        return synchronized(gate.monitor) {
            child.resource.requireOpen()
            nativeResult(NativePrivateIo.child0(child.resource.token, resource.token, bytes, createIfMissing))
            child.resource.stat(true).requireDirectory(); child
        }
    }
    fun listNames(maxEntries: Int, retain: (PrivateIoDirectoryOpening) -> Unit): List<String> {
        require(maxEntries in 1..4096)
        val opening = synchronized(gate.monitor) {
            resource.requireOpen(); PrivateIoDirectoryOpening(gate).also { gate.reserve(it.resource) }
        }
        retain(opening)
        val bytes = ByteArray(Math.multiplyExact(maxEntries, 257))
        try {
            val used = synchronized(gate.monitor) {
                resource.requireOpen(); opening.resource.requireOpen()
                nativeResult(NativePrivateIo.directory0(opening.resource.token, resource.token))
                NativePrivateIo.listNames0(opening.resource.token, maxEntries, bytes).also { if (it < 0) nativeResult(-it) }
            }
            val names = LinkedHashSet<String>(); var offset = 0
            while (offset < used) {
                check(used - offset >= 2)
                val n = (bytes[offset].toInt() and 255) * 256 + (bytes[offset + 1].toInt() and 255); offset += 2
                check(n in 1..255 && n <= used - offset)
                val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes, offset, n)).toString()
                rawComponent(text); check(names.add(text) && names.size <= maxEntries); offset += n
            }
            if (opening.close() is Outcome.Failed) nativeError(5)
            return java.util.Collections.unmodifiableList(names.toList())
        } catch (primary: Throwable) {
            if (opening.close() is Outcome.Failed) primary.addSuppressed(java.io.IOException("Actual private directory close remains unconfirmed"))
            throw primary
        } finally { bytes.fill(0) }
    }
    /** Metadata-only exact held namespace probe; Missing is explicit, never parsed text. */
    fun probe(rawName: String, retain: (PrivateIoProbeOpening) -> Unit): PrivateIoProbe {
        val bytes = privateComponentBytes(rawName)
        val owner = synchronized(gate.monitor) {
            resource.requireOpen()
            PrivateIoProbeOpening(gate).also { gate.reserve(it.resource) }
        }
        retain(owner)
        val result = synchronized(gate.monitor) {
            resource.requireOpen(); owner.resource.requireOpen()
            when (val error = NativePrivateIo.probe0(owner.resource.token, resource.token, bytes)) {
                2 -> PrivateIoProbe.Missing
                0 -> {
                    val values = owner.resource.stat(true).values
                    val type = when (values[2].toInt() and 0xF000) { 0x8000 -> PrivateIoNodeType.REGULAR; 0x4000 -> PrivateIoNodeType.DIRECTORY; 0xA000 -> PrivateIoNodeType.SYMLINK; else -> PrivateIoNodeType.OTHER }
                    PrivateIoProbe.Present(type, values[6].takeIf { it >= 0 }, values[2].toInt(), values[4], values[5])
                }
                else -> nativeError(error)
            }
        }
        if (owner.close() is Outcome.Failed) nativeError(5)
        return result
    }
    /** Factory must bind its SAME concrete returned store before exposure. A caller
     * object or this token alone cannot establish audited whole-graph coverage. */
    fun bindStore(ownerLock: PrivateIoFile, actualStore: Any): PrivateIoStoreBinding = synchronized(gate.monitor) {
        resource.requireOpen()
        require(ownerLock.member === this)
        ownerLock.requireActualOwnerLock()
        PrivateIoStoreBinding.issue(this, ownerLock, actualStore)
    }
    /** Exact held directory sync. Opening is retained before ordinary directory IO. */
    fun forceDirectory(retain: (PrivateIoFileOpening) -> Unit) {
        val directory = synchronized(gate.monitor) {
            resource.requireOpen()
            PrivateIoFile(this, PrivateIoFilePurpose.SNAPSHOT_READ, "").also { gate.reserve(it.resource) }
        }
        retain(directory.opening)
        synchronized(gate.monitor) {
            resource.requireOpen(); directory.resource.requireOpen()
            nativeResult(NativePrivateIo.directory0(directory.resource.token, resource.token))
            directory.force()
        }
        directory.close()
    }
    /** Private snapshot replacement only. Caller persists intent before this operation.
     * Same-UID stat/rename races and uncertain submission are not eliminated. */
    fun replace(source: PrivateIoFile, targetName: String, retain: (PrivateIoFileOpening) -> Unit) {
        require(source.member === this && source.rawName.isNotEmpty())
        val from = privateComponentBytes(source.rawName); val to = privateComponentBytes(targetName)
        val target = synchronized(gate.monitor) {
            check(source.metadataDisposition==null)
            resource.requireOpen(); source.resource.requireOpen()
            PrivateIoFile(this, PrivateIoFilePurpose.SNAPSHOT_READ, targetName).also { gate.reserve(it.resource) }
        }
        retain(target.opening)
        synchronized(gate.monitor) {
            check(source.metadataDisposition==null)
            target.resource.requireOpen(); source.resource.requireOpen(); resource.requireOpen()
            nativeResult(NativePrivateIo.replace0(resource.token, source.resource.token, target.resource.token, from, to))
        }
        target.close()
    }
    /** Private CONTROL cleanup only; original store privately proves its cap/row
     * post-native and durable-disposition authority before invoking this sink. */
    suspend fun removeMetadata(file:PrivateIoFile,retain:(PrivateMetadataDisposition)->Unit):Outcome<Unit> {
        val actual=try{synchronized(gate.monitor){
            require(file.member===this && file.rawName.isNotEmpty());file.requireMetadataPurpose()
            if(file.metadataDisposition!=null)return Outcome.Failed(Failure(FailureCode.IO,"Metadata disposition already attempted; no retry"))
            PrivateMetadataDisposition(this,file).also{file.metadataDisposition=it}
        }}catch(cancel:java.util.concurrent.CancellationException){throw cancel}catch(_:Exception){return Outcome.Failed(Failure(FailureCode.DENIED,"Original private metadata authority unavailable"))}
        return actual.start(retain)
    }
    fun claimFile(rawName: String, purpose: PrivateIoFilePurpose, retain: (PrivateIoFileOpening) -> Unit): PrivateIoFile {
        val bytes = privateComponentBytes(rawName)
        val file = synchronized(gate.monitor) {
            gate.usable(); resource.requireOpen()
            PrivateIoFile(this, purpose, rawName).also { gate.reserve(it.resource) }
        }
        retain(file.opening) // Before metadata/ordinary OPEN and outside locks.
        return synchronized(gate.monitor) {
            resource.requireOpen(); file.resource.requireOpen()
            nativeResult(NativePrivateIo.control0(file.resource.token, resource.token, bytes, purpose.ordinal))
            file.resource.stat(false).requireRegular(); file
        }
    }
}

class PrivateIoFileOpening internal constructor(private val file: PrivateIoFile) {
    /** IO-thread-only synchronous result, same concrete once-only closure. */
    fun close(): Outcome<Unit> = file.resource.closeNow()
    fun snapshot(): PrivateIoGateSnapshot = file.member.gate.snapshot()
    suspend fun closeAndJoin(): Outcome<Unit> = file.closeAndJoin()
}

/** Exact native channel. No FD/PFD/FileChannel escapes. Each synchronous operation is
 * serialized with closure; async consumers must retain/join their actual task. */
class PrivateIoFile internal constructor(internal val member: PrivateIoMember, private val purpose: PrivateIoFilePurpose, internal val rawName: String,closeActual:(Long)->Int=NativePrivateIo::closeSlot0) : AutoCloseable {
    internal val resource = PrivateIoResource(member.gate, if (purpose == PrivateIoFilePurpose.OWNER_LOCK) PrivateIoResourceKind.OWNER_LOCK else PrivateIoResourceKind.AUXILIARY,closeActual)
    @Volatile internal var metadataDisposition:PrivateMetadataDisposition?=null
    internal fun requireMetadataPurpose(){require(purpose==PrivateIoFilePurpose.SNAPSHOT_READ || purpose==PrivateIoFilePurpose.SNAPSHOT_UPDATE)}
    fun verifyMetadataDisposition(actual:PrivateMetadataDisposition):Outcome<Unit> =
        if(metadataDisposition===actual)actual.verifyOriginal(this)else Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Foreign metadata disposition"))
    internal val opening = PrivateIoFileOpening(this)
    internal fun requireActualOwnerLock() {
        check(purpose == PrivateIoFilePurpose.OWNER_LOCK)
        resource.stat(false).requireRegular() // Confirms actual successful native acquisition; opening callback cannot bind early.
    }
    fun size(): Long = synchronized(member.gate.monitor) { check(metadataDisposition==null);resource.stat(false).size }
    fun read(position: Long, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int {
        require(position >= 0); bounds(buffer, offset, length); require(length <= 32768)
        if (length == 0) return 0
        val owned = ByteArray(length)
        return try { synchronized(member.gate.monitor) {
            check(metadataDisposition==null);resource.requireOpen()
            val n = NativePrivateIo.read0(resource.token, owned, length, position)
            if (n < 0) nativeError(-n)
            check(n <= length)
            if (n > 0) owned.copyInto(buffer, offset, 0, n)
            if (n == 0) -1 else n
        } } finally { owned.fill(0) }
    }
    fun write(position: Long, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        require(position >= 0); bounds(bytes, offset, length); require(length <= 32768)
        check(purpose != PrivateIoFilePurpose.SNAPSHOT_READ)
        if (length == 0) return 0
        val owned = bytes.copyOfRange(offset, offset + length)
        return try { synchronized(member.gate.monitor) {
            check(metadataDisposition==null);resource.requireOpen()
            val n = NativePrivateIo.write0(resource.token, owned, position)
            if (n < 0) nativeError(-n)
            check(n in 1..length); n
        } } finally { owned.fill(0) }
    }
    fun force() = synchronized(member.gate.monitor) {
        check(metadataDisposition==null);resource.requireOpen(); nativeResult(NativePrivateIo.force0(resource.token))
    }
    override fun close() { if (resource.closeNow() is Outcome.Failed) nativeError(5) }
    suspend fun closeAndJoin(): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) {
        resource.closeNow()
    }
}

internal enum class PrivateIoResourceKind { METADATA, AUXILIARY, OWNER_LOCK }
internal class PrivateIoResource(private val gate: PrivateIoGate, val kind: PrivateIoResourceKind = PrivateIoResourceKind.AUXILIARY, private val closeActual: (Long) -> Int = NativePrivateIo::closeSlot0) {
    var token = 0L
    var failedClose = false; private set
    private var closed = false
    private var closeAttempted = false
    fun requireOpen() { gate.usable(); check(!closed && !closeAttempted && token > 0) }
    fun stat(metadata: Boolean): PrivateIoStat {
        requireOpen(); val values = LongArray(16)
        nativeResult(NativePrivateIo.stat0(token, metadata, values))
        return PrivateIoStat(values)
    }
    fun closeNow(): Outcome<Unit> {
        val actual = synchronized(gate.monitor) {
            if (closed) return Outcome.Success(Unit)
            if (kind == PrivateIoResourceKind.OWNER_LOCK && !gate.ownerMayClose(this))
                return Outcome.Failed(Failure(FailureCode.IO, "Private primary lock retained for unsettled dependencies"))
            if (closeAttempted) return Outcome.Failed(Failure(FailureCode.IO, "Private resource closure remains unconfirmed"))
            closeAttempted = true
            token
        }
        val result = try { if (actual > 0) closeActual(actual) else 0 } catch (_: Throwable) { -1 }
        return synchronized(gate.monitor) {
            if (result == 0) { closed = true; gate.forget(this); Outcome.Success(Unit) }
            else if (result == -16) { closeAttempted = false; Outcome.Failed(Failure(FailureCode.IO, "Actual private readers remain; no close attempted")) }
            else { failedClose = true; gate.failedClose(); Outcome.Failed(Failure(FailureCode.IO, "Private resource closure remains unconfirmed")) }
        }
    }

}
internal class PrivateIoStat(val values: LongArray) {
    val size get() = values[6]
    fun requireDirectory() { check(values[2].toInt() and 0xF000 == 0x4000) { "Private member is not an ordinary directory" } }
    fun requireRegular() { check(values[2].toInt() and 0xF000 == 0x8000) { "Private member is not an ordinary file" } }
}
private fun nativeHandle(value: Long): Long { if (value <= 0) nativeError((-value).toInt()); return value }
internal fun nativeResult(error: Int) { if (error != 0) nativeError(error) }
private fun nativeError(error: Int): Nothing = throw StorageFailure(Failure(
    when (error) { 1, 13 -> FailureCode.DENIED; 2 -> FailureCode.NOT_FOUND; 16, 17 -> FailureCode.CONFLICT; 22 -> FailureCode.INVALID_INPUT; 40, 95 -> FailureCode.UNSUPPORTED; else -> FailureCode.IO },
    "Native private IO refused or unavailable (errno $error)"))
internal fun privatePathBytes(value: String): ByteArray {
    require(value.length in 1..4096 && value.startsWith('/') && '\u0000' !in value)
    val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
    require(encoded.remaining() <= 4096)
    return ByteArray(encoded.remaining()).also { encoded.get(it) }
}
internal fun privateComponentBytes(value: String): ByteArray {
    rawComponent(value); require(value.length <= 255)
    val encoded = privatePathBytes("/$value")
    return encoded.copyOfRange(1, encoded.size).also { require(it.size <= 255) }
}
internal object NativePrivateIo {
    private var loaded = false
    @Synchronized fun load() { if (!loaded) { System.loadLibrary("filexplorer_storage_noreplace"); loaded = true } }
    external fun androidChild0(slot: Long, parent: Long, uid: Int): Int
    external fun androidRoot0(slot: Long, anchor: Long, packageName: ByteArray, uid: Int, dataDir: ByteArray): Int
    external fun listNames0(slot: Long, maxEntries: Int, output: ByteArray): Int
    external fun managedSession0(root: Long, owner: Long): Long
    external fun managedCreate0(session: Long, slot: Long, parent: Long, name: ByteArray): Int
    external fun managedClaim0(session: Long, producer: Long, total: Long): Long
    external fun managedPermit0(session: Long, producer: Long, consumer: Long, cap: Long): Long
    external fun managedBorrow0(session: Long, slot: Long, producer: Long, consumer: Long, permit: Long): Int
    external fun managedFreeze0(session: Long, producer: Long, consumer: Long): Int
    external fun treeValidateHash0(slot:Long,digest:ByteArray):Int
    external fun treeWork0(node:Int):Int
    external fun metadataRemove0(file:Long,parent:Long,directory:Long,name:ByteArray):Int
    external fun userMetadata0(slot:Long,path:ByteArray):Int
    external fun userChild0(slot:Long,parent:Long,name:ByteArray):Int
    external fun userPosix0(slot:Long):Int
    external fun userPromote0(slot:Long,directory:Boolean):Int
    external fun userPromoteRead0(slot:Long):Int
    external fun userReadPolicy0(slot:Long):Int
    external fun userRead0(slot:Long,buffer:ByteArray,length:Int,offset:Long):Int
    external fun userLink0(slot:Long,output:ByteArray):Int
    external fun userNext0(slot:Long,maxEntries:Int,output:ByteArray):Int
    external fun userSame0(held:Long,named:Long):Int
    external fun userFacts0(slot:Long,output:LongArray):Int
    external fun userCreateFile0(slot:Long,parent:Long,name:ByteArray):Int
    external fun userWrite0(slot:Long,input:ByteArray,offset:Long):Int
    external fun userUnlinkFile0(parent:Long,file:Long,name:ByteArray):Int
    external fun metadataRetire0(file:Long,directory:Long):Int
    external fun treeInspectCurrent0(session:Long,slot:Long,node:Int):Int
    external fun treeFutureFreeze0(session:Long,consumer:Long,neverClaimed:Boolean):Int
    external fun treeRemove0(session:Long,consumer:Long,slot:Long,node:Int):Int
    external fun treeRetire0(session:Long,consumer:Long):Int
    external fun treeCatalog0(catalog:Long,anchor:Long,owner:Long):Long
    external fun treeClaim0(session:Long,cap:Long):Long
    external fun treePermit0(session:Long,consumer:Long,node:Int,cap:Long):Long
    external fun treeBorrow0(session:Long,consumer:Long,permit:Long,slot:Long):Int
    external fun treeConsumerFreeze0(session:Long,consumer:Long):Int
    external fun treeManifestAttempt0():Int
    external fun treeIncompleteWriter0(slot:Long,written:Long):Int
    external fun treeIncompleteFreeze0(anchor:Long):Int
    external fun treeIncompleteInspect0(slot:Long,anchor:Long,node:Int):Int
    external fun treeIncompleteFinish0():Long
    external fun treeIncompleteDisposeBegin0(session:Long,permit:Long):Int
    external fun treeIncompleteValidate0(session:Long,permit:Long,slot:Long,node:Int):Int
    external fun treeIncompleteRemove0(session:Long,permit:Long,slot:Long,node:Int):Int
    external fun treeIncompleteRetire0(session:Long,permit:Long):Int
    external fun treeIncompletePermitValid0(permit:Long):Int
    external fun treeFreeze0(anchor:Long):Int
    external fun treeInspect0(slot:Long,anchor:Long,node:Int):Int
    external fun treeFinish0():Int
    external fun treeEntry0(node:Int,facts:IntArray,digest:ByteArray):Int
    external fun treeCreate0(slot:Long,anchor:Long,parent:Int,name:ByteArray,directory:Boolean):Int
    external fun treeNode0(slot:Long):Int
    external fun treeStat0(node:Int,out:LongArray):Int
    external fun treeSeal0(slot:Long,expected:LongArray,digest:ByteArray):Int
    external fun contentDispose0(producer: Long, parent: Long, slot: Long): Int
    external fun managedDispose0(session: Long, producer: Long, parent: Long, slot: Long, consumer: Long): Int
    external fun managedDisposed0(session: Long, producer: Long): Int
    external fun managedRetired0(session: Long, producer: Long): Int
    external fun contentRetired0(producer: Long): Int
    external fun contentDisposed0(producer: Long): Int
    external fun contentBorrow0(slot: Long, producer: Long): Int
    external fun contentFreeze0(producer: Long): Int
    external fun contentCreate0(slot: Long, parent: Long, name: ByteArray): Int
    external fun contentSeal0(slot: Long, expected: LongArray, digest: ByteArray): Int
    external fun probe0(slot: Long, parent: Long, name: ByteArray): Int
    external fun directory0(slot: Long, parent: Long): Int
    external fun replace0(parent: Long, source: Long, target: Long, from: ByteArray, to: ByteArray): Int
    external fun boot0(slot: Long, output: ByteArray): Int
    external fun create0(): Long
    external fun reserve0(owner: Long): Long
    external fun open0(slot: Long, path: ByteArray, protect: Boolean): Int
    external fun child0(slot: Long, parent: Long, name: ByteArray, create: Boolean): Int
    external fun control0(slot: Long, parent: Long, name: ByteArray, mode: Int): Int
    external fun stat0(slot: Long, metadata: Boolean, output: LongArray): Int
    external fun read0(slot: Long, output: ByteArray, length: Int, position: Long): Int
    external fun write0(slot: Long, input: ByteArray, position: Long): Int
    external fun force0(slot: Long): Int
    external fun closeSlot0(slot: Long): Int
    external fun closeGate0(owner: Long): Int
    external fun facts0(owner: Long): Long
}

/** Genuine held context only, never a graph/admission/disposal permit. */
class LocalStrictEvidenceContext internal constructor(internal val issuer: PrivateIoGate, internal val bootId: String) {
    override fun toString() = "LocalStrictEvidenceContext(kernelBootObserved=true)"
}
class PrivateIoEvidenceOpening internal constructor(private val gate: PrivateIoGate) {
    internal val resource = PrivateIoResource(gate)
    fun snapshot(): PrivateIoGateSnapshot = gate.snapshot()
    suspend fun closeAndJoin(): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) {
        resource.closeNow()
    }
}

/** Opaque exact factory/store/resource linkage. Not a capability granting IO, a route
 * certificate, managed-input authority or proof of coverage beyond these resources. */
class PrivateIoStoreBinding private constructor(
    private val member: PrivateIoMember,
    private val owner: PrivateIoFile,
    private val actualStore: Any,
) {
    internal fun validate(gate: PrivateIoGate, store: Any) {
        require(member.gate === gate && actualStore === store)
        member.resource.requireOpen()
        owner.requireActualOwnerLock()
    }
    internal fun catalogOwner(member: PrivateIoMember, store: Any): PrivateIoFile {
        requireMember(member); validate(member.gate, store); return owner
    }
    internal fun requireMember(selected: PrivateIoMember) { require(member === selected) }
    internal companion object {
        fun issue(member: PrivateIoMember, owner: PrivateIoFile, store: Any) = PrivateIoStoreBinding(member, owner, store)
    }
    override fun toString() = "PrivateIoStoreBinding(opaque)"
}

enum class PrivateIoNodeType { REGULAR, DIRECTORY, SYMLINK, OTHER }
sealed interface PrivateIoProbe {
    data object Missing : PrivateIoProbe
    data class Present(val type: PrivateIoNodeType, val size: Long?, val mode: Int, val uid: Long, val gid: Long) : PrivateIoProbe
}
class PrivateIoProbeOpening internal constructor(private val gate: PrivateIoGate) {
    internal val resource = PrivateIoResource(gate, PrivateIoResourceKind.METADATA)
    fun snapshot(): PrivateIoGateSnapshot = gate.snapshot()
    /** IO-thread-only synchronous once-close, not an admission/settlement proof. */
    fun close(): Outcome<Unit> = resource.closeNow()
    suspend fun closeAndJoin(): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) { resource.closeNow() }
}

data class PrivateIoAndroidRootFacts(val appMode: Int, val appUid: Long, val appDevice: Long, val appInode: Long,
    val childMode: Int, val childUid: Long, val childDevice: Long, val childInode: Long)
class PrivateIoAndroidRootOpening internal constructor(private val gate: PrivateIoGate, internal val member: PrivateIoMember) {
    @Volatile private var observedFacts: PrivateIoAndroidRootFacts? = null
    internal fun recordFacts(app: PrivateIoStat, child: PrivateIoStat) {
        observedFacts = PrivateIoAndroidRootFacts(app.values[2].toInt(), app.values[4], app.values[0], app.values[1],
            child.values[2].toInt(), child.values[4], child.values[0], child.values[1])
    }
    /** Actual held numeric facts only; never a graph or exported-FD absence proof. */
    fun facts(): PrivateIoAndroidRootFacts? = observedFacts
    internal val appDirectory = PrivateIoResource(gate, PrivateIoResourceKind.METADATA)
    internal val platformAnchor = PrivateIoResource(gate, PrivateIoResourceKind.METADATA)
    fun snapshot(): PrivateIoGateSnapshot = gate.snapshot()
    /** Original gate/capsule owns the root: drain dependencies through the gate, not
     * independent metadata/primary closers that could erase uncertain child custody. */
    suspend fun closeAndJoin(): Outcome<Unit> = gate.closeAndJoin()
}

class PrivateIoDirectoryOpening internal constructor(private val gate: PrivateIoGate) {
    internal val resource = PrivateIoResource(gate)
    fun snapshot(): PrivateIoGateSnapshot = gate.snapshot()
    fun close(): Outcome<Unit> = resource.closeNow()
    suspend fun closeAndJoin(): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) { resource.closeNow() }
}
