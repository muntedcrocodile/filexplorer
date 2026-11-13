package dev.muntedcrocodile.filexplorer.core

/** Explicit per-operation choice. Neither value supplies parent identity or a reusable
 * directory binding. Original observations remain immutable under either choice. */
enum class ObservedParentPolicy {
    ORIGINAL_FACTS,
    DAV_SINGLE_CHILD_CREATION_TIME_RISK,
}

/** Pure shape validation only, never evidence of an acknowledgement or safe effect.
 * Execution must separately capture the actual child acknowledgement and post-facts,
 * verify final bytes and preserve every original fact/failed expectation. */
fun OperationRequest.validateObservedParentPolicy() {
    val choice = observedPathConsent() ?: return
    if (choice.parentPolicy == ObservedParentPolicy.ORIGINAL_FACTS) return
    val parent = requireNotNull(choice.parent)
    val remote = parent.location as? Location.Remote
    require(remote?.endpoint?.protocol == RemoteProtocol.HTTPS_WEBDAV)
    require(choice.outputInterpretation == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
    require(choice.limits.maxFiles == 1) { "Parent risk requires a single-child operation budget" }
    require(parent.expected.metadata.type == Metadata.Reported(EntryType.DIRECTORY))
    when (this) {
        is OperationRequest.Create -> require(kind == CreationKind.EMPTY_FILE && this.parent == parent.location && choice.sources.isEmpty())
        is OperationRequest.Copy -> require(sources.size == 1 && destinationDirectory == parent.location &&
            (choice.sources.size == 1 || (choice.sources.isEmpty() && destinationRawName != null)))
        // Empty observed sources is only a structural shape for a separately catalog-bound
        // managed regular source. Engine/authoritative image validation still requires that
        // actual admission; this does not grant a private read or weaken parent checks.
        else -> error("Parent risk is limited to one-file Create/Copy")
    }
}
