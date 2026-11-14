package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.storage.*

/** Process-local original proof references for the trusted Root binder ONLY.
 * Membership/Native proof is not durable intent, read/job/disposal permission. */
class ArchiveIncompleteTreeProof private constructor(private val stage:ArchivePrivateTreeStage,
    val work:NativeTreeSourceWork,val opening:NativeIncompleteTreeOpening,val permit:NativeIncompleteTreePermit) {
    @Volatile private var unknownDelivery=false
    val deliveryUncertain:Boolean get()=unknownDelivery
    internal fun markDeliveryUncertain(){unknownDelivery=true}
    internal fun belongsTo(actual:ArchivePrivateTreeStage)=stage===actual
    internal companion object {
        fun issue(stage:ArchivePrivateTreeStage,work:NativeTreeSourceWork,opening:NativeIncompleteTreeOpening,permit:NativeIncompleteTreePermit)=
            ArchiveIncompleteTreeProof(stage,work,opening,permit)
    }
    override fun toString()="ArchiveIncompleteTreeProof([original process-local proof], deliveryUncertain=$unknownDelivery)"
}
class ArchiveIncompleteProofFact internal constructor(val attempted:Boolean,val opening:NativeIncompleteProofSnapshot?,
    val knownProof:Boolean,val deliveryUncertain:Boolean)
