package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

enum class AdmissionPhase { PREPARED, SUBMITTING, TRACKING, UNKNOWN, RELEASING }
data class ArchiveAdmission(val id: String, val request: OperationRequest.Copy, val phase: AdmissionPhase, val job: JobId? = null, val attemptPolicy: MutationGuarantee = MutationGuarantee.CONDITIONAL) {
    override fun toString() = "ArchiveAdmission(id=$id, phase=$phase)"
}
/** Records are retention facts, never replay instructions or permission to adopt/delete cache paths. */
internal sealed interface ArchiveAdmissionStore:AutoCloseable {
    val blocked:Boolean
    val poisoned:Boolean
    val records:List<ArchiveAdmission>
    fun commit(next:List<ArchiveAdmission>)
}
internal class ArchiveAdmissions(private val root: Path, private val fault: (String) -> Unit = {},
    private val modes:ArchiveAdmissionModes=ArchiveAdmissionModes.process) : ArchiveAdmissionStore {
    private val modeReserved=modes.legacy(this).also{check(it){"Actual native archive admission store remains held"}}
    private val channel = FileChannel.open(root.resolve("admissions.owner"), CREATE, WRITE, LinkOption.NOFOLLOW_LINKS)
    private val lock: java.nio.channels.FileLock
    @Volatile override var blocked = false; private set
    @Volatile override var poisoned = false; private set
    private var closed = false
    override var records: List<ArchiveAdmission> = emptyList(); private set
    init {
        try { lock = channel.tryLock() ?: error("Archive cache already owned") } catch (e: Throwable) { channel.close(); throw e }
        try {
            val file = root.resolve("admissions.bin")
            val existing = Files.exists(file, LinkOption.NOFOLLOW_LINKS)
            // Presence of unknown cache content never becomes an empty cache or new ownership.
            val unknown = Files.newDirectoryStream(root).use { entries -> entries.any { it.fileName.toString().startsWith("archive-") || it.fileName.toString().startsWith("admissions.pending-") } }
            if (existing) {
                FileChannel.open(file, READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                    require(input.size() in 36..MAX.toLong())
                    val buffer = ByteBuffer.allocate(input.size().toInt()); while (buffer.hasRemaining()) check(input.read(buffer) > 0)
                    require(input.size() == buffer.capacity().toLong()); records = decode(buffer.array())
                }
            } else {
                // New composition roots contain only layout-created empty directories. A surviving
                // owner marker without committed state is not authorization to reset admissions.
                val prior = Files.size(root.resolve("admissions.owner")) > 0L
                require(!prior && !unknown)
                commit(emptyList())
            }
            blocked = unknown || records.isNotEmpty()
            channel.write(ByteBuffer.wrap(byteArrayOf(1))); channel.force(true); force(root)
        } catch (_: Throwable) { blocked = true; poisoned = true }
    }
    override fun commit(next: List<ArchiveAdmission>) {
        check(!closed && !poisoned); require(next.size <= 32 && next.map { it.id }.distinct().size == next.size)
        try {
            val bytes = encode(next); val pending = root.resolve("admissions.pending-${UUID.randomUUID()}")
            FileChannel.open(pending, CREATE_NEW, WRITE, LinkOption.NOFOLLOW_LINKS).use {
                val data = ByteBuffer.wrap(bytes); while (data.hasRemaining()) it.write(data); it.force(true)
            }
            fault("before-rename")
            Files.move(pending, root.resolve("admissions.bin"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            fault("after-rename")
            force(root); records = next.toList()
        } catch (failure: Throwable) { blocked = true; poisoned = true; throw failure }
    }
    override fun close() { if (!closed) { closed = true; try { lock.release() } finally { channel.close() };modes.releaseLegacy(this) } }
    companion object {
        internal const val MAX = 4 * 1024 * 1024
        internal fun encode(records: List<ArchiveAdmission>): ByteArray {
            val output = ByteArrayOutputStream()
            val bounded = object : FilterOutputStream(output) {
                private var size = 0
                override fun write(b: Int) { require(size < MAX - 32); out.write(b); size++ }
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    require(length >= 0 && length <= MAX - 32 - size); out.write(bytes, offset, length); size += length
                }
            }
            val writer = Writer(DataOutputStream(bounded))
            writer.run {
                n(2); n(records.size)
                records.forEach { record ->
                    require(record.request.observedPath == null) { "Archive admissions support strong bound Copy only" }
                    text(record.id); text(record.phase.name); text(record.attemptPolicy.name); opt(record.job) { text(it.value) }
                    require(record.request.sources.size == 1)
                    val source = record.request.sources.single(); location(source.location); evidence(source.expected)
                    location(record.request.destinationDirectory)
                    val binding = record.request.expectedDestinationDirectory ?: error("Explicit binding required")
                    require(binding.descendants.size <= 256); location(binding.anchor.location); text(binding.anchor.objectToken); n(binding.descendants.size)
                    binding.descendants.forEach { location(it.location); text(it.objectToken) }
                    require(record.request.options.copyVerification == CopyVerification.SHA256_READ_BACK)
                    writer.output.writeBoolean(record.request.options.preserveModificationTime)
                    writer.output.writeBoolean(record.request.options.preservePosixMode)
                }
            }
            val payload = output.toByteArray(); require(payload.size + 32 <= MAX)
            return MessageDigest.getInstance("SHA-256").digest(payload) + payload
        }
        internal fun decode(bytes: ByteArray): List<ArchiveAdmission> {
            val payload = bytes.copyOfRange(32, bytes.size)
            require(MessageDigest.isEqual(bytes.copyOfRange(0, 32), MessageDigest.getInstance("SHA-256").digest(payload)))
            val input = DataInputStream(ByteArrayInputStream(payload))
            val version = input.readInt(); require(version == 1 || version == 2)
            return Reader(input, strictBooleans = version == 2).run {
                val count = n(); require(count in 0..32)
                List(count) {
                    val id = text(); UUID.fromString(id); val phase = AdmissionPhase.valueOf(text()); val policy = MutationGuarantee.valueOf(text()); val job = opt { JobId(text()) }
                    val source = SourceObject(location(), evidence()); require(source.location is Location.Local && source.expected.objectToken != null && source.expected.revisionToken != null)
                    val destination = location(); val anchor = DirectoryIdentity(location(), text()); val depth = n(); require(depth in 0..256)
                    val binding = DirectoryBinding(anchor, List(depth) { DirectoryIdentity(location(), text()) }); require(binding.parent.location == destination)
                    val options = if (version == 1) TransferOptions(CopyVerification.SHA256_READ_BACK, false, false)
                        else TransferOptions(CopyVerification.SHA256_READ_BACK, boolean(), boolean())
                    ArchiveAdmission(id, OperationRequest.Copy(listOf(source), destination, options, binding), phase, job, policy)
                }.also { require(input.available() == 0 && it.map { r -> r.id }.distinct().size == it.size) }
            }
        }
        private class Writer(val output: DataOutputStream) {
            fun n(v: Int) = output.writeInt(v)
            fun text(v: String) { require(v.length <= 16384); n(v.length); v.forEach { output.writeChar(it.code) } }
            fun <T> opt(v: T?, write: (T) -> Unit) { output.writeBoolean(v != null); if (v != null) write(v) }
            fun <T> metadata(v: Metadata<T>, write: (T) -> Unit) { when (v) {
                is Metadata.Reported -> { n(0); write(v.value) }; is Metadata.Synthetic -> { n(1); write(v.value); text(v.explanation) }; is Metadata.Unknown -> { n(2); text(v.reason.name) }
            } }
            fun evidence(v: ObjectEvidence) { opt(v.objectToken, ::text); opt(v.revisionToken, ::text); metadata(v.sizeBytes) { output.writeLong(it) }; metadata(v.modified) { output.writeLong(it.epochSecond); n(it.nano) } }
            fun location(v: Location, depth: Int = 0) { require(depth < 16); when (v) {
                is Location.Local -> { n(0); text(v.navigationPath.value) }
                is Location.Document -> { n(1); text(v.documentUri); text(v.grantUri) }
                is Location.Remote -> { n(2); val e = v.endpoint; text(e.id.value); text(e.protocol.name); text(e.host); n(e.port); opt(e.share, ::text); text(v.path.value) }
                is Location.Archive -> { n(3); location(v.container, depth + 1); text(v.memberPath) }
            } }
        }
        private class Reader(val input: DataInputStream, val strictBooleans: Boolean) {
            fun n() = input.readInt()
            fun text(): String { val size = n(); require(size in 0..16384 && size <= input.available() / 2); return CharArray(size) { input.readChar() }.concatToString() }
            fun boolean(): Boolean { if (!strictBooleans) return input.readBoolean(); val value = input.readUnsignedByte(); require(value == 0 || value == 1); return value == 1 }
            fun <T> opt(read: () -> T): T? = if (boolean()) read() else null
            fun <T> metadata(read: () -> T): Metadata<T> = when (n()) { 0 -> Metadata.Reported(read()); 1 -> Metadata.Synthetic(read(), text()); 2 -> Metadata.Unknown(UnknownReason.valueOf(text())); else -> error("Invalid admission metadata") }
            fun evidence() = ObjectEvidence(opt(::text), opt(::text), metadata { input.readLong() }, metadata { Instant.ofEpochSecond(input.readLong(), n().toLong()) })
            fun location(depth: Int = 0): Location { require(depth < 16); return when (n()) {
                0 -> Location.Local(AbsolutePath(text())); 1 -> Location.Document(text(), text())
                2 -> Location.Remote(RemoteEndpoint(EndpointId(text()), RemoteProtocol.valueOf(text()), text(), n(), opt(::text)), AbsolutePath(text()))
                3 -> Location.Archive(location(depth + 1), text()); else -> error("Invalid admission location")
            } }
        }
    }
}
