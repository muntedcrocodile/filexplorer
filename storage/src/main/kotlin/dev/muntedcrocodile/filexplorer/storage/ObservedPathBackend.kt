package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*

/** A newly returned output address can be retained before further query/suspension.
 * Attribution is not strong identity, permission to reopen a writer or cleanup authority. */
data class ObservedPathOutput(val backendId: String, val operationId: String, val location: Location,
    val observed: PathObservation? = null) {
    init { require(backendId.isNotBlank() && operationId.isNotBlank()) }
}
enum class ObservedPathVerb { READ, CREATE_FILE, WRITE_FRESH, REPLACE_FILE, RENAME, DELETE }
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
