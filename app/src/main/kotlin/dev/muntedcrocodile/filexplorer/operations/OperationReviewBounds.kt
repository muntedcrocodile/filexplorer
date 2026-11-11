package dev.muntedcrocodile.filexplorer.operations

import dev.muntedcrocodile.filexplorer.core.*
import java.math.BigInteger

/** Per-review retained text bound, separate from transfer bytes/counts. Reject, never truncate. */
internal class OperationReviewBounds {
    private var remaining = 256 * 1024 // UTF-16 code units, not a total JVM heap-size claim.
    fun text(value: String?) { if (value != null) { require(value.length <= remaining); remaining -= value.length } }
    fun location(value: Location, depth: Int = 0) {
        require(depth <= 16)
        when (value) {
            is Location.Local -> text(value.navigationPath.value)
            is Location.Document -> { text(value.documentUri); text(value.grantUri) }
            is Location.Remote -> { text(value.endpoint.id.value); text(value.endpoint.host); text(value.endpoint.share); text(value.path.value) }
            is Location.Archive -> { text(value.memberPath); location(value.container, depth + 1) }
        }
    }
    private fun fact(value: Metadata<*>) {
        if (value is Metadata.Synthetic) text(value.explanation)
        when (val raw = value.valueOrNull()) {
            is String -> text(raw)
            is Principal -> text(raw.name)
            is AbsolutePath -> text(raw.value)
            is BigInteger -> require(raw.bitLength() <= 4096)
        }
    }
    fun entry(row: DirectoryEntry) {
        location(row.location); text(row.rawName); text(row.evidence.objectToken); text(row.evidence.revisionToken)
        fact(row.evidence.sizeBytes); fact(row.evidence.modified)
        val m = row.metadata
        for (v in listOf(m.type, m.mode, m.linkCount, m.owner, m.group, m.sizeBytes, m.modified, m.accessed,
            m.changed, m.created, m.symlinkTarget, m.resolvedLocalPath, m.inode, m.device, m.allocatedBlocks)) fact(v)
    }
}
