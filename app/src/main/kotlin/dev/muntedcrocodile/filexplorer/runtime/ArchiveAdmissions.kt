package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import dev.muntedcrocodile.filexplorer.jobs.OperationRequestPersistenceCodec
import dev.muntedcrocodile.filexplorer.jobs.ManagedTreeRef
import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

enum class AdmissionPhase { PREPARING_MANAGED, MANAGED_READY, INPUT_DISPOSING, INPUT_DISPOSED, PREPARED, SUBMITTING, TRACKING, UNKNOWN, RELEASING }
/** Metadata only; no producer/borrow/consumer/discard permission is decoded. */
data class ArchiveManagedCopyFacts(val originalSource:SourceObject,val rawName:String,val sizeBytes:Long,val sha256:String,
    val inputRef:ManagedInputRef?=null,val observedOrigin:Boolean=false,
    val preparedSha256:String?=null,val preparedSizeBytes:Long?=null)
/** Powerless linkage to the original tree catalogue; never reconstructs its live cap. */
data class ArchiveManagedTreeFacts(val ref:ManagedTreeRef,val rawName:String,val manifestSha256:String,val nodeCount:Int,val regularBytes:Long)
data class ArchiveAdmission(val id: String, val request: OperationRequest.Copy, val phase: AdmissionPhase, val job: JobId? = null, val attemptPolicy: MutationGuarantee = MutationGuarantee.CONDITIONAL,val managed:ArchiveManagedCopyFacts?=null,val tree:ArchiveManagedTreeFacts?=null) {
    override fun toString() = "ArchiveAdmission(id=$id, phase=$phase)"
}
/** Records are retention facts, never replay instructions or permission to adopt/delete cache paths. */
internal sealed interface ArchiveAdmissionStore:AutoCloseable {
    val blocked:Boolean
    val poisoned:Boolean
    val records:List<ArchiveAdmission>
    fun commit(next:List<ArchiveAdmission>)
    /** Derive the next image under the actual store's serialization, never a stale actor snapshot. */
    fun upsert(record:ArchiveAdmission):ArchiveAdmission
    fun removeExact(record:ArchiveAdmission):ArchiveAdmissionRemoval
    fun recognizesRemoval(actual:ArchiveAdmissionRemoval):Boolean
    fun retireRemoval(actual:ArchiveAdmissionRemoval):Outcome<Unit>
}
/** Actual acknowledged metadata publication only; no data or managed-input disposal permission. */
internal class ArchiveAdmissionRemoval private constructor(private val issuer:Any,internal val id:String,private val generation:Long) {
    internal fun issuedBy(actual:Any)=issuer===actual
    internal companion object{fun issue(actual:Any,id:String,generation:Long)=ArchiveAdmissionRemoval(actual,id,generation)}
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
    // Constructor initialization publishes the first empty image through commit().
    // Every state object reached by that call must already exist on the JVM.
    private var publication=0L
    private val removals=java.util.IdentityHashMap<ArchiveAdmissionRemoval,Boolean>()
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
    private fun invalidateReintroduced(){for(ack in removals.keys)if(records.any{it.id==ack.id})removals[ack]=false}
    @Synchronized override fun commit(next: List<ArchiveAdmission>) {
        check(!closed && !poisoned); require(next.size <= 32 && next.map { it.id }.distinct().size == next.size)
        try {
            // This Path constructor remains the historical strong-only writer.
            // Native full-request v3 publication is selected only by the actual member store.
            require(next.all{it.managed==null&&it.tree==null&&it.request.observedPath==null&&it.request.destinationRawName==null&&it.phase in LEGACY_PHASES})
            val bytes = encode(next); val pending = root.resolve("admissions.pending-${UUID.randomUUID()}")
            FileChannel.open(pending, CREATE_NEW, WRITE, LinkOption.NOFOLLOW_LINKS).use {
                val data = ByteBuffer.wrap(bytes); while (data.hasRemaining()) it.write(data); it.force(true)
            }
            fault("before-rename")
            Files.move(pending, root.resolve("admissions.bin"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            fault("after-rename")
            force(root); records = next.toList();publication=Math.addExact(publication,1L);invalidateReintroduced()
        } catch (failure: Throwable) { blocked = true; poisoned = true; throw failure }
    }
    @Synchronized override fun upsert(record:ArchiveAdmission):ArchiveAdmission {
        commit(records.filter{it.id!=record.id}+record);return records.single{it.id==record.id}
    }
    @Synchronized override fun removeExact(record:ArchiveAdmission):ArchiveAdmissionRemoval {
        check(records.any{it===record}){"Original current archive admission required"}
        check(removals.size<64){"Archive removal receipt custody is full"}
        val ack=ArchiveAdmissionRemoval.issue(this,record.id,Math.addExact(publication,1L));removals[ack]=false
        commit(records.filter{it!==record});removals[ack]=true;return ack
    }
    @Synchronized override fun recognizesRemoval(actual:ArchiveAdmissionRemoval)=
        !closed&&!poisoned&&actual.issuedBy(this)&&removals[actual]==true&&records.none{it.id==actual.id}
    @Synchronized override fun retireRemoval(actual:ArchiveAdmissionRemoval):Outcome<Unit> {
        if(!recognizesRemoval(actual))return Outcome.Failed(Failure(FailureCode.CHANGED,"Original applicable removal receipt required"))
        check(removals.remove(actual)==true);return Outcome.Success(Unit)
    }
    override fun close() { if (!closed) { closed = true; try { lock.release() } finally { channel.close() };modes.releaseLegacy(this) } }
    companion object {
        private val LEGACY_PHASES=setOf(AdmissionPhase.PREPARED,AdmissionPhase.SUBMITTING,AdmissionPhase.TRACKING,AdmissionPhase.UNKNOWN,AdmissionPhase.RELEASING)
        internal const val MAX = 4 * 1024 * 1024
        internal fun encode(records: List<ArchiveAdmission>): ByteArray {
            val owned=ownedApplicationList(records,32)
            if(owned.any{it.tree!=null||it.managed!=null||it.request.destinationRawName!=null||it.request.observedPath!=null||it.phase !in LEGACY_PHASES})return encodeNative(owned)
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
                n(2); n(owned.size)
                owned.forEach { record ->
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
            require(bytes.size in 40..MAX)
            val payload = bytes.copyOfRange(32, bytes.size)
            require(MessageDigest.isEqual(bytes.copyOfRange(0, 32), MessageDigest.getInstance("SHA-256").digest(payload)))
            val input = DataInputStream(ByteArrayInputStream(payload))
            val version = input.readInt(); if(version==3||version==4)return decodeNative(input,version)
            require(version == 1 || version == 2)
            return Reader(input, strictBooleans = version == 2).run {
                val count = n(); require(count in 0..32)
                List(count) {
                    val id = text(); UUID.fromString(id); val phase = AdmissionPhase.valueOf(text());require(phase in LEGACY_PHASES); val policy = MutationGuarantee.valueOf(text()); val job = opt { JobId(text()) }
                    val source = SourceObject(location(), evidence()); require(source.location is Location.Local && source.expected.objectToken != null && source.expected.revisionToken != null)
                    val destination = location(); val anchor = DirectoryIdentity(location(), text()); val depth = n(); require(depth in 0..256)
                    val binding = DirectoryBinding(anchor, List(depth) { DirectoryIdentity(location(), text()) }); require(binding.parent.location == destination)
                    val options = if (version == 1) TransferOptions(CopyVerification.SHA256_READ_BACK, false, false)
                        else TransferOptions(CopyVerification.SHA256_READ_BACK, boolean(), boolean())
                    ArchiveAdmission(id, OperationRequest.Copy(listOf(source), destination, options, binding), phase, job, policy)
                }.also { require(input.available() == 0 && it.map { r -> r.id }.distinct().size == it.size) }
            }
        }
        private fun encodeNative(records:List<ArchiveAdmission>):ByteArray {
            val bytes=ByteArrayOutputStream()
            val bounded=object:FilterOutputStream(bytes){var count=0
                override fun write(b:Int){require(count<MAX-32);out.write(b);count++}
                override fun write(data:ByteArray,offset:Int,length:Int){require(length>=0&&length<=MAX-32-count);out.write(data,offset,length);count+=length}
            }
            val writer=Writer(DataOutputStream(bounded))
            fun blob(value:ByteArray){require(value.size<=MAX);writer.n(value.size);writer.output.write(value)}
            val version=if(records.any{it.tree!=null})4 else 3
            writer.n(version);writer.n(records.size)
            for(record in records){
                UUID.fromString(record.id);require(record.request.sources.size==1&&record.request.options.copyVerification==CopyVerification.SHA256_READ_BACK)
                writer.text(record.id);writer.text(record.phase.name);writer.text(record.attemptPolicy.name);writer.opt(record.job){writer.text(it.value)}
                blob(OperationRequestPersistenceCodec.encode(ownedApplicationRequest(record.request)))
                require(record.managed==null||record.tree==null)
                writer.opt(record.managed){facts->
                    validateManagedFacts(facts)
                    blob(OperationRequestPersistenceCodec.encode(OperationRequest.Checksum(listOf(facts.originalSource),ChecksumAlgorithm.SHA256)))
                    writer.text(facts.rawName);writer.output.writeLong(facts.sizeBytes);writer.text(facts.sha256)
                    writer.opt(facts.inputRef){writer.text(it.value)};writer.output.writeBoolean(facts.observedOrigin)
                    writer.opt(facts.preparedSha256){writer.text(it)};writer.opt(facts.preparedSizeBytes){writer.output.writeLong(it)}
                }
                if(version==4)writer.opt(record.tree){facts->
                    validateTreeFacts(facts);writer.text(facts.ref.value);writer.text(facts.rawName);writer.text(facts.manifestSha256)
                    writer.n(facts.nodeCount);writer.output.writeLong(facts.regularBytes)
                }
            }
            val body=bytes.toByteArray();return MessageDigest.getInstance("SHA-256").digest(body)+body
        }
        private fun validateManagedFacts(value:ArchiveManagedCopyFacts){
            require(value.originalSource.location is Location.Local&&value.originalSource.expected.sizeBytes==Metadata.Reported(value.sizeBytes))
            require(value.sizeBytes in 0..4L*1024*1024*1024&&value.sha256.matches(Regex("[a-f0-9]{64}")))
            require(value.rawName.isNotEmpty()&&value.rawName.length<=255&&value.rawName !in setOf(".","..")&&value.rawName.none{it=='/'||it=='\u0000'})
            require(value.originalSource.expected.objectToken!=null&&value.originalSource.expected.revisionToken!=null)
            val encoded=Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value.rawName))
            require(encoded.remaining() in 1..255)
            require((value.preparedSha256==null)==(value.preparedSizeBytes==null))
            value.preparedSha256?.let{require(it.matches(Regex("[a-f0-9]{64}"))&&value.preparedSizeBytes in 0..4L*1024*1024*1024&&value.inputRef!=null)}
        }
        private fun validateTreeFacts(value:ArchiveManagedTreeFacts){
            require(value.manifestSha256.matches(Regex("[a-f0-9]{64}"))&&value.nodeCount in 1..10001&&value.regularBytes in 0..4L*1024*1024*1024)
            require(value.rawName.isNotEmpty()&&value.rawName.length<=255&&value.rawName !in setOf(".","..")&&value.rawName.none{it=='/'||it=='\u0000'})
            val bytes=Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value.rawName))
            require(bytes.remaining() in 1..255)
        }
        private fun decodeNative(input:DataInputStream,version:Int):List<ArchiveAdmission> {
            val reader=Reader(input,true)
            fun blob():ByteArray{val size=reader.n();require(size in 1..MAX&&size<=input.available());return ByteArray(size).also(input::readFully)}
            val count=reader.n();require(count in 0..32)
            val records=List(count){
                val id=reader.text();UUID.fromString(id);val phase=AdmissionPhase.valueOf(reader.text())
                val policy=MutationGuarantee.valueOf(reader.text());val job=reader.opt{JobId(reader.text())}
                val request=OperationRequestPersistenceCodec.decode(blob()) as? OperationRequest.Copy?:error("Copy metadata required")
                require(request.sources.size==1&&request.options.copyVerification==CopyVerification.SHA256_READ_BACK)
                val managed=reader.opt{
                    val original=OperationRequestPersistenceCodec.decode(blob()) as? OperationRequest.Checksum?:error("Original source facts required")
                    require(original.sources.size==1&&original.algorithm==ChecksumAlgorithm.SHA256)
                    ArchiveManagedCopyFacts(original.sources.single(),reader.text(),input.readLong(),reader.text(),reader.opt{ManagedInputRef(reader.text())},reader.boolean(),reader.opt{reader.text()},reader.opt{input.readLong()}).also(::validateManagedFacts)
                }
                val tree=if(version==4)reader.opt{ArchiveManagedTreeFacts(ManagedTreeRef(reader.text()),reader.text(),reader.text(),reader.n(),input.readLong()).also(::validateTreeFacts)}else null
                require(managed==null||tree==null)
                ArchiveAdmission(id,request,phase,job,policy,managed,tree)
            }
            require(input.available()==0&&records.map{it.id}.distinct().size==records.size)
            return java.util.Collections.unmodifiableList(records)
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
