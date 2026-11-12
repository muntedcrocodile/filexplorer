package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class EditorInputPhase { PREPARING, SEALED, ATTENTION }
data class EditorInputSnapshot(val id: String, val phase: EditorInputPhase, val expectedBytes: Long,
    val input: PrivateEditorInput?, val recovered: Boolean, val failure: Failure?) {
    override fun toString() = "EditorInputSnapshot(id=$id, phase=$phase, bytes=$expectedBytes, recovered=$recovered)"
}
/** Concrete private preparation owner, not user-content authority or a raw file descriptor. */
interface OwnedEditorInput { fun snapshot(): EditorInputSnapshot }

/** Private exclusive-owner state only. Never accepts a user path or traverses/removes unknown
 * entries. The custody intent is fsynced BEFORE creating its unique input. Reopened descriptors
 * are retention facts, not adopted immutable-file authority: validation/actual evidence is still
 * mandatory. Same-UID hostile races are outside this private-directory trust boundary. */
internal class PrivateInputCustody(private val root: Path, private val io: CoroutineDispatcher,
    private val opening: DraftStoreOpening) {
    private class Owner(val planned: PrivateEditorInput, recovered: Boolean = false) : OwnedEditorInput {
        @Volatile var state = EditorInputSnapshot(planned.id, EditorInputPhase.PREPARING, planned.bytes, null, recovered, null)
        @Volatile var file: FileChannel? = null
        @Volatile var unconfirmedClose = false
        @Volatile var authority: EditorInputAuthority? = null
        override fun snapshot() = state
    }
    private val owners = ConcurrentHashMap<String, Owner>()
    private val reserveLock = Any()
    private val trackedChannels = ConcurrentHashMap.newKeySet<FileChannel>()
    @Volatile private var uncertainChannelClose = false
    @Volatile private var closed = false
    @Volatile private var ledgerPoisoned = false
    private var channelReservations = 0
    /** New staging/validation resources retain the actual FileChannel if close throws. Never
     * retry that object's underlying possibly reused OS descriptor or clear it with a no-op. */
    private fun <T> tracked(path: Path, vararg options: OpenOption, action: (FileChannel) -> T): T {
        synchronized(reserveLock) {
            if (closed || uncertainChannelClose || channelReservations >= 128) fail(FailureCode.IO, "Private input IO owner is unsettled or full")
            channelReservations++
        }
        val file = try { FileChannel.open(path,*options) } catch (error: Throwable) {
            synchronized(reserveLock) { channelReservations-- }; throw error
        }
        trackedChannels += file
        var primary: Throwable? = null
        try { return action(file) } catch (error: Throwable) { primary=error;throw error }
        finally {
            try { file.close();trackedChannels.remove(file);synchronized(reserveLock){channelReservations--} }
            catch (error: Throwable) {
                uncertainChannelClose=true
                for(owner in owners.values) owner.state=owner.state.copy(phase=EditorInputPhase.ATTENTION,
                    failure=Failure(FailureCode.IO,"Private input channel close unconfirmed; actual store owner retained"))
                if(primary==null)throw error else primary.addSuppressed(IOException("Private input auxiliary channel close unconfirmed"))
            }
        }
    }
    init {
        opening.queryDirectory("input-custody-*.bin") { entries ->
            for (entry in entries) {
                require(owners.size < 64) { "Private input custody capacity exceeded" }
                val owner = load(entry)
                require(entry.fileName.toString() == "input-custody-${owner.planned.id}.bin")
                require(owners.putIfAbsent(owner.planned.id, owner) == null)
            }
        }
    }
    private fun input(id: String) = root.resolve("input-$id.bin")
    private fun manifest(id: String) = root.resolve("input-custody-$id.bin")
    private fun syncRoot() { tracked(root, READ) { it.force(true) } }
    fun snapshots(): List<EditorInputSnapshot> = owners.values.map { it.snapshot() }
    fun authority(id:String):EditorInputAuthority? { require(UUID.fromString(id).toString()==id);return owners[id]?.authority }
    fun facts():List<PrivateInputFacts> = owners.values.map{owner->
        owner.authority?.facts(owner.state.recovered)?.let{if(ledgerPoisoned)it.copy(attention=FailureCode.IO)else it} ?: PrivateInputFacts(owner.planned.id,null,null,owner.planned.bytes,owner.planned.digest,null,false,null,null,false,owner.state.recovered,null)
    }
    fun recordAuthority(candidate:EditorInputAuthority) {
        val owner=owners[candidate.input.id] ?: fail(FailureCode.NOT_FOUND,"Actual retained input owner not found")
        synchronized(owner){
            if(closed||ledgerPoisoned||uncertainChannelClose||owner.unconfirmedClose||owner.file!=null)fail(FailureCode.IO,"Private input IO owner is unsettled")
            require(owner.planned==candidate.input&&owner.state.input==candidate.input)
            val old=owner.authority
            if(old==null){
                require((!owner.state.recovered&&candidate.capture==InputAuthorityCapture.FRESH_OWNED&&candidate.phase==PrivateInputPhase.PREPARED)||
                    (candidate.capture==InputAuthorityCapture.RECORDED_DRAFT&&candidate.phase==PrivateInputPhase.COMPLETED)) {
                    "Sparse recovered metadata cannot manufacture positive input authority"
                }
            }else{
                require(old.sameContext(candidate)&&(old.job==null||old.job==candidate.job))
                val allowed=when(old.phase){
                    PrivateInputPhase.PREPARED->setOf(PrivateInputPhase.PREPARED,PrivateInputPhase.SUBMITTING)
                    PrivateInputPhase.SUBMITTING->setOf(PrivateInputPhase.TRACKING,PrivateInputPhase.UNKNOWN)
                    PrivateInputPhase.TRACKING->setOf(PrivateInputPhase.TRACKING,PrivateInputPhase.UNKNOWN,PrivateInputPhase.COMPLETED)
                    PrivateInputPhase.UNKNOWN->setOf(PrivateInputPhase.UNKNOWN,PrivateInputPhase.TRACKING)
                    PrivateInputPhase.COMPLETED->setOf(PrivateInputPhase.COMPLETED)
                    PrivateInputPhase.DISPOSING,PrivateInputPhase.DISPOSED->emptySet()
                }
                require(candidate.phase in allowed)
            }
            // Publish memory only AFTER durable sidecar acknowledgement. Failed persistence keeps
            // prior exact authority and the actual artifact, never an unacknowledged new baseline.
            try{persist(owner,candidate);owner.authority=candidate}catch(error:Throwable){ledgerPoisoned=true;throw error}
        }
    }
    fun closeCustody() = synchronized(reserveLock) {
        if (uncertainChannelClose || channelReservations != 0 || trackedChannels.isNotEmpty() ||
            owners.values.any { it.file != null || it.unconfirmedClose || (it.state.phase == EditorInputPhase.PREPARING && !it.state.recovered) })
            fail(FailureCode.IO, "Private input work/closure is unsettled; store owner retained")
        closed=true
    }
    /** Takes an already-owned copy frozen by FileDraftStore BEFORE its operation scope. */
    suspend fun stageFrozen(owned: ByteArray, retain: (OwnedEditorInput) -> Unit): PrivateEditorInput {
        require(owned.size <= 64 * 1024 * 1024)
        if (closed || ledgerPoisoned || uncertainChannelClose) fail(FailureCode.IO, "Private input owner is closed or unsettled")
        try {
            val id = UUID.randomUUID().toString()
            val planned = PrivateEditorInput(id, Location.Local(AbsolutePath(input(id).toAbsolutePath().toString())), sha(owned), owned.size.toLong())
            val owner = Owner(planned)
            synchronized(reserveLock) {
                if (closed || ledgerPoisoned || uncertainChannelClose) fail(FailureCode.IO, "Private input owner is closed or unsettled")
                if (owners.size >= 64) fail(FailureCode.UNSUPPORTED, "Retained private input capacity is full")
                owners[id] = owner
            }
            try {
                retain(owner) // actual holder BEFORE dispatch/filesystem effects
                return withContext(io) {
                    persist(owner)
                    currentCoroutineContext().ensureActive()
                    val file = FileChannel.open(input(id), CREATE_NEW, WRITE, LinkOption.NOFOLLOW_LINKS)
                    owner.file = file // capture actual channel before any further suspension
                    var primary: Throwable? = null
                    try {
                        Files.setPosixFilePermissions(input(id), PosixFilePermissions.fromString("rw-------"))
                        var offset = 0
                        while (offset < owned.size) {
                            currentCoroutineContext().ensureActive()
                            val n = minOf(65536, owned.size-offset); val buffer = ByteBuffer.wrap(owned, offset, n)
                            while (buffer.hasRemaining()) {
                                currentCoroutineContext().ensureActive()
                                if (file.write(buffer) <= 0) fail(FailureCode.IO, "Private immutable input write made no progress")
                            }
                            offset += n
                        }
                        Files.setPosixFilePermissions(input(id), PosixFilePermissions.fromString("r--------"))
                        file.force(true)
                    } catch (error: Throwable) { primary = error; throw error }
                    finally {
                        try { file.close(); owner.file = null }
                        catch (error: Throwable) {
                            owner.unconfirmedClose = true // sticky; NEVER retry a possibly reused FD/no-op close
                            if (primary == null) throw error else primary.addSuppressed(IOException("Private input channel close unconfirmed"))
                        }
                    }
                    syncRoot()
                    owner.state = EditorInputSnapshot(id, EditorInputPhase.SEALED, planned.bytes, planned, false, null)
                    persist(owner)
                    planned
                }
            } catch (error: Throwable) {
                owner.state = owner.state.copy(phase = EditorInputPhase.ATTENTION,
                    failure = Failure(FailureCode.IO, "Private input preparation/delivery failed; concrete custody retained"))
                // Intent already names the actual private artifact. Never erase/clean it on failure.
                // If attention persistence fails, the last durable PREPARING/SEALED record remains.
                withContext(NonCancellable + io) {
                    try { persist(owner) } catch (_: Throwable) { /* registry + prior intent retained; original failure stays primary */ }
                }
                throw error
            }
        } finally { owned.fill(0) }
    }
    /** Returns false only for a legacy input with no retained preparation record. */
    fun validateOwned(input: PrivateEditorInput, checkpoint: () -> Unit): Boolean {
        val owner=owners[input.id] ?: return false
        synchronized(owner) {
            require(owner.planned==input && owner.state.input==input)
            if(owner.unconfirmedClose||uncertainChannelClose)fail(FailureCode.IO,"Private input channel close remains uncertain")
            require(input.bytes in 0..64L*1024*1024)
            val digest=MessageDigest.getInstance("SHA-256")
            tracked(this.input(input.id),READ,LinkOption.NOFOLLOW_LINKS){file->
                if(file.size()!=input.bytes)fail(FailureCode.CHANGED,"Private editor input length changed")
                val buffer=ByteBuffer.allocate(65536);var count=0L
                while(true){
                    checkpoint();val allowed=minOf(65536L,input.bytes-count+1).toInt();buffer.clear();buffer.limit(allowed)
                    val n=file.read(buffer)
                    if(n < -1||n==0||n>allowed)fail(FailureCode.IO,"Private input validation returned invalid count")
                    if(n==-1){if(count!=input.bytes)fail(FailureCode.CHANGED,"Private input ended early");break}
                    if(n>input.bytes-count)fail(FailureCode.CHANGED,"Private input grew beyond retained byte bound")
                    count+=n;buffer.flip();digest.update(buffer)
                }
            }
            val actual=Digest(ChecksumAlgorithm.SHA256,digest.digest().joinToString(""){"%02x".format(it)})
            if(actual!=input.digest)fail(FailureCode.CHANGED,"Private immutable input digest changed")
        }
        return true
    }
    fun requireReleasable(input: PrivateEditorInput) {
        if(closed||uncertainChannelClose||trackedChannels.isNotEmpty())fail(FailureCode.IO,"Private input owner is closed or unsettled")
        val owner = owners[input.id] ?: return
        if(owner.authority!=null)fail(FailureCode.UNSUPPORTED,"Observed private input requires an enforced consumer reservation; legacy release is unavailable")
        require(owner.planned == input && !owner.unconfirmedClose && owner.file == null)
    }
    fun released(input: PrivateEditorInput) {
        val owner = owners[input.id] ?: return // legacy inputs have no new custody manifest
        requireReleasable(input)
        Files.delete(manifest(input.id)); syncRoot(); owners.remove(input.id, owner)
    }
    private fun persist(owner: Owner, authority:EditorInputAuthority?=owner.authority) {
        val payload = ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use {
            it.writeInt(2); it.writeUTF(owner.planned.id); it.writeLong(owner.planned.bytes); it.writeUTF(owner.planned.digest.hex)
            it.writeUTF(owner.state.phase.name); it.writeBoolean(owner.state.input != null)
            val record=authority?.let(DraftCodec::encodeInputAuthority)
            it.writeInt(record?.size ?: 0);record?.let(it::write)
        } }.toByteArray()
        val bytes = MessageDigest.getInstance("SHA-256").digest(payload) + payload
        val pending = root.resolve("input-custody-pending-${UUID.randomUUID()}")
        tracked(pending, CREATE_NEW, WRITE, LinkOption.NOFOLLOW_LINKS) { file ->
            Files.setPosixFilePermissions(pending, PosixFilePermissions.fromString("rw-------"))
            val buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) if (file.write(buffer) <= 0) throw IOException("Private custody write stalled")
            file.force(true)
        }
        Files.move(pending, manifest(owner.planned.id), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncRoot()
    }
    private fun load(path: Path): Owner {
        val bytes = opening.queryFile(path,arrayOf<OpenOption>(READ,LinkOption.NOFOLLOW_LINKS)) { file ->
            val count=file.size();require(count in 36..(DraftCodec.MAX_INPUT_AUTHORITY_BYTES+4096).toLong())
            val buffer = ByteBuffer.allocate(count.toInt()); while (buffer.hasRemaining()) require(file.read(buffer) > 0)
            require(file.read(ByteBuffer.allocate(1)) == -1)
            buffer.array()
        }
        val payload = bytes.copyOfRange(32, bytes.size)
        require(MessageDigest.isEqual(bytes.copyOfRange(0,32),MessageDigest.getInstance("SHA-256").digest(payload)))
        return DataInputStream(ByteArrayInputStream(payload)).use {
            val version=it.readInt();require(version in 1..2)
            val id = it.readUTF(); require(UUID.fromString(id).toString() == id)
            val count = it.readLong(); require(count in 0..64L*1024*1024)
            val digest = Digest(ChecksumAlgorithm.SHA256, it.readUTF()); val phase = EditorInputPhase.valueOf(it.readUTF())
            val hasInput = when (it.readUnsignedByte()) { 0 -> false; 1 -> true; else -> error("Invalid private custody flag") }
            val authority=if(version>=2){
                val size=it.readInt();require(size in 0..DraftCodec.MAX_INPUT_AUTHORITY_BYTES&&size<=it.available())
                if(size==0)null else ByteArray(size).let{bytes->it.readFully(bytes);DraftCodec.decodeInputAuthority(bytes)}
            }else null
            require(it.available() == 0 && (phase != EditorInputPhase.SEALED || hasInput))
            val planned = PrivateEditorInput(id, Location.Local(AbsolutePath(input(id).toAbsolutePath().toString())), digest, count)
            require(authority==null||authority.input==planned)
            Owner(planned, true).also { owner -> owner.authority=authority;owner.state = EditorInputSnapshot(id, phase, count, if (hasInput) planned else null, true,
                if (phase == EditorInputPhase.ATTENTION || phase == EditorInputPhase.PREPARING) Failure(FailureCode.AMBIGUOUS_OUTCOME,"Recovered private preparation requires explicit reconciliation; no automatic cleanup/adoption") else null) }
        }
    }
}
