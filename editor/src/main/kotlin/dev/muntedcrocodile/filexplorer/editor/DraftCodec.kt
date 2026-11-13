package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import java.io.*
import java.security.MessageDigest
import java.time.Instant
import java.math.BigInteger

internal object DraftCodec {
    const val MAX_BYTES = 160 * 1024 * 1024L
    const val MAX_INPUT_AUTHORITY_BYTES = 4 * 1024 * 1024
    fun encodeInputAuthority(record: EditorInputAuthority): ByteArray {
        val bytes=object:ByteArrayOutputStream(){
            override fun write(value:Int){require(count.toLong()+1+32<=MAX_INPUT_AUTHORITY_BYTES);super.write(value)}
            override fun write(value:ByteArray,offset:Int,length:Int){require(length>=0&&count.toLong()+length+32<=MAX_INPUT_AUTHORITY_BYTES);super.write(value,offset,length)}
        }
        Writer(DataOutputStream(bytes)).inputAuthority(record)
        val payload=bytes.toByteArray();return MessageDigest.getInstance("SHA-256").digest(payload)+payload
    }
    fun decodeInputAuthority(bytes: ByteArray): EditorInputAuthority {
        require(bytes.size in 36..MAX_INPUT_AUTHORITY_BYTES)
        val payload=bytes.copyOfRange(32,bytes.size)
        require(MessageDigest.isEqual(bytes.copyOfRange(0,32),MessageDigest.getInstance("SHA-256").digest(payload)))
        return Reader(DataInputStream(ByteArrayInputStream(payload))).run {
            strictBooleans=true;fieldLimit=16384
            val value=inputAuthority();require(input.available()==0);value
        }
    }
    fun encode(record: DraftRecord): ByteArray {
        val output = object : ByteArrayOutputStream() {
            override fun write(value: Int) { require(count.toLong() + 1 + 32 <= MAX_BYTES); super.write(value) }
            override fun write(value: ByteArray, offset: Int, length: Int) {
                require(length >= 0 && count.toLong() + length + 32 <= MAX_BYTES); super.write(value, offset, length)
            }
        }
        Writer(DataOutputStream(output)).apply {
            n(3); s(record.id.value); observed(record.source); s(record.text); s(record.format.charsetName); s(record.format.bom.name)
            l(record.revision); digest(record.baselineDigest); digest(record.contentDigest)
            this.output.writeBoolean(record.historyLimited)
            list(record.undo); list(record.redo)
            opt(record.save) { attempt ->
                s(attempt.input.id); location(attempt.input.location); digest(attempt.input.digest); l(attempt.input.bytes)
                opt(attempt.input.managedRef){s(it.value)}
                location(attempt.source.location); evidence(attempt.source.expected); l(attempt.draftRevision); s(attempt.policy.name); s(attempt.state.name)
                opt(attempt.jobId) { s(it.value) }; opt(attempt.failure) { s(it.code.name); s(it.message); opt(it.location, ::location) }
                opt(attempt.observedAuthorization, ::authorization)
            }
            opt(record.observedOrigin) { receipt(it.read); opt(it.operative, ::pathSource) }
        }
        val payload = output.toByteArray(); require(payload.size + 32 <= MAX_BYTES)
        return MessageDigest.getInstance("SHA-256").digest(payload) + payload
    }
    fun decode(bytes: ByteArray): DraftRecord {
        require(bytes.size in 36..MAX_BYTES.toInt())
        val payload = bytes.copyOfRange(32, bytes.size)
        require(MessageDigest.isEqual(bytes.copyOfRange(0, 32), MessageDigest.getInstance("SHA-256").digest(payload)))
        return Reader(DataInputStream(ByteArrayInputStream(payload))).run {
            val version = n(); require(version in 1..3); strictBooleans = version >= 2
            val id = DraftId(s()); val source = observed(); val text = s(); val format = TextFormat(s(), ByteOrderMark.valueOf(s()))
            val revision = l(); val baseline = digest(); val content = digest(); val limited = boolean(); val undo = list(); val redo = list()
            val save = opt {
                val input = PrivateEditorInput(s(), location(), digest(), l(),if(version>=3)opt{ManagedInputRef(smallString())}else null); val sourceObject = SourceObject(location(), evidence())
                SaveAttempt(input, sourceObject, l(), SavePolicy.valueOf(s()), SaveState.valueOf(s()), opt { JobId(s()) },
                    opt { Failure(FailureCode.valueOf(s()), s(), opt { location() }) },
                    if (version >= 2) opt(::authorization) else null)
            }
            val origin = if (version >= 2) opt { val receipt = receipt(); val previous = fieldLimit; fieldLimit = 16384
                try { ObservedDraftOrigin(receipt, opt(::pathSource)) } finally { fieldLimit = previous } } else null
            require(input.available() == 0 && revision >= 0)
            require(origin == null || (origin.read.request.source.location == source.location && origin.read.request.source.expected.evidence == source.evidence))
            require(save?.observedAuthorization == null || (origin != null && save.observedAuthorization.readId == origin.read.id &&
                save.policy == SavePolicy.EXPLICIT_NON_ATOMIC_RISK && save.observedAuthorization.inputSource.location == save.input.location &&
                save.source == save.observedAuthorization.consent.sources.single().let { SourceObject(it.location,it.expected.evidence) }))
            require(save?.state != SaveState.PREPARED || save.observedAuthorization != null)
            require(origin == null || save == null || save.observedAuthorization != null)
            require(save?.observedAuthorization == null || save.observedAuthorization.inputSource.expected.sizeBytes.valueOrNull() == save.input.bytes)
            require(sha(TextCodec.encode(text, format)) == content)
            DraftRecord(id, source, text, format, revision, baseline, content, undo, redo, save, limited, origin)
        }
    }
    private class Writer(val output: DataOutputStream) {
        fun n(value: Int) = output.writeInt(value)
        fun l(value: Long) = output.writeLong(value)
        fun s(value: String) { require(value.length <= 64 * 1024 * 1024); n(value.length); value.forEach { output.writeChar(it.code) } }
        fun <T> opt(value: T?, write: (T) -> Unit) { output.writeBoolean(value != null); if (value != null) write(value) }
        fun format(value: TextFormat) { s(value.charsetName); s(value.bom.name) }
        fun list(values: List<EditDelta>) { require(values.size <= 100_000); n(values.size); values.forEach { n(it.offset); s(it.removed); s(it.inserted); opt(it.beforeFormat, ::format); opt(it.afterFormat, ::format) } }
        fun instant(value: Instant) { l(value.epochSecond); n(value.nano) }
        fun digest(value: Digest) { s(value.algorithm.name); s(value.hex) }
        fun <T> metadata(value: Metadata<T>, write: (T) -> Unit) { when (value) {
            is Metadata.Reported -> { n(0); write(value.value) }; is Metadata.Synthetic -> { n(1); write(value.value); s(value.explanation) }; is Metadata.Unknown -> { n(2); s(value.reason.name) }
        } }
        fun evidence(value: ObjectEvidence) { opt(value.objectToken, ::s); opt(value.revisionToken, ::s); metadata(value.sizeBytes, ::l); metadata(value.modified, ::instant) }
        fun integer(value: BigInteger) { require(value.bitLength() <= 65536); val bytes = value.toByteArray(); n(bytes.size); output.write(bytes) }
        fun principal(value: Principal) { opt(value.numericId, ::l); opt(value.name, ::s) }
        fun entryMetadata(value: EntryMetadata) {
            metadata(value.type) { s(it.name) }; metadata(value.mode) { n(it.bits) }; metadata(value.linkCount, ::l)
            metadata(value.owner, ::principal); metadata(value.group, ::principal); metadata(value.sizeBytes, ::l)
            metadata(value.modified, ::instant); metadata(value.accessed, ::instant); metadata(value.changed, ::instant); metadata(value.created, ::instant)
            metadata(value.symlinkTarget, ::s); metadata(value.resolvedLocalPath) { s(it.value) }
            metadata(value.inode, ::integer); metadata(value.device, ::integer)
            metadata(value.allocatedBlocks) { l(it.count); l(it.unitBytes) }
        }
        fun pathSource(value: ObservedPathSource) {
            location(value.location); s(value.expected.rawName); evidence(value.expected.evidence); entryMetadata(value.expected.metadata); s(value.interpretation.name)
        }
        fun entry(value: DirectoryEntry) { location(value.location); s(value.rawName); evidence(value.evidence); entryMetadata(value.metadata) }
        fun verification(value: VerificationReceipt) { observed(value.destination);digest(value.digest);l(value.readBackBytes) }
        fun pathResult(value: ObservedPathResult) {
            opt(value.actual,::pathSource);opt(value.parentAfter){p->location(p.location);s(p.expected.rawName);evidence(p.expected.evidence);entryMetadata(p.expected.metadata)}
            n(value.checks.size);value.checks.forEach{s(it.name)};opt(value.verification,::verification);s(value.durability.name);l(value.observedReadBytes);opt(value.streamedBodyBytesWritten,::l)
        }
        fun disposition(value: PrivateInputDispositionReceipt) {
            s(value.inputId);s(value.draft.value);l(value.bytes);digest(value.digest);instant(value.acceptedAt);instant(value.completedAt);s(value.acknowledgement.name)
        }
        fun inputAuthority(value: EditorInputAuthority) {
            n(if(value.isStrong)3 else 2);s(value.input.id);location(value.input.location);digest(value.input.digest);l(value.input.bytes);opt(value.input.managedRef){s(it.value)};s(value.draft.value);l(value.revision)
            if(value.isStrong){
                val source=requireNotNull(value.strongSource);location(source.location);evidence(source.expected);s(requireNotNull(value.strongPolicy).name)
                location(value.inputSource.location);evidence(value.inputSource.expected)
            }else{receipt(value.opening);authorization(value.authorization)}
            s(value.phase.name);opt(value.job){s(it.value)};opt(value.jobState){s(it.name)}
            opt(value.verification,::verification);opt(value.result,::pathResult);opt(value.discardAcceptedAt,::instant);opt(value.disposition,::disposition)
        }
        fun authorization(value: ObservedSaveAuthorization) {
            s(value.readId.value); val c = value.consent
            pathSource(c.sources.single()); val parent = requireNotNull(c.parent)
            location(parent.location); s(parent.expected.rawName); evidence(parent.expected.evidence); entryMetadata(parent.expected.metadata)
            instant(c.acceptedAt); n(c.limits.maxFiles); l(c.limits.maxBytes); n(c.limits.maxDirectoryEntries); s(c.outputInterpretation.name)
            location(value.inputSource.location); evidence(value.inputSource.expected)
        }
        fun receipt(value: ObservedReadReceipt) {
            // Constructor already owns/bounds every metadata field; preserve provenance and null tokens.
            s(value.id.value); pathSource(value.request.source); instant(value.request.acceptedAt); l(value.request.maxObservedBytes); l(value.request.offsetBytes)
            opt(value.before, ::entry); opt(value.after, ::entry); l(value.observedBytes); l(value.readCalls); output.writeBoolean(value.eofObserved)
            n(value.checks.size); value.checks.forEach { s(it.name) }
        }
        fun observed(value: ObservedObject) { location(value.location); evidence(value.evidence) }
        fun location(value: Location) = locationAt(value, 0)
        fun locationAt(value: Location, depth: Int) { require(depth < 16); when (value) {
            is Location.Local -> { n(0); s(value.navigationPath.value) }
            is Location.Document -> { n(1); s(value.documentUri); s(value.grantUri) }
            is Location.Remote -> { n(2); val e = value.endpoint; s(e.id.value); s(e.protocol.name); s(e.host); n(e.port); opt(e.share, ::s); s(value.path.value) }
            is Location.Archive -> { n(3); locationAt(value.container, depth + 1); s(value.memberPath) }
        } }
    }
    private class Reader(val input: DataInputStream) {
        var strictBooleans = false
        var fieldLimit = 64 * 1024 * 1024
        fun boolean(): Boolean = if (!strictBooleans) input.readBoolean() else when (input.readUnsignedByte()) {
            0 -> false; 1 -> true; else -> throw IllegalArgumentException("Invalid draft boolean")
        }
        fun n() = input.readInt()
        fun l() = input.readLong()
        fun s(): String { val size = n(); require(size in 0..fieldLimit && size <= input.available() / 2); return CharArray(size) { input.readChar() }.concatToString() }
        fun <T> opt(read: () -> T): T? = if (boolean()) read() else null
        fun format() = TextFormat(s(), ByteOrderMark.valueOf(s()))
        fun list(): List<EditDelta> { val count = n(); require(count in 0..100_000); return List(count) { EditDelta(n(), s(), s(), opt(::format), opt(::format)) } }
        fun instant(): Instant { val seconds=l(); val nanos=n(); if(strictBooleans)require(nanos in 0..999999999); return Instant.ofEpochSecond(seconds,nanos.toLong()) }
        fun digest() = Digest(ChecksumAlgorithm.valueOf(s()), s())
        fun <T> metadata(read: () -> T): Metadata<T> = when (n()) {
            0 -> Metadata.Reported(read()); 1 -> Metadata.Synthetic(read(), s()); 2 -> Metadata.Unknown(UnknownReason.valueOf(s())); else -> throw IllegalArgumentException("Invalid draft metadata")
        }
        fun evidence() = ObjectEvidence(opt(::s), opt(::s), metadata(::l), metadata(::instant))
        fun principal() = Principal(opt(::l), opt(::s))
        fun smallString(): String { val value = s(); require(value.length <= 16384); return value }
        fun integer(): BigInteger { val count = n(); require(count in 1..8193 && count <= input.available()); val bytes = ByteArray(count); input.readFully(bytes); return BigInteger(bytes).also { require(it.bitLength() <= 65536) } }
        fun entryMetadata() = EntryMetadata(
            metadata { EntryType.valueOf(smallString()) }, metadata { PosixMode(n()) }, metadata(::l),
            metadata(::principal), metadata(::principal), metadata(::l), metadata(::instant), metadata(::instant), metadata(::instant), metadata(::instant),
            metadata(::smallString), metadata { AbsolutePath(smallString()) }, metadata(::integer), metadata(::integer), metadata { BlockCount(l(), l()) })
        fun pathSource(): ObservedPathSource = ObservedPathSource(location(), PathObservation(smallString(), evidence(), entryMetadata()), ObservedPathInterpretation.valueOf(smallString()))
        fun entry(): DirectoryEntry {
            val at = location(); val name = smallString(); val e = evidence(); val m = entryMetadata()
            return DirectoryEntry(at, name, m, e)
        }
        fun verification()=VerificationReceipt(observed(),digest(),l()).also{require(it.readBackBytes>=0)}
        fun pathResult():ObservedPathResult {
            val actual=opt(::pathSource);val parent=opt{ObservedPathDirectory(location(),PathObservation(smallString(),evidence(),entryMetadata()))}
            val count=n();require(count in 0..ObservedPathCheck.entries.size)
            val checks=List(count){ObservedPathCheck.valueOf(smallString())};require(checks.distinct().size==checks.size)
            return ObservedPathResult(actual,parent,checks,opt(::verification),ObservedPathDurability.valueOf(smallString()),l(),opt(::l))
        }
        fun disposition()=PrivateInputDispositionReceipt(smallString(),DraftId(smallString()),l(),digest(),instant(),instant(),PrivateInputDispositionAck.valueOf(smallString()))
        fun inputAuthority():EditorInputAuthority {
            val version=n();require(version in 1..3)
            val input=PrivateEditorInput(smallString(),location(),digest(),l(),if(version>=2)opt{ManagedInputRef(smallString())}else null);val draft=DraftId(smallString());val revision=l()
            if(version==3){
                val source=SourceObject(location(),evidence());val policy=SavePolicy.valueOf(smallString());val inputSource=SourceObject(location(),evidence())
                val phase=PrivateInputPhase.valueOf(smallString());val job=opt{JobId(smallString())};val state=opt{JobState.valueOf(smallString())};val verified=opt(::verification)
                require(opt(::pathResult)==null)
                return EditorInputAuthority.storedStrong(input,draft,revision,source,policy,inputSource,phase,job,state,verified,opt(::instant),opt(::disposition))
            }
            val opening=receipt();val authorization=authorization()
            return EditorInputAuthority.stored(input,draft,revision,opening,authorization,PrivateInputPhase.valueOf(smallString()),opt{JobId(smallString())},opt{JobState.valueOf(smallString())},opt(::verification),opt(::pathResult),opt(::instant),opt(::disposition))
        }
        fun authorization(): ObservedSaveAuthorization {
            val previous = fieldLimit; fieldLimit = 16384
            try {
                val id = ObservedReadId(smallString()); val chosen = pathSource()
                val parent = ObservedPathDirectory(location(), PathObservation(smallString(),evidence(),entryMetadata()))
                val at = instant(); val limits = ObservedPathLimits(n(),l(),n()); val kind = ObservedPathInterpretation.valueOf(smallString())
                return ObservedSaveAuthorization.owned(id,ObservedPathConsent(listOf(chosen),parent,at,limits,kind),SourceObject(location(),evidence()))
            } finally { fieldLimit = previous }
        }
        fun receipt(): ObservedReadReceipt {
            val previous = fieldLimit; fieldLimit = 16384
            try {
            val id = ObservedReadId(smallString()); val source = pathSource(); val accepted = instant(); val cap = l(); val offset = l()
            val request = ObservedReadRequest(source, accepted, cap, offset).owned()
            val before = opt(::entry); val after = opt(::entry); val bytes = l(); val calls = l(); val eof = boolean()
            val count = n(); require(count in 0..ObservedReadCheck.entries.size)
            return ObservedReadReceipt(id, request, before, after, bytes, calls, eof, List(count) { ObservedReadCheck.valueOf(smallString()) })
            } finally { fieldLimit = previous }
        }
        fun observed() = ObservedObject(location(), evidence())
        fun location(): Location = locationAt(0)
        fun locationAt(depth: Int): Location { require(depth < 16); return when (n()) {
            0 -> Location.Local(AbsolutePath(s())); 1 -> Location.Document(s(), s())
            2 -> Location.Remote(RemoteEndpoint(EndpointId(s()), RemoteProtocol.valueOf(s()), s(), n(), opt(::s)), AbsolutePath(s()))
            3 -> Location.Archive(locationAt(depth + 1), s()); else -> error("Invalid draft location")
        } }
    }
}
