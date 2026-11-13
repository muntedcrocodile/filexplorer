package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*

/** Destination intent, kept separate from the actual private source's native metadata.
 * These values carry no catalog, source-read, mutation or recovery authority. */
enum class ManagedTreeMetadataPolicy { REPORT_LOSSES, REQUIRE_EXACT }
enum class ManagedTreeMetadataField { POSIX_MODE, MODIFIED_TIME }
enum class ManagedTreeSourceLoss { NOT_REPORTED, SYNTHETIC_TIME }
data class ManagedTreeMetadataLoss(val field: ManagedTreeMetadataField, val reason: ManagedTreeSourceLoss)
data class ManagedTreeTargetMetadata(
    val nativeIndex: Int,
    val archiveLocation: Location.Archive?,
    val syntheticDirectory: Boolean,
    val archiveMetadata: EntryMetadata,
    val preservePosixMode: Boolean = true,
    val preserveModificationTime: Boolean = true,
    val policy: ManagedTreeMetadataPolicy = ManagedTreeMetadataPolicy.REPORT_LOSSES,
    val knownSourceLosses: List<ManagedTreeMetadataLoss> = emptyList(),
) {
    internal fun owned(chargeText:(Long)->Unit={}): ManagedTreeTargetMetadata {
        require(nativeIndex in 0..10_000)
        var text = 0L
        fun charge(value: String) { require(value.length <= 16_384); text += value.length; require(text <= 131_072) }
        fun fact(value: Metadata<*>) {
            if (value is Metadata.Synthetic) charge(value.explanation)
            when (val actual = value.valueOrNull()) {
                is String -> charge(actual)
                is Principal -> actual.name?.let(::charge)
                is AbsolutePath -> charge(actual.value)
                is java.math.BigInteger -> require(actual.bitLength() <= 256)
            }
        }
        archiveMetadata.run {
            listOf(type,mode,linkCount,owner,group,sizeBytes,modified,accessed,changed,created,
                symlinkTarget,resolvedLocalPath,inode,device,allocatedBlocks).forEach(::fact)
        }
        archiveLocation?.let { location ->
            var current: Location = location; var depth = 0
            while (true) {
                require(depth++ < 16)
                when (val actual = current) {
                    is Location.Archive -> { charge(actual.memberPath); current = actual.container }
                    is Location.Local -> { charge(actual.navigationPath.value); break }
                    is Location.Remote -> { charge(actual.path.value); charge(actual.endpoint.host); charge(actual.endpoint.id.value); actual.endpoint.share?.let(::charge); break }
                    is Location.Document -> { charge(actual.documentUri); charge(actual.grantUri); break }
                }
            }
        }
        val losses = ArrayList<ManagedTreeMetadataLoss>()
        val iterator = knownSourceLosses.iterator()
        while (iterator.hasNext()) { require(losses.size < 2); losses += iterator.next() }
        require(losses.distinct().size == losses.size)
        require(losses.none { (it.field == ManagedTreeMetadataField.POSIX_MODE && !preservePosixMode) ||
            (it.field == ManagedTreeMetadataField.MODIFIED_TIME && !preserveModificationTime) })
        chargeText(text)
        return copy(knownSourceLosses = java.util.Collections.unmodifiableList(losses))
    }
}
