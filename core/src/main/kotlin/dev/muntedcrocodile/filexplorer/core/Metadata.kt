package dev.muntedcrocodile.filexplorer.core

import java.time.Instant
import java.math.BigInteger

enum class UnknownReason { NOT_REPORTED, UNSUPPORTED, ACCESS_DENIED, UNRESOLVED }
sealed interface Metadata<out T> {
    data class Reported<T>(val value: T) : Metadata<T>
    data class Synthetic<T>(val value: T, val explanation: String) : Metadata<T> {
        init { require(explanation.isNotBlank()) }
    }
    data class Unknown(val reason: UnknownReason) : Metadata<Nothing>
}
fun <T> Metadata<T>.valueOrNull(): T? = when (this) {
    is Metadata.Reported -> value
    is Metadata.Synthetic -> value
    is Metadata.Unknown -> null
}
fun <T> unknown(): Metadata<T> = Metadata.Unknown(UnknownReason.NOT_REPORTED)

enum class EntryType { DIRECTORY, REGULAR_FILE, SYMBOLIC_LINK, BLOCK_DEVICE, CHARACTER_DEVICE, FIFO, SOCKET, OTHER }
data class Principal(val numericId: Long?, val name: String?) {
    init { require(numericId != null || name != null) }
}
data class PosixMode(val bits: Int) { init { require(bits in 0..0xFFF) } }

/** Unknown values are never represented as zero or empty strings. Units are explicit. */
data class EntryMetadata(
    val type: Metadata<EntryType> = unknown(),
    val mode: Metadata<PosixMode> = unknown(),
    val linkCount: Metadata<Long> = unknown(),
    val owner: Metadata<Principal> = unknown(),
    val group: Metadata<Principal> = unknown(),
    val sizeBytes: Metadata<Long> = unknown(),
    val modified: Metadata<Instant> = unknown(),
    val accessed: Metadata<Instant> = unknown(),
    val changed: Metadata<Instant> = unknown(),
    val created: Metadata<Instant> = unknown(),
    val symlinkTarget: Metadata<String> = unknown(),
    val resolvedLocalPath: Metadata<AbsolutePath> = unknown(),
    val inode: Metadata<BigInteger> = unknown(),
    val device: Metadata<BigInteger> = unknown(),
    val allocatedBlocks: Metadata<BlockCount> = unknown(),
)
data class BlockCount(val count: Long, val unitBytes: Long) {
    init { require(count >= 0 && unitBytes > 0) }
}

/** Backend-issued object/version evidence. Equal size/mtime alone never proves object identity.
 * Tokens must be safe to persist, contain no credentials, and be interpreted by their issuer.
 */
data class ObjectEvidence(
    val objectToken: String?,
    val revisionToken: String?,
    val sizeBytes: Metadata<Long> = unknown(),
    val modified: Metadata<Instant> = unknown(),
)
data class DirectoryEntry(
    val location: Location,
    val rawName: String,
    val metadata: EntryMetadata,
    val evidence: ObjectEvidence,
) {
    init { require(rawName.isNotEmpty() && rawName != "." && rawName != ".." && '\u0000' !in rawName) }
}

enum class Capability {
    READ, LIST, CREATE_FILE, CREATE_DIRECTORY, WRITE, DELETE, RENAME,
    SEEK_READ, RESUME_WRITE, ATOMIC_REPLACE, SET_MODIFIED_TIME,
    POSIX_MODE, CHMOD, CHOWN, SYMBOLIC_LINK, HARD_LINK,
}
sealed interface CapabilitySupport {
    data object Supported : CapabilitySupport
    data class Unavailable(val reason: String) : CapabilitySupport
    data class RequiresAuthorization(val reason: String) : CapabilitySupport
}
/** Capability support is scoped to this location and access identity, not inferred from protocol.
 * Synthetic mode metadata never grants CHMOD. Recheck authorization when executing an operation.
 */
data class LocationCapabilities(val values: Map<Capability, CapabilitySupport>) {
    operator fun get(capability: Capability): CapabilitySupport =
        values[capability] ?: CapabilitySupport.Unavailable("Not reported by backend")
}
