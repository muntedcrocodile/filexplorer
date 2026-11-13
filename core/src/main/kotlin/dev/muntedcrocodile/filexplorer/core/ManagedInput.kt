package dev.muntedcrocodile.filexplorer.core

/** Durable lookup only. Copying this value, a Location, request or digest grants neither
 * consumer admission nor private read/disposition authority. */
@JvmInline value class ManagedInputRef(val value: String) {
    init { require(value.length in 1..128 && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }) }
}

/** Process-local issuer capability. Implementing this marker is not authority: the actual
 * job/catalog issuer must resolve the SAME object in its private identity registry. */
interface ManagedInputAdmission

enum class ManagedPreparationPhase { RESERVED, PRODUCING, SEALED, CLAIMED, FROZEN, UNKNOWN }
data class ManagedInputStatus(val ref: ManagedInputRef, val phase: ManagedPreparationPhase,
    val sha256: String? = null, val sizeBytes: Long? = null, val failure: Failure? = null)

/** Retained actual preparation, not a file descriptor or cleanup permission. abort only
 * signals its actual preparation task; it cannot cancel an already admitted job. */
interface ManagedInputPreparation {
    val ref: ManagedInputRef
    fun snapshot(): ManagedInputStatus
    fun abort()
}

/** Facts become visible only after the actual SEALED catalog commit. The actual issuer
 * still resolves the original prepared object by identity on submission. */
class ManagedInputSeal(val ref: ManagedInputRef, source: SourceObject, val sha256: String, val sizeBytes: Long) {
    val source = StrictReadRequest(source, maxOf(1L, sizeBytes)).owned().source
    init {
        require(sizeBytes >= 0 && this.source.location is Location.Local)
        require(this.source.expected.sizeBytes == Metadata.Reported(sizeBytes))
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' })
    }
    override fun toString() = "ManagedInputSeal(ref=$ref, bytes=$sizeBytes)"
}
interface PreparedManagedInput : ManagedInputAdmission { val seal: ManagedInputSeal }
