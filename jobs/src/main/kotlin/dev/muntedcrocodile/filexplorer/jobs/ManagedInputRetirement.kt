package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*

/** Original process handoff AFTER actual disposition-task completion, native unlink/sync/close
 * acknowledgement and durable DISPOSED. This is not reconstructed by receipt lookup or phase.
 * The App must additionally retain its SAME original row/cap and finish its metadata protocol. */
class ManagedInputRetirement private constructor(private val issuer:Any,
    val admission:ManagedInputAdmission,val receipt:ManagedInputDiscardReceipt) {
    internal fun belongsTo(actualIssuer:Any,actualAdmission:ManagedInputAdmission)=issuer===actualIssuer&&admission===actualAdmission
    internal companion object {
        fun issue(issuer:Any,admission:ManagedInputAdmission,receipt:ManagedInputDiscardReceipt)=ManagedInputRetirement(issuer,admission,receipt)
    }
}
