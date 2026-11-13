package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.io.IOException
import java.util.Collections

/** Canonical request facts only. Transport ownership grants no observed-path consent. */
enum class CanonicalIoKind { INSPECT, PROPERTIES, PROTECTION, PARENT, CAPABILITIES, LIST, READ, CREATE, STAGE, WRITE, RELEASE_STAGE, REFUSAL_VALIDATION, REPLACE, RENAME, DELETE }
data class CanonicalIoRequest(val kind: CanonicalIoKind, val location: Location.Remote,
    val expected: ObjectEvidence? = null, val offsetBytes: Long? = null, val rawName: String? = null,
    val creationKind: CreationKind? = null, val operationId: String? = null,
    val stage: StagedObject? = null, val resume: ResumePoint? = null) {
    internal fun owned(): CanonicalIoRequest {
        var units = 0
        fun text(value: String) { require(value.length <= 16384); units += value.length; require(units <= 262144) }
        fun address(value: Location): Location.Remote {
            require(value is Location.Remote && value.endpoint == location.endpoint)
            text(value.endpoint.id.value); text(value.endpoint.host); value.endpoint.share?.let(::text); text(value.path.value)
            require(value.endpoint.host.length <= 1024)
            return value.copy(endpoint = value.endpoint.copy())
        }
        fun evidence(value: ObjectEvidence): ObjectEvidence {
            value.objectToken?.let(::text); value.revisionToken?.let(::text)
            for (fact in listOf(value.sizeBytes, value.modified)) if (fact is Metadata.Synthetic) text(fact.explanation)
            return value.copy()
        }
        val loc = address(location)
        require(offsetBytes == null || (kind == CanonicalIoKind.READ && offsetBytes >= 0))
        require((kind == CanonicalIoKind.READ) == (offsetBytes != null))
        require((kind == CanonicalIoKind.CREATE) == (rawName != null && creationKind != null))
        require(rawName == null || kind in setOf(CanonicalIoKind.CREATE, CanonicalIoKind.RENAME))
        require(kind != CanonicalIoKind.RENAME || rawName != null)
        require(creationKind == null || kind == CanonicalIoKind.CREATE)
        rawName?.let { text(it); require(it.isNotEmpty() && it !in setOf(".", "..") && '\u0000' !in it) }
        require(expected == null || kind in setOf(CanonicalIoKind.READ, CanonicalIoKind.REFUSAL_VALIDATION, CanonicalIoKind.REPLACE, CanonicalIoKind.RENAME, CanonicalIoKind.DELETE))
        require((kind in setOf(CanonicalIoKind.WRITE, CanonicalIoKind.RELEASE_STAGE)) == (stage != null))
        require(resume == null || kind == CanonicalIoKind.WRITE)
        require(kind !in setOf(CanonicalIoKind.STAGE, CanonicalIoKind.WRITE, CanonicalIoKind.RELEASE_STAGE, CanonicalIoKind.REPLACE) || operationId != null)
        require(operationId == null || kind in setOf(CanonicalIoKind.STAGE, CanonicalIoKind.WRITE, CanonicalIoKind.RELEASE_STAGE, CanonicalIoKind.REPLACE, CanonicalIoKind.CREATE))
        operationId?.let { text(it); require(it.isNotBlank()) }
        val originalStage = stage?.let {
            text(it.backendId); text(it.operationId); require(it.backendId.isNotBlank() && it.operationId == operationId)
            require(it.location == location)
            it.copy(location = address(it.location), initialEvidence = evidence(it.initialEvidence))
        }
        return copy(location = loc, expected = expected?.let(::evidence), stage = originalStage,
            resume = resume?.let { it.copy(expected = evidence(it.expected), prefixSha256 = it.prefixSha256.copy()) })
    }
    internal val operation: OwnedIoOperation get() = when(kind) {
        CanonicalIoKind.READ -> OwnedIoOperation.READ
        CanonicalIoKind.CREATE, CanonicalIoKind.STAGE, CanonicalIoKind.WRITE, CanonicalIoKind.RELEASE_STAGE, CanonicalIoKind.REPLACE, CanonicalIoKind.RENAME, CanonicalIoKind.DELETE -> OwnedIoOperation.WRITER_PREFLIGHT
        else -> OwnedIoOperation.OTHER
    }
    internal val effect: Boolean get() = kind in setOf(CanonicalIoKind.CREATE, CanonicalIoKind.STAGE, CanonicalIoKind.WRITE, CanonicalIoKind.REPLACE, CanonicalIoKind.RENAME, CanonicalIoKind.DELETE)
    override fun toString() = "CanonicalIoRequest(kind=$kind, protocol=${location.endpoint.protocol})"
}
data class CanonicalIoFact(val owner: OwnedIoOwnerId, val backendId: String, val request: CanonicalIoRequest,
    val phase: ObservedReadState, val actualTaskUnsettled: Boolean, val resources: Int, val uncapturedClaims: Int, val cleanupFailure: Failure?) {
    override fun toString() = "CanonicalIoFact(owner=$owner, phase=$phase, resources=$resources)"
}
/** Address metadata survives healthy local resource retirement. No adoption/cleanup authority. */
data class CanonicalEffectFact(val owner: OwnedIoOwnerId, val backendId: String, val request: CanonicalIoRequest,
    val returnedAddress: Location.Remote?) {
    override fun toString() = "CanonicalEffectFact(owner=$owner, kind=${request.kind}, returned=${returnedAddress != null})"
}
class CanonicalIoSnapshot internal constructor(entries: List<CanonicalIoFact>, effects: List<CanonicalEffectFact>, val truncated: Boolean) {
    val entries: List<CanonicalIoFact> = Collections.unmodifiableList(ArrayList(entries))
    val effects: List<CanonicalEffectFact> = Collections.unmodifiableList(ArrayList(effects))
}
interface CanonicalRemoteIoInspection {
    fun inspectCanonicalIo(limit: Int = 100): Outcome<CanonicalIoSnapshot>
}
/** Issued only by actual retirement. Counts/facts do not authorize releasing an owner. */
data class CanonicalIoRetirement internal constructor(val owner: OwnedIoOwnerId, val localResourcesRetired: Boolean,
    val actualTasks: Int, val heldResources: Int, val failedResources: Int, val knownEffectRecords: Int)
internal class CanonicalIoException(val failure: Failure) : IOException(failure.message)
