package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*

/** A newly returned output address can be retained before further query/suspension.
 * Attribution is not strong identity, permission to reopen a writer or cleanup authority. */
data class ObservedPathOutput(val backendId: String, val operationId: String, val location: Location,
    val observed: PathObservation? = null,
    val interpretation: ObservedPathInterpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE) {
    init { require(backendId.isNotBlank() && operationId.isNotBlank()) }
}
enum class ObservedPathVerb { READ, CREATE_FILE, WRITE_FRESH, REPLACE_FILE, RENAME, DELETE, CREATE_FILE_STREAM, CREATE_FILE_OWNED, REPLACE_FILE_OWNED, READ_OWNED }
sealed interface ObservedPathDestinationExpectation {
    data object Absent : ObservedPathDestinationExpectation
    data class Existing(val source: ObservedPathSource) : ObservedPathDestinationExpectation
}
data class ObservedPathMutationReceipt(val result: ObservedPathResult)
interface ObservedPathWriter : AutoCloseable {
    suspend fun write(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset)
    /** Flush/close and inspect actual output; no implicit hardware/namespace durability claim. */
    suspend fun finish(): ObservedPathMutationReceipt
    override fun close()
}
internal fun observedUnavailable() = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Backend does not implement explicit observed-path operation"))

internal fun checkObserved(actual: DirectoryEntry, expected: ObservedPathSource, afterRead: Boolean = false) {
    observedPathMismatch(actual, expected, afterRead)?.let { throw StorageFailure(it) }
}

/** Frozen input, not a created-file receipt. Read budgets remain separately enforced by jobs.
 * maxPayloadBytes bounds this upload's application payload (HTTP body where applicable),
 * not encrypted-wire or persisted bytes. Only HTTP writers report an exact body-sink count. */
data class ObservedPathCreateRequest(val parent: ObservedPathDirectory, val rawName: String,
    val operationId: String, val interpretation: ObservedPathInterpretation,
    val maxDirectoryEntries: Int, val maxPayloadBytes: Long, val afterOwnDirectoryRead: Boolean = false) {
    init {
        require(rawName.isNotEmpty() && rawName !in setOf(".", "..") && '/' !in rawName && '\u0000' !in rawName)
        require(operationId.isNotBlank() && maxDirectoryEntries in 1..100_000 && maxPayloadBytes >= 0)
        require(interpretation.accepts(parent.location))
    }
}
/** open performs no mutating request. Register ownership BEFORE write/finish starts it.
 * finish acknowledges a real result; abort is ONLY a signal. Successful closeAndJoin means all
 * request/body/result-capture continuations have actually settled, without deleting outputs. */
interface ObservedPathStreamWriter {
    suspend fun write(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset)
    suspend fun finish(): ObservedPathMutationReceipt
    fun abort()
    suspend fun closeAndJoin()
}

/** Nonmutating open may hold a validated existing handle. It MUST NOT truncate until the
 * returned writer is registered by its owner and write/finish is invoked after durable intent.
 * Original parent/source facts are preserved; only an actual caller-owned directory scan
 * permits the narrowly labeled access-time exclusion. No namespace or identity guarantee. */
data class ObservedPathReplaceRequest(val source: ObservedPathSource,
    val parent: ObservedPathDirectory, val operationId: String, val maxDirectoryEntries: Int,
    val maxPayloadBytes: Long, val afterOwnDirectoryRead: Boolean = false) {
    init {
        require(operationId.isNotBlank() && maxDirectoryEntries in 1..100_000 && maxPayloadBytes >= 0)
        require(source.interpretation.accepts(source.location) && source.interpretation.accepts(parent.location))
    }
}
