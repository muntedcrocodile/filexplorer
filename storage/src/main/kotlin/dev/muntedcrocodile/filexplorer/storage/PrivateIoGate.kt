package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Path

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
    suspend fun closeAndJoin(): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) {
        val owner = synchronized(this@PrivateIoGateOpening) { actual.also { if (it == null) closedBeforeAttach = true } }
        owner?.closeNow() ?: Outcome.Success(Unit)
    }
}

/** Concrete process singleton. Opening DOES NOT enable a generic Local port. Actual
 * graph membership/sealing is separately coordinated; positive support remains false. */
class PrivateIoGate private constructor(private val opening: PrivateIoGateOpening) {
    internal val monitor = Any()
    private var nativeId = 0L
    private var phase = PrivateIoGatePhase.OPENING
    private var failure: Failure? = null
    private var root: PrivateIoMember? = null
    private var evidenceContext: LocalStrictEvidenceContext? = null
    private val resources = ArrayList<PrivateIoResource>()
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
    /** Once-only exact root. No realpath/canonical lookup and no ordinary FD here. */
    fun enrollRoot(path: Path, retain: (PrivateIoMember) -> Unit): PrivateIoMember {
        val bytes = privatePathBytes(path.toString())
        val member = synchronized(monitor) {
            usable(); check(root == null) { "Private root already registered" }
            PrivateIoMember(this, 0).also { root = it; reserve(it.resource) }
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
        return synchronized(monitor) {
            owner.resource.requireOpen()
            val bytes = ByteArray(38)
            try {
                val count = NativePrivateIo.boot0(owner.resource.token, bytes)
                if (count < 0) nativeError(-count)
                check(count == 37 && bytes[36] == 10.toByte())
                val text = String(bytes, 0, 36, Charsets.US_ASCII)
                require(java.util.UUID.fromString(text).toString() == text)
                if (owner.resource.closeNow() is Outcome.Failed) nativeError(5)
                LocalStrictEvidenceContext(this, text).also { evidenceContext = it }
            } finally { bytes.fill(0) }
        }
    }
    internal fun closeNow(): Outcome<Unit> = synchronized(monitor) {
        if (phase == PrivateIoGatePhase.CLOSED) return@synchronized Outcome.Success(Unit)
        phase = PrivateIoGatePhase.CLOSING
        for (resource in resources.toList().asReversed()) resource.closeNow()
        if (failure != null || resources.isNotEmpty()) {
            failedClose(); phase = PrivateIoGatePhase.CLOSE_FAILED
            return@synchronized Outcome.Failed(failure!!)
        }
        if (nativeId > 0) {
            if ((try { NativePrivateIo.closeGate0(nativeId) } catch (_: Throwable) { -1 }) != 0) {
                failedClose(); phase = PrivateIoGatePhase.CLOSE_FAILED
                return@synchronized Outcome.Failed(failure!!)
            }
            nativeId = 0
        }
        phase = PrivateIoGatePhase.CLOSED; Outcome.Success(Unit)
    }
    suspend fun closeAndJoin(): Outcome<Unit> = opening.closeAndJoin()
}

/** Purpose selects a bounded operation, not caller-supplied graph authority. */
enum class PrivateIoFilePurpose { SNAPSHOT_READ, SNAPSHOT_UPDATE, TEMP_NEW, OWNER_LOCK }

class PrivateIoMember internal constructor(internal val gate: PrivateIoGate, private val depth: Int) {
    internal val resource = PrivateIoResource(gate)
    fun child(rawName: String, createIfMissing: Boolean = false, retain: (PrivateIoMember) -> Unit): PrivateIoMember {
        val bytes = privateComponentBytes(rawName)
        val child = synchronized(gate.monitor) {
            gate.usable(); resource.requireOpen(); require(depth < 16)
            PrivateIoMember(gate, depth + 1).also { gate.reserve(it.resource) }
        }
        retain(child)
        return synchronized(gate.monitor) {
            child.resource.requireOpen()
            nativeResult(NativePrivateIo.child0(child.resource.token, resource.token, bytes, createIfMissing))
            child.resource.stat(true).requireDirectory(); child
        }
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
            resource.requireOpen(); source.resource.requireOpen()
            PrivateIoFile(this, PrivateIoFilePurpose.SNAPSHOT_READ, targetName).also { gate.reserve(it.resource) }
        }
        retain(target.opening)
        synchronized(gate.monitor) {
            target.resource.requireOpen(); source.resource.requireOpen(); resource.requireOpen()
            nativeResult(NativePrivateIo.replace0(resource.token, source.resource.token, target.resource.token, from, to))
        }
        target.close()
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
    fun snapshot(): PrivateIoGateSnapshot = file.member.gate.snapshot()
    suspend fun closeAndJoin(): Outcome<Unit> = file.closeAndJoin()
}

/** Exact native channel. No FD/PFD/FileChannel escapes. Each synchronous operation is
 * serialized with closure; async consumers must retain/join their actual task. */
class PrivateIoFile internal constructor(internal val member: PrivateIoMember, private val purpose: PrivateIoFilePurpose, internal val rawName: String) : AutoCloseable {
    internal val resource = PrivateIoResource(member.gate)
    internal val opening = PrivateIoFileOpening(this)
    internal fun requireActualOwnerLock() {
        check(purpose == PrivateIoFilePurpose.OWNER_LOCK)
        resource.stat(false).requireRegular() // Confirms actual successful native acquisition; opening callback cannot bind early.
    }
    fun size(): Long = synchronized(member.gate.monitor) { resource.stat(false).size }
    fun read(position: Long, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int {
        require(position >= 0); bounds(buffer, offset, length); require(length <= 32768)
        if (length == 0) return 0
        val owned = ByteArray(length)
        return try { synchronized(member.gate.monitor) {
            resource.requireOpen()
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
            resource.requireOpen()
            val n = NativePrivateIo.write0(resource.token, owned, position)
            if (n < 0) nativeError(-n)
            check(n in 1..length); n
        } } finally { owned.fill(0) }
    }
    fun force() = synchronized(member.gate.monitor) {
        resource.requireOpen(); nativeResult(NativePrivateIo.force0(resource.token))
    }
    override fun close() = synchronized(member.gate.monitor) {
        if (resource.closeNow() is Outcome.Failed) nativeError(5)
    }
    suspend fun closeAndJoin(): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) {
        synchronized(member.gate.monitor) { resource.closeNow() }
    }
}

internal class PrivateIoResource(private val gate: PrivateIoGate) {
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
        if (closed) return Outcome.Success(Unit)
        if (!closeAttempted) {
            closeAttempted = true
            val result = try { if (token > 0) NativePrivateIo.closeSlot0(token) else 0 } catch (_: Throwable) { -1 }
            if (result == 0) { closed = true; gate.forget(this); return Outcome.Success(Unit) }
            failedClose = true; gate.failedClose()
        }
        return Outcome.Failed(Failure(FailureCode.IO, "Private resource closure remains unconfirmed"))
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
private fun privateComponentBytes(value: String): ByteArray {
    rawComponent(value); require(value.length <= 255)
    val encoded = privatePathBytes("/$value")
    return encoded.copyOfRange(1, encoded.size).also { require(it.size <= 255) }
}
internal object NativePrivateIo {
    private var loaded = false
    @Synchronized fun load() { if (!loaded) { System.loadLibrary("filexplorer_storage_noreplace"); loaded = true } }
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
        synchronized(gate.monitor) { resource.closeNow() }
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
    internal companion object {
        fun issue(member: PrivateIoMember, owner: PrivateIoFile, store: Any) = PrivateIoStoreBinding(member, owner, store)
    }
    override fun toString() = "PrivateIoStoreBinding(opaque)"
}
