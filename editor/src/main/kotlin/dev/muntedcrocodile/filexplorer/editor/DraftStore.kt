package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.util.UUID

@JvmInline value class DraftId(val value: String) { init { UUID.fromString(value) } }
data class EditDelta(val offset: Int, val removed: String, val inserted: String,
    val beforeFormat: TextFormat? = null, val afterFormat: TextFormat? = null) {
    override fun toString() = "EditDelta(offset=$offset, removed=${removed.length}, inserted=${inserted.length})"
}
enum class SavePolicy { REQUIRE_ATOMIC, EXPLICIT_NON_ATOMIC_RISK }
enum class SaveState { SUBMITTING, TRACKING_JOB, NEEDS_ATTENTION, COMPLETED, PREPARED }
data class PrivateEditorInput(val id: String, val location: Location, val digest: Digest, val bytes: Long,
    val managedRef: ManagedInputRef? = null)
data class SaveAttempt(val input: PrivateEditorInput, val source: SourceObject, val draftRevision: Long,
    val policy: SavePolicy, val state: SaveState, val jobId: JobId? = null, val failure: Failure? = null,
    val observedAuthorization: ObservedSaveAuthorization? = null)
data class DraftRecord(val id: DraftId, val source: ObservedObject, val text: String, val format: TextFormat,
    val revision: Long, val baselineDigest: Digest, val contentDigest: Digest,
    val undo: List<EditDelta>, val redo: List<EditDelta>, val save: SaveAttempt? = null, val historyLimited: Boolean = false,
    val observedOrigin: ObservedDraftOrigin? = null) {
    override fun toString() = "DraftRecord(id=$id, revision=$revision)"
}

/** Private app state only. Implementations must commit atomically/durably or throw, keep inputs
 * immutable, fail closed on corrupt records, and exclude other owners. No user-content write API. */
interface DraftStore : Closeable {
    suspend fun ids(): List<DraftId>
    suspend fun load(id: DraftId): DraftRecord?
    suspend fun commit(record: DraftRecord)
    suspend fun stage(bytes: ByteArray): PrivateEditorInput
    /** Explicit native reservation mode only. The actual issuer opening must be
     * captured before compaction/copy/hash/dispatch; no bytes or production here.
     * Unsupported/missing callback is never permission to use another staging path. */
    fun reserveOwnedInput(expectedBytes:Long,expectedDigest:Digest,retain:(OwnedEditorInput)->Unit):Outcome<OwnedEditorInput> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original editor reservation unavailable"))
    suspend fun prepareReservedOwnedInput(original:OwnedEditorInput,bytes:ByteArray):PrivateEditorInput =
        fail(FailureCode.UNSUPPORTED,"Original reserved editor preparation unavailable")
    /** SAME original issuer's never-invoked opening only; no partial cleanup,
     * missing-resource inference, ledger authority, native deletion or retry. */
    suspend fun settleUnstartedOwnedInput(original:OwnedEditorInput,retain:(OwnedEditorInputUnstartedSettlement)->Unit):Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original editor unstarted settlement unavailable"))
    suspend fun verifyUnstartedOwnedInputSettlement(original:OwnedEditorInput,actual:OwnedEditorInputUnstartedSettlement):Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original editor unstarted verification unavailable"))
    /** Separate retained preparation seam. Legacy stage is never assumed delivery-safe. */
    suspend fun stageOwned(bytes: ByteArray, retain: (OwnedEditorInput) -> Unit): PrivateEditorInput =
        fail(FailureCode.UNSUPPORTED, "Owned private editor staging unavailable")
    /** SAME original store owner only. The issuer must join its original preparation
     * and validate original pre-stage bytes/hash before publishing the existing input.
     * No facts-only lookup, authority ledger, submit, retry or disposal is implied. */
    suspend fun recoverOwnedInput(original:OwnedEditorInput,retain:(PrivateEditorInput)->Unit):Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original owned editor preparation recovery unavailable"))
    /** Original live catalog-issued value only. Persisted IDs/paths cannot reconstruct it. */
    fun managedInput(input: PrivateEditorInput): PreparedManagedInput? = null
    fun inputPreparations(): List<EditorInputSnapshot> = emptyList()
    fun supportsInputLedger():Boolean = false
    suspend fun recordInputAuthority(authority:EditorInputAuthority):Unit = fail(FailureCode.UNSUPPORTED,"Private input ledger unavailable")
    suspend fun inputAuthority(inputId:String):EditorInputAuthority? = fail(FailureCode.UNSUPPORTED,"Private input ledger unavailable")
    fun privateInputFacts():List<PrivateInputFacts> = emptyList()
    suspend fun validate(input: PrivateEditorInput)
    /** Allowed only after editor has durably recorded verified job completion. */
    suspend fun release(input: PrivateEditorInput)
}
internal fun sha(bytes: ByteArray) = Digest(ChecksumAlgorithm.SHA256, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })

/** Use an app-private root with an existing durable parent. Lifetime lock excludes duplicate owners.
 * Private staging addresses use exact local locations solely for consumption by FileWorkspace jobs. */
class FileDraftStore internal constructor(private val root: Path, inputIo: CoroutineDispatcher,
    private val opening: DraftStoreOpening) : DraftStore {
    constructor(root: Path) : this(root, Dispatchers.IO, DraftStoreOpening(root))
    internal constructor(root: Path, inputIo: CoroutineDispatcher) : this(root,inputIo,DraftStoreOpening(root))
    private var inputCustody: PrivateInputCustody? = null
    private fun inputs() = inputCustody ?: fail(FailureCode.IO,"Private draft construction did not complete")
    init {
        opening.attach(this)
        try {
            opening.initializeRoot()
            inputCustody = PrivateInputCustody(root,inputIo,opening)
            opening.completed()
        } catch(error:Throwable) { opening.failed(error); throw error }
    }
    companion object {
        /** Retain actual opening BEFORE dispatch/root/cursor/manifest/owner-FD IO. Parent keeps
         * this closer until completed store registration; cancellation never discards custody. */
        suspend fun open(root: Path, retain: (DraftStoreOpening) -> Unit): FileDraftStore =
            openOwned(root,Dispatchers.IO,NioDraftOpeningIo,retain)
        internal suspend fun openOwned(root: Path,inputIo: CoroutineDispatcher,io: DraftOpeningIo,
            retain: (DraftStoreOpening) -> Unit): FileDraftStore {
            val opening=DraftStoreOpening(root,io)
            try {
                retain(opening)
                return withContext(inputIo) {
                    opening.factory(currentCoroutineContext()[Job]!!)
                    FileDraftStore(root,inputIo,opening)
                }
            } catch(primary:Throwable) {
                withContext(NonCancellable+Dispatchers.IO) {
                    if(opening.closeAndJoin() is Outcome.Failed)opening.attachRetention(primary)
                }
                throw primary
            }
        }
    }
    private suspend fun <T> state(action:suspend()->T):T = withContext(Dispatchers.IO) {
        val token=opening.begin(currentCoroutineContext()[Job])
        try{action()}finally{opening.end(token)}
    }
    private fun sync(path: Path) { opening.queryFile(path,arrayOf<OpenOption>(READ)){it.force(true)} }
    internal fun closeInputCustody() { inputCustody?.closeCustody() }
    private fun record(id: DraftId) = root.resolve("draft-${id.value}.bin")
    private fun input(id: String): Path { UUID.fromString(id); return root.resolve("input-$id.bin") }
    override suspend fun ids(): List<DraftId> = state {
        opening.queryDirectory("draft-*.bin") { stream -> stream.map { DraftId(it.fileName.toString().removePrefix("draft-").removeSuffix(".bin")) } }
    }
    override suspend fun load(id: DraftId): DraftRecord? = state {
        val path = record(id)
        if (!Files.exists(path)) null else {
            val context=currentCoroutineContext()
            val bytes=opening.queryFile(path,arrayOf<OpenOption>(READ,LinkOption.NOFOLLOW_LINKS)){file->
                val count=file.size();require(count in 36..DraftCodec.MAX_BYTES)
                val buffer=ByteBuffer.allocate(count.toInt())
                while(buffer.hasRemaining()){context.ensureActive();require(file.read(buffer)>0)}
                context.ensureActive();require(file.read(ByteBuffer.allocate(1)) == -1)
                buffer.array()
            }
            DraftCodec.decode(bytes).also { require(it.id == id) }
        }
    }
    override suspend fun commit(record: DraftRecord) = state {
        val bytes = DraftCodec.encode(record)
        val pending = root.resolve("pending-${UUID.randomUUID()}")
        val context=currentCoroutineContext()
        opening.queryFile(pending,arrayOf<OpenOption>(CREATE_NEW,WRITE,LinkOption.NOFOLLOW_LINKS)) { file ->
            Files.setPosixFilePermissions(pending, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) { context.ensureActive(); file.write(buffer) }
            file.force(true)
        }
        Files.move(pending, record(record.id), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        sync(root)
    }
    override suspend fun stage(bytes: ByteArray): PrivateEditorInput = state {
        val id = UUID.randomUUID().toString(); val path = input(id)
        val context=currentCoroutineContext()
        opening.queryFile(path,arrayOf<OpenOption>(CREATE_NEW,WRITE,LinkOption.NOFOLLOW_LINKS)) { file ->
            var offset = 0
            while (offset < bytes.size) {
                context.ensureActive()
                val count = minOf(64 * 1024, bytes.size - offset); val buffer = ByteBuffer.wrap(bytes, offset, count)
                while (buffer.hasRemaining()) file.write(buffer)
                offset += count
            }
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("r--------"))
            file.force(true)
        }
        // No method ever reopens an input for writing. It remains private and unique even if cancellation wins delivery.
        sync(root)
        PrivateEditorInput(id, Location.Local(AbsolutePath(path.toAbsolutePath().toString())), sha(bytes), bytes.size.toLong())
    }
    override suspend fun stageOwned(bytes: ByteArray, retain: (OwnedEditorInput) -> Unit):PrivateEditorInput {
        opening.available();require(bytes.size<=64*1024*1024)
        val owned=bytes.copyOf() // freeze before even entering the per-operation coroutine scope
        try{return coroutineScope {
            val token=opening.begin(currentCoroutineContext()[Job])
            try{inputs().stageFrozen(owned,retain)}finally{opening.end(token)}
        }}finally{owned.fill(0)}
    }
    override fun inputPreparations() = inputs().snapshots()
    override fun supportsInputLedger() = true
    override suspend fun recordInputAuthority(authority:EditorInputAuthority) = state { inputs().recordAuthority(authority) }
    override suspend fun inputAuthority(inputId:String):EditorInputAuthority? = state { inputs().authority(inputId) }
    override fun privateInputFacts() = inputs().facts()
    override suspend fun validate(input: PrivateEditorInput) = state {
        val context=currentCoroutineContext()
        if(inputs().validateOwned(input){context.ensureActive()})return@state
        val path = input(input.id)
        require(input.location == Location.Local(AbsolutePath(path.toAbsolutePath().toString())))
        if (Files.size(path) != input.bytes) fail(FailureCode.CHANGED, "Private editor input length changed")
        val digest = MessageDigest.getInstance("SHA-256")
        opening.queryFile(path,arrayOf<OpenOption>(READ,LinkOption.NOFOLLOW_LINKS)) { file ->
            val buffer = ByteBuffer.allocate(64 * 1024)
            while (true) { context.ensureActive(); val n = file.read(buffer); if (n < 0) break; buffer.flip(); digest.update(buffer); buffer.clear() }
        }
        if (Digest(ChecksumAlgorithm.SHA256, digest.digest().joinToString("") { "%02x".format(it) }) != input.digest)
            fail(FailureCode.CHANGED, "Private editor input digest changed")
    }
    override suspend fun release(input: PrivateEditorInput) = state {
        inputs().requireReleasable(input); validate(input); Files.delete(input(input.id)); sync(root); inputs().released(input)
    }
    override fun close() { opening.closeSynchronously() }
}
