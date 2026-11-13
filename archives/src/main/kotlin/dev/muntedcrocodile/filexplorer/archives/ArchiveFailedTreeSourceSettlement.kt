package dev.muntedcrocodile.filexplorer.archives

/** Resource-joins evidence only; not normal preparation, Native cleanup eligibility,
 * a manifest, catalog/job authority, disposition or quota-release permission. */
class ArchiveFailedTreeSourceSettlement private constructor(private val stage:ArchivePrivateTreeStage) {
    companion object { internal fun issued(stage:ArchivePrivateTreeStage)=ArchiveFailedTreeSourceSettlement(stage) }
    internal fun belongsTo(actual:ArchivePrivateTreeStage)=stage===actual
    override fun toString()="ArchiveFailedTreeSourceSettlement([original failed source joins])"
}
enum class ArchiveTreePrimaryFailureKind { CANCELLED, ARCHIVE, OTHER }
enum class ArchiveFailedSourceResources { UNSETTLED, CONFIRMED, UNCERTAIN }
class ArchiveFailedTreeSourceFact internal constructor(val primaryKind:ArchiveTreePrimaryFailureKind?,val archiveCode:ArchiveCode?,
    val resources:ArchiveFailedSourceResources,val actualWorkerRunning:Boolean,val callbackUncertain:Boolean,val settlementIssued:Boolean) {
    override fun toString()="ArchiveFailedTreeSourceFact(primary=$primaryKind, resources=$resources)"
}
