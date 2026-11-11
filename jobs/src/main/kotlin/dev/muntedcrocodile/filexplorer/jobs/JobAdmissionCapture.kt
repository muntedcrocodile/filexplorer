package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Current-process token, resolved only by the actual engine registry. It grants no file IO. */
class JobAdmissionRefusal internal constructor()
class JobAdmissionAttempt internal constructor()
data class JobAdmissionAttemptFacts(val request: OperationRequest, val committedJob: JobId?)
data class JobAdmissionRefusalFacts(val request: OperationRequest, val code: FailureCode)

/** One actual submit invocation. Context propagation survives facade IO dispatch; neither
 * cancellation nor a caller-created failure is evidence that no queue record was attempted. */
class JobAdmissionCapture(private val attempted: (JobAdmissionAttempt) -> Unit = {}, private val rejected: (JobAdmissionRefusal) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<JobAdmissionCapture>
    private var claimed = false
    @Synchronized internal fun claim(): Boolean = if (claimed) false else { claimed = true; true }
    internal fun attempted(token: JobAdmissionAttempt) { attempted.invoke(token) }
    internal fun rejected(token: JobAdmissionRefusal) { rejected.invoke(token) }
}
