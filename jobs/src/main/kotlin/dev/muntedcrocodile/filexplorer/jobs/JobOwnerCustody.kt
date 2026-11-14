package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*

/** Address metadata acknowledgement only; never publication/file-data durability. */
data class JobOwnerCustodySnapshot(val admissionOpen: Boolean, val quiescent: Boolean,
    val journalCloseConfirmed: Boolean, val unconfirmed: ObservedPathCustodySnapshot,
    val workerFailure:List<JobFailureDiagnostic> = emptyList())
/** Bounded original exception classes/code frames only. No messages, user addresses,
 * resources, retry, acknowledgement or cleanup authority are exported. */
data class JobFailureDiagnostic(val exceptionType:String,val frames:List<String>)
data class CommittedAdmissionMatches(val ids: List<JobId>, val truncated: Boolean)
/** Strong ownership retained when factory cleanup fails, without replacing primary cancellation. */
class RetainedJobOwnerFailure internal constructor(val ownership: Any) : IllegalStateException("Job owner cleanup retained uncertain ownership")

/** Negative close deferral only. The SAME original Engine must recognize its
 * current private instance; type/message/facts never prove closure or recovery. */
class JobOwnerCloseDeferred private constructor():java.io.IOException("Original owner references remain retained; journal closure deferred") {
    internal companion object { fun issue()=JobOwnerCloseDeferred() }
}

/** Independently owned request facts, not references handed out in mutable job snapshots. */
internal fun canonicalOperationRequest(value: OperationRequest): OperationRequest {
    fun <T> owned(values: Iterable<T>, max: Int): List<T> {
        val result = ArrayList<T>(); val iterator = values.iterator()
        while (iterator.hasNext()) { require(result.size < max); result += iterator.next() }
        return java.util.Collections.unmodifiableList(result)
    }
    fun binding(value: DirectoryBinding?) = value?.copy(descendants = owned(value.descendants, 256))
    val request = value.freezeObservedPath()
    return when (request) {
        is OperationRequest.Copy -> request.copy(sources = owned(request.sources, 10_000), expectedDestinationDirectory = binding(request.expectedDestinationDirectory))
        is OperationRequest.Move -> request.copy(sources = owned(request.sources, 10_000), expectedDestinationDirectory = binding(request.expectedDestinationDirectory))
        is OperationRequest.Delete -> request.copy(consent = request.consent.copy(sources = owned(request.consent.sources, 10_000), recursiveScope = request.consent.recursiveScope?.let { owned(it, 100_000) }))
        is OperationRequest.Checksum -> request.copy(sources = owned(request.sources, 10_000))
        is OperationRequest.Rename -> request.copy(expectedParent = binding(request.expectedParent))
        is OperationRequest.Create -> request.copy(expectedParent = binding(request.expectedParent))
        is OperationRequest.CreateLink -> request.copy(expectedParent = binding(request.expectedParent))
        is OperationRequest.SetMode, is OperationRequest.SetOwner, is OperationRequest.ReplaceContent -> request
    }
}
