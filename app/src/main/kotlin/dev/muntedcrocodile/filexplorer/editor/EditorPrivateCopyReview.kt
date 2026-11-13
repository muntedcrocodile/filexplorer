package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*

/** Opaque original screen/service review. Metadata does not grant native authority. */
class EditorPrivateCopyReview internal constructor(internal val owner:Any,
    internal val handle:EditorDocumentHandle,internal val runtime:dev.muntedcrocodile.filexplorer.runtime.ApplicationRuntime,internal val actual:PrivateInputDispositionReview){
    val token:String=java.util.UUID.randomUUID().toString()
    val facts:PrivateInputFacts get()=actual.facts
    val eligibility:ManagedDiscardEligibility? get()=actual.eligibility
    val destinationDurability:ManagedDiscardDestinationDurability? get()=actual.destinationDurability
    val refusal:Failure? get()=actual.refusal
}
