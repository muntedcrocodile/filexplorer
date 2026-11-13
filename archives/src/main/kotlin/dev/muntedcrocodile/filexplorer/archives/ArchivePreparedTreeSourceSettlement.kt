package dev.muntedcrocodile.filexplorer.archives

/** Actual original source-index settlement only. It does not freeze/dispose the
 * independently retained tree, attest a journal commit, or grant reads/jobs. */
class ArchivePreparedTreeSourceSettlement private constructor(private val parent:ArchiveSession,
    private val stage:ArchivePrivateTreeStage) {
    companion object {
        internal fun issued(parent:ArchiveSession,stage:ArchivePrivateTreeStage)=ArchivePreparedTreeSourceSettlement(parent,stage)
    }
    internal fun belongsTo(actualParent:ArchiveSession,actualStage:ArchivePrivateTreeStage)=parent===actualParent&&stage===actualStage
    override fun toString()="ArchivePreparedTreeSourceSettlement([actual original source index])"
}
