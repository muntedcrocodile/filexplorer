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
data class PrivateEditorInput(val id: String, val location: Location, val digest: Digest, val bytes: Long)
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
    /** Separate retained preparation seam. Legacy stage is never assumed delivery-safe. */
    suspend fun stageOwned(bytes: ByteArray, retain: (OwnedEditorInput) -> Unit): PrivateEditorInput =
        fail(FailureCode.UNSUPPORTED, "Owned private editor staging unavailable")
    fun inputPreparations(): List<EditorInputSnapshot> = emptyList()
    suspend fun validate(input: PrivateEditorInput)
    /** Allowed only after editor has durably recorded verified job completion. */
    suspend fun release(input: PrivateEditorInput)
}
internal fun sha(bytes: ByteArray) = Digest(ChecksumAlgorithm.SHA256, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })

/** Use an app-private root with an existing durable parent. Lifetime lock excludes duplicate owners.
 * Private staging addresses use exact local locations solely for consumption by FileWorkspace jobs. */
class FileDraftStore internal constructor(private val root: Path, inputIo: CoroutineDispatcher) : DraftStore {
    constructor(root: Path) : this(root, Dispatchers.IO)
    private val owner: FileChannel
    private val lock: java.nio.channels.FileLock
    private val inputCustody: PrivateInputCustody
    init {
        val parent = root.toAbsolutePath().parent
        require(parent != null && Files.isDirectory(parent))
        if (!Files.exists(root)) Files.createDirectory(root)
        Files.setPosixFilePermissions(root, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        sync(parent)
        owner = FileChannel.open(root.resolve("owner.lock"), CREATE, WRITE)
        try { lock = owner.tryLock() ?: error("Draft store already owned") } catch (e: Exception) { owner.close(); throw e }
        try { inputCustody = PrivateInputCustody(root, inputIo) } catch (error: Throwable) {
            try { lock.release() } finally { owner.close() }; throw error
        }
    }
    private fun sync(path: Path) { FileChannel.open(path, READ).use { it.force(true) } }
    private fun record(id: DraftId) = root.resolve("draft-${id.value}.bin")
    private fun input(id: String): Path { UUID.fromString(id); return root.resolve("input-$id.bin") }
    override suspend fun ids(): List<DraftId> = withContext(Dispatchers.IO) {
        Files.newDirectoryStream(root, "draft-*.bin").use { stream -> stream.map { DraftId(it.fileName.toString().removePrefix("draft-").removeSuffix(".bin")) } }
    }
    override suspend fun load(id: DraftId): DraftRecord? = withContext(Dispatchers.IO) {
        val path = record(id)
        if (!Files.exists(path)) null else {
            require(Files.size(path) <= DraftCodec.MAX_BYTES)
            DraftCodec.decode(Files.readAllBytes(path)).also { require(it.id == id) }
        }
    }
    override suspend fun commit(record: DraftRecord) = withContext(Dispatchers.IO) {
        val bytes = DraftCodec.encode(record)
        val pending = root.resolve("pending-${UUID.randomUUID()}")
        FileChannel.open(pending, CREATE_NEW, WRITE).use { file ->
            Files.setPosixFilePermissions(pending, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) { currentCoroutineContext().ensureActive(); file.write(buffer) }
            file.force(true)
        }
        Files.move(pending, record(record.id), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        sync(root)
    }
    override suspend fun stage(bytes: ByteArray): PrivateEditorInput = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString(); val path = input(id)
        FileChannel.open(path, CREATE_NEW, WRITE).use { file ->
            var offset = 0
            while (offset < bytes.size) {
                currentCoroutineContext().ensureActive()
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
    override suspend fun stageOwned(bytes: ByteArray, retain: (OwnedEditorInput) -> Unit) = inputCustody.stage(bytes, retain)
    override fun inputPreparations() = inputCustody.snapshots()
    override suspend fun validate(input: PrivateEditorInput) = withContext(Dispatchers.IO) {
        val context=currentCoroutineContext()
        if(inputCustody.validateOwned(input){context.ensureActive()})return@withContext
        val path = input(input.id)
        require(input.location == Location.Local(AbsolutePath(path.toAbsolutePath().toString())))
        if (Files.size(path) != input.bytes) fail(FailureCode.CHANGED, "Private editor input length changed")
        val digest = MessageDigest.getInstance("SHA-256")
        FileChannel.open(path, READ).use { file ->
            val buffer = ByteBuffer.allocate(64 * 1024)
            while (true) { currentCoroutineContext().ensureActive(); val n = file.read(buffer); if (n < 0) break; buffer.flip(); digest.update(buffer); buffer.clear() }
        }
        if (Digest(ChecksumAlgorithm.SHA256, digest.digest().joinToString("") { "%02x".format(it) }) != input.digest)
            fail(FailureCode.CHANGED, "Private editor input digest changed")
    }
    override suspend fun release(input: PrivateEditorInput) = withContext(Dispatchers.IO) {
        inputCustody.requireReleasable(input); validate(input); Files.delete(input(input.id)); sync(root); inputCustody.released(input)
    }
    override fun close() { inputCustody.closeCustody(); try { lock.release() } finally { owner.close() } }
}
