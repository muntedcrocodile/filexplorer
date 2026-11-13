package dev.muntedcrocodile.filexplorer.archives

import java.util.Collections

/** Validated private preparation and original target intent only. This is not a
 * published extraction, an applied-metadata result, or a source/read/job/disposal
 * capability. Original acquisition facts do not upgrade remote identity. */
class ArchiveNativeTreeReport internal constructor(val rootName:String,options:ExtractionOptions,
    val regularBytes:Long,targetMetadata:List<ArchiveTreeTargetMetadata>,
    skipped:List<SkippedArchiveMember>,knownSourceLosses:List<ExtractionMetadataLoss>,
    sourceOrigins:List<ArchiveSourceOrigin>) {
    val options:ExtractionOptions=options.copy()
    val targetMetadata:List<ArchiveTreeTargetMetadata> = frozen(targetMetadata.map{
        ArchiveTreeTargetMetadata(it.nativeIndex,it.archiveLocation,it.syntheticDirectory,it.archiveMetadata,it.options.copy(),it.knownSourceLosses)
    })
    val skipped:List<SkippedArchiveMember> = frozen(skipped)
    val knownSourceLosses:List<ExtractionMetadataLoss> = frozen(knownSourceLosses)
    /** SAME original provenance, including existing request/receipt facts. No new
     * private SourceObject or Native manifest/token is minted for this report. */
    val sourceOrigins:List<ArchiveSourceOrigin> = frozen(sourceOrigins)
    override fun toString()="ArchiveNativeTreeReport(${targetMetadata.size} target entries, ${skipped.size} skipped, ${knownSourceLosses.size} source losses)"
    private fun <T> frozen(values:List<T>):List<T> = Collections.unmodifiableList(ArrayList(values))
}
