package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*

/** One explicitly acquired archive and its original owners. Concrete native and legacy
 * lifecycles remain distinct; AsyncContentClose is implemented ONLY by native sessions. */
abstract class ArchiveSession:AutoCloseable {
    abstract val container:Location
    abstract val format:ArchiveFormat
    abstract val acquisitionChain:List<ArchiveAcquisition>
    open val sourceOrigins:List<ArchiveSourceOrigin> get()=emptyList()
    internal abstract fun reserveContentOwner():ArchiveContentOwners.Owner
    abstract fun inspectContentOwners(limit:Int=100):Outcome<ArchiveContentCustodySnapshot>
    abstract suspend fun selectForExtraction(locations:List<Location.Archive>):ArchiveSelection
    /** Prepare in the original actual native tree pool. Private preparation only:
     * no legacy fallback, submission or catalog admission. Original source
     * interpretation/cost consent and budgets remain unchanged. */
    open suspend fun stageNativeTree(selection:ArchiveSelection,outputName:String,options:ExtractionOptions,
        actualTrees:ArchivePrivateTrees,retainStage:(ArchivePrivateTreeStage)->Unit):ArchivePrivateTreeStage=reject(ArchiveCode.UNSUPPORTED)
    /** Detach ONLY the original parent source index after genuine normal source
     * work joins. Root/catalog must independently retain the SAME tree owners. */
    open suspend fun detachPreparedTreeSource(stage:ArchivePrivateTreeStage,
        retainOpaqueSettlement:(ArchivePreparedTreeSourceSettlement)->Unit):Outcome<ArchivePreparedTreeSourceSettlement> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Archive source detach is unavailable"))
    open fun verifiesPreparedTreeSourceSettlement(stage:ArchivePrivateTreeStage,
        actual:ArchivePreparedTreeSourceSettlement):Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Archive source settlement is unavailable"))
    abstract suspend fun extract(selection:ArchiveSelection,outputName:String,options:ExtractionOptions=ExtractionOptions(),consent:ArchiveConsent):PrivateExtractionTree
    abstract suspend fun extractAll(outputName:String,options:ExtractionOptions=ExtractionOptions(),consent:ArchiveConsent):PrivateExtractionTree
    internal abstract suspend fun extractionContext(selection:ArchiveSelection):ExtractionContext
    abstract suspend fun workspace():ArchiveWorkspace
    internal abstract suspend fun validateOpen()
    internal abstract suspend fun readerAllowance(wanted:Int):Int
    internal abstract suspend fun readerWork(bytes:Long)
    abstract suspend fun list(emit:suspend(ArchiveMember)->Unit)
    abstract suspend fun materialize(member:ArchiveMember,rawOutputName:String=member.location.memberPath.removeSuffix("/").substringAfterLast('/')):PrivateArchiveOutput
    /** Retain the actual native output before CREATE or opaque decoding. Legacy
     * implementations cannot forward an after-return result as early custody. */
    open suspend fun materializeOwned(member:ArchiveMember,rawOutputName:String=member.location.memberPath.removeSuffix("/").substringAfterLast('/'),
        retainOutput:(PrivateArchiveOutput)->Unit):PrivateArchiveOutput=reject(ArchiveCode.UNSUPPORTED)
    abstract suspend fun openNested(member:ArchiveMember,nestedFormat:ArchiveFormat,consent:ArchiveConsent,password:CharArray?=null):ArchiveSession
    open suspend fun openNestedOwned(member:ArchiveMember,nestedFormat:ArchiveFormat,consent:ArchiveConsent,password:CharArray?=null,
        retainSession:(ArchiveSession)->Unit):ArchiveSession=reject(ArchiveCode.UNSUPPORTED)
}

/** Actual private output owner. A positive SourceObject never supplies private read or
 * managed-job authority; those are granted separately by its concrete original issuer. */
abstract class PrivateArchiveOutput:PreparedArchiveOutput {
    open val sourceOrigins:List<ArchiveSourceOrigin> get()=emptyList()
    open suspend fun <T> withManagedCopySource(retainActualBorrow:(ArchiveManagedCopySource)->Unit,
        action:suspend(ArchiveManagedCopySource)->T):T=reject(ArchiveCode.UNSUPPORTED)
}
