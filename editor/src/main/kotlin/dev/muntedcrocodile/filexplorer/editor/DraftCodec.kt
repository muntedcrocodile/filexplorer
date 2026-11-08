package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import java.io.*
import java.security.MessageDigest
import java.time.Instant

internal object DraftCodec {
    const val MAX_BYTES = 160 * 1024 * 1024L
    fun encode(record: DraftRecord): ByteArray {
        val output = ByteArrayOutputStream()
        Writer(DataOutputStream(output)).apply {
            n(1); s(record.id.value); observed(record.source); s(record.text); s(record.format.charsetName); s(record.format.bom.name)
            l(record.revision); digest(record.baselineDigest); digest(record.contentDigest)
            this.output.writeBoolean(record.historyLimited)
            list(record.undo); list(record.redo)
            opt(record.save) { attempt ->
                s(attempt.input.id); location(attempt.input.location); digest(attempt.input.digest); l(attempt.input.bytes)
                location(attempt.source.location); evidence(attempt.source.expected); l(attempt.draftRevision); s(attempt.policy.name); s(attempt.state.name)
                opt(attempt.jobId) { s(it.value) }; opt(attempt.failure) { s(it.code.name); s(it.message); opt(it.location, ::location) }
            }
        }
        val payload = output.toByteArray(); require(payload.size + 32 <= MAX_BYTES)
        return MessageDigest.getInstance("SHA-256").digest(payload) + payload
    }
    fun decode(bytes: ByteArray): DraftRecord {
        require(bytes.size in 36..MAX_BYTES.toInt())
        val payload = bytes.copyOfRange(32, bytes.size)
        require(MessageDigest.isEqual(bytes.copyOfRange(0, 32), MessageDigest.getInstance("SHA-256").digest(payload)))
        return Reader(DataInputStream(ByteArrayInputStream(payload))).run {
            require(n() == 1)
            val id = DraftId(s()); val source = observed(); val text = s(); val format = TextFormat(s(), ByteOrderMark.valueOf(s()))
            val revision = l(); val baseline = digest(); val content = digest(); val limited = input.readBoolean(); val undo = list(); val redo = list()
            val save = opt {
                val input = PrivateEditorInput(s(), location(), digest(), l()); val sourceObject = SourceObject(location(), evidence())
                SaveAttempt(input, sourceObject, l(), SavePolicy.valueOf(s()), SaveState.valueOf(s()), opt { JobId(s()) },
                    opt { Failure(FailureCode.valueOf(s()), s(), opt { location() }) })
            }
            require(input.available() == 0 && revision >= 0)
            require(sha(TextCodec.encode(text, format)) == content)
            DraftRecord(id, source, text, format, revision, baseline, content, undo, redo, save, limited)
        }
    }
    private class Writer(val output: DataOutputStream) {
        fun n(value: Int) = output.writeInt(value)
        fun l(value: Long) = output.writeLong(value)
        fun s(value: String) { require(value.length <= 64 * 1024 * 1024); n(value.length); value.forEach { output.writeChar(it.code) } }
        fun <T> opt(value: T?, write: (T) -> Unit) { output.writeBoolean(value != null); if (value != null) write(value) }
        fun format(value: TextFormat) { s(value.charsetName); s(value.bom.name) }
        fun list(values: List<EditDelta>) { n(values.size); values.forEach { n(it.offset); s(it.removed); s(it.inserted); opt(it.beforeFormat, ::format); opt(it.afterFormat, ::format) } }
        fun instant(value: Instant) { l(value.epochSecond); n(value.nano) }
        fun digest(value: Digest) { s(value.algorithm.name); s(value.hex) }
        fun <T> metadata(value: Metadata<T>, write: (T) -> Unit) { when (value) {
            is Metadata.Reported -> { n(0); write(value.value) }; is Metadata.Synthetic -> { n(1); write(value.value); s(value.explanation) }; is Metadata.Unknown -> { n(2); s(value.reason.name) }
        } }
        fun evidence(value: ObjectEvidence) { opt(value.objectToken, ::s); opt(value.revisionToken, ::s); metadata(value.sizeBytes, ::l); metadata(value.modified, ::instant) }
        fun observed(value: ObservedObject) { location(value.location); evidence(value.evidence) }
        fun location(value: Location) { when (value) {
            is Location.Local -> { n(0); s(value.navigationPath.value) }
            is Location.Document -> { n(1); s(value.documentUri); s(value.grantUri) }
            is Location.Remote -> { n(2); val e = value.endpoint; s(e.id.value); s(e.protocol.name); s(e.host); n(e.port); opt(e.share, ::s); s(value.path.value) }
            is Location.Archive -> { n(3); location(value.container); s(value.memberPath) }
        } }
    }
    private class Reader(val input: DataInputStream) {
        fun n() = input.readInt()
        fun l() = input.readLong()
        fun s(): String { val size = n(); require(size in 0..64 * 1024 * 1024 && size <= input.available() / 2); return CharArray(size) { input.readChar() }.concatToString() }
        fun <T> opt(read: () -> T): T? = if (input.readBoolean()) read() else null
        fun format() = TextFormat(s(), ByteOrderMark.valueOf(s()))
        fun list(): List<EditDelta> { val count = n(); require(count in 0..100_000); return List(count) { EditDelta(n(), s(), s(), opt(::format), opt(::format)) } }
        fun instant() = Instant.ofEpochSecond(l(), n().toLong())
        fun digest() = Digest(ChecksumAlgorithm.valueOf(s()), s())
        fun <T> metadata(read: () -> T): Metadata<T> = when (n()) {
            0 -> Metadata.Reported(read()); 1 -> Metadata.Synthetic(read(), s()); 2 -> Metadata.Unknown(UnknownReason.valueOf(s())); else -> error("Invalid draft metadata")
        }
        fun evidence() = ObjectEvidence(opt(::s), opt(::s), metadata(::l), metadata(::instant))
        fun observed() = ObservedObject(location(), evidence())
        fun location(): Location = locationAt(0)
        fun locationAt(depth: Int): Location { require(depth < 16); return when (n()) {
            0 -> Location.Local(AbsolutePath(s())); 1 -> Location.Document(s(), s())
            2 -> Location.Remote(RemoteEndpoint(EndpointId(s()), RemoteProtocol.valueOf(s()), s(), n(), opt(::s)), AbsolutePath(s()))
            3 -> Location.Archive(locationAt(depth + 1), s()); else -> error("Invalid draft location")
        } }
    }
}
