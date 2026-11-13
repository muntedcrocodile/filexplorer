package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import java.security.MessageDigest

/** Actual ARCHIVE_OUTPUT issuer only. This does not issue managed-job admission, seal
 * the App graph, authorize a control read or adopt a preexisting private pathname. */
class PrivateContentNamespace private constructor(
    internal val member: PrivateIoMember,
    private val binding: PrivateIoStoreBinding,
    private val actualProducerOwner: Any,
    internal val context: LocalStrictEvidenceContext,
) {
    private val producers = ArrayList<PrivateContentProducer>()
    companion object {
        fun openArchive(member: PrivateIoMember, binding: PrivateIoStoreBinding,
            actualProducerOwner: Any, context: LocalStrictEvidenceContext,
            retain: (PrivateContentNamespace) -> Unit): PrivateContentNamespace {
            val namespace = PrivateContentNamespace(member, binding, actualProducerOwner, context)
            retain(namespace) // Actual namespace before validation/metadata IO.
            namespace.validate()
            return namespace
        }
    }
    internal fun validate() {
        member.gate.requireEvidence(context)
        binding.requireMember(member)
        member.gate.validateStoreBinding(binding, actualProducerOwner)
    }
    fun createArchiveOutput(rawName: String, maxBytes: Long, retain: (PrivateContentProducer) -> Unit): PrivateContentProducer {
        val name = privateComponentBytes(rawName); require(maxBytes >= 0)
        val producer = synchronized(member.gate.monitor) {
            validate(); require(producers.size < 64)
            PrivateContentProducer(this, rawName, maxBytes).also { producers += it; member.gate.reserve(it.resource) }
        }
        retain(producer)
        synchronized(member.gate.monitor) {
            validate(); producer.resource.requireOpen()
            nativeResult(NativePrivateIo.contentCreate0(producer.resource.token, member.resource.token, name))
            producer.created()
        }
        return producer
    }
}

enum class PrivateContentProducerState { OPENING, WRITING, SEALING, SEALED, UNKNOWN }
/** A hash is actual readback evidence, not immutable object identity or durability. */
data class PrivateContentSeal(val source: SourceObject, val sizeBytes: Long, val sha256: String)
class PrivateContentProducer internal constructor(private val namespace: PrivateContentNamespace,
    private val rawName: String, private val maxBytes: Long) {
    internal val resource = PrivateIoResource(namespace.member.gate)
    private var state = PrivateContentProducerState.OPENING
    private var written = 0L
    private var actualSeal: PrivateContentSeal? = null
    internal fun created() { check(state == PrivateContentProducerState.OPENING); state = PrivateContentProducerState.WRITING }
    fun state(): PrivateContentProducerState = synchronized(namespace.member.gate.monitor) { state }
    /** Sequential bounded owned writes; original caller array is never retained. */
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        bounds(bytes, offset, length); require(length in 1..32768)
        val owned = bytes.copyOfRange(offset, offset + length)
        return try { synchronized(namespace.member.gate.monitor) {
            namespace.validate(); resource.requireOpen(); check(state == PrivateContentProducerState.WRITING)
            require(length.toLong() <= maxBytes - written)
            try {
                val n = NativePrivateIo.write0(resource.token, owned, written)
                if (n < 0) nativeResult(-n)
                check(n in 1..length); written = Math.addExact(written, n.toLong()); n
            } catch (primary: Throwable) { state = PrivateContentProducerState.UNKNOWN; throw primary }
        } } finally { owned.fill(0) }
    }
    /** Private implementation readback only; no caller path, expected hash or supplied
     * identity can substitute for actual native held stat and actual streamed bytes. */
    fun seal(): PrivateContentSeal = synchronized(namespace.member.gate.monitor) {
        namespace.validate(); resource.requireOpen(); check(state == PrivateContentProducerState.WRITING)
        state = PrivateContentProducerState.SEALING
        val bytes = ByteArray(32768)
        try {
            nativeResult(NativePrivateIo.force0(resource.token))
            val before = resource.stat(false); before.requireRegular(); check(before.size == written)
            val digest = MessageDigest.getInstance("SHA-256"); var read = 0L
            while (read < written) {
                val request = minOf(bytes.size.toLong(), written - read).toInt()
                val n = NativePrivateIo.read0(resource.token, bytes, request, read)
                if (n < 0) nativeResult(-n)
                check(n in 1..request); digest.update(bytes, 0, n); read = Math.addExact(read, n.toLong())
            }
            check(NativePrivateIo.read0(resource.token, bytes, 1, read) == 0) // Actual EOF, not length inference.
            val after = resource.stat(false)
            for (i in listOf(0, 1, 2, 3, 4, 5, 6, 10, 11, 12, 13)) check(before.values[i] == after.values[i])
            val hash = digest.digest()
            nativeResult(NativePrivateIo.contentSeal0(resource.token, after.values, hash))
            val location = Location.Local(AbsolutePath(namespace.member.sourceLocation.navigationPath.value.trimEnd('/') + "/" + rawName))
            val entry = heldEntry(location, after, namespace.context.bootId, "android-local-v1")
            PrivateContentSeal(SourceObject(entry.location, entry.evidence), read, hash.joinToString("") { "%02x".format(it) }).also {
                actualSeal = it; state = PrivateContentProducerState.SEALED
            }
        } catch (primary: Throwable) { state = PrivateContentProducerState.UNKNOWN; throw primary }
        finally { bytes.fill(0) }
    }
}
