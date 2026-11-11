package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.core.*
import java.time.ZoneId

/** Display escaping never becomes an IO handle. Backslash/control characters remain reversible. */
fun visible(value: String): String = buildString {
    value.forEach { c -> when {
        c == '\\' -> append("\\\\")
        c == '\n' -> append("\\n")
        c == '\r' -> append("\\r")
        c == '\t' -> append("\\t")
        c.isISOControl() || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' -> append("\\u${c.code.toString(16).padStart(4, '0')}")
        else -> append(c)
    } }
}
fun identity(location: Location): String = when (location) {
    is Location.Local -> location.navigationPath.value
    is Location.Document -> "${location.documentUri}\ngrant: ${location.grantUri}"
    is Location.Remote -> "${location.path.value}\nprotocol: ${location.endpoint.protocol}\nendpoint/account context: ${location.endpoint.id.value}\nhost: ${location.endpoint.host}\nport: ${location.endpoint.port}" +
        (location.endpoint.share?.let { "\nshare: $it" } ?: "")
    is Location.Archive -> "${identity(location.container)}\narchive member: ${location.memberPath}"
}
/** Structural separators remain lines; only raw scalar values are escaped. */
fun displayIdentity(location: Location): String = when (location) {
    is Location.Local -> visible(location.navigationPath.value)
    is Location.Document -> "${visible(location.documentUri)}\ngrant: ${visible(location.grantUri)}"
    is Location.Remote -> "${visible(location.path.value)}\nprotocol: ${location.endpoint.protocol}\nendpoint/account context: ${visible(location.endpoint.id.value)}\nhost: ${visible(location.endpoint.host)}\nport: ${location.endpoint.port}" +
        (location.endpoint.share?.let { "\nshare: ${visible(it)}" } ?: "")
    is Location.Archive -> "${displayIdentity(location.container)}\narchive member: ${visible(location.memberPath)}"
}
fun <T> metadata(value: Metadata<T>, format: (T) -> String = { it.toString() }): String = when (value) {
    is Metadata.Reported -> format(value.value)
    is Metadata.Synthetic -> "~${format(value.value)} (synthetic: ${visible(value.explanation)})"
    is Metadata.Unknown -> "? (${value.reason})"
}
fun fieldText(entry: DirectoryEntry, field: ListingField, settings: ViewSettings, zone: ZoneId = ZoneId.systemDefault()): String {
    val m = entry.metadata
    fun principal(p: Principal) = listOfNotNull(p.name?.let(::visible), p.numericId?.toString()).joinToString(" / ")
    return when (field) {
        ListingField.NAME -> visible(entry.rawName)
        ListingField.TYPE -> metadata(m.type)
        ListingField.MODE -> metadata(m.mode) { symbolicMode(it, m.type.valueOrNull()) } +
            if (m.mode is Metadata.Unknown) "" else when (val type = m.type) {
                is Metadata.Synthetic -> " (type synthetic: ${visible(type.explanation)})"
                is Metadata.Unknown -> " (type ? ${type.reason})"
                is Metadata.Reported -> ""
            }
        ListingField.LINK_COUNT -> metadata(m.linkCount)
        ListingField.OWNER -> metadata(m.owner, ::principal)
        ListingField.GROUP -> metadata(m.group, ::principal)
        ListingField.SIZE -> metadata(m.sizeBytes) { if (it >= 0) formatSize(it, settings.sizeFormat) else "invalid ($it)" }
        ListingField.MODIFIED -> metadata(m.modified) { settings.formatTimestamp(it, zone) }
        ListingField.SYMLINK_TARGET -> metadata(m.symlinkTarget, ::visible)
        ListingField.INODE -> metadata(m.inode)
        ListingField.DEVICE -> metadata(m.device)
        ListingField.ALLOCATED_BLOCKS -> metadata(m.allocatedBlocks) { "${it.count} × ${it.unitBytes} B" }
    }
}
fun details(entry: DirectoryEntry, settings: ViewSettings): String = buildString {
    append(displayIdentity(entry.location)); append("\n\n")
    ListingField.entries.forEach { append(it.name); append(": "); append(fieldText(entry, it, settings)); append('\n') }
    append("MODE OCTAL: ${metadata(entry.metadata.mode) { "0${it.bits.toString(8).padStart(3, '0')}" }}\n")
    append("ACCESSED: ${metadata(entry.metadata.accessed)}\nCHANGED: ${metadata(entry.metadata.changed)}\nCREATED: ${metadata(entry.metadata.created)}\n")
    append("RESOLVED LOCAL (metadata only): ${metadata(entry.metadata.resolvedLocalPath) { visible(it.value) }}\n")
    append("Object identity: ${if (entry.evidence.objectToken == null) "unavailable" else "reported"}; revision: ${if (entry.evidence.revisionToken == null) "unavailable" else "reported"}\n")
    append("Symbolic links are acted on as links; directory-link browsing is currently restricted.")
}

/** Raw permission bits, including setuid/setgid/sticky; type is separately reported metadata. */
fun symbolicMode(mode: PosixMode, type: EntryType?): String = buildString {
    append(when (type) {
        EntryType.REGULAR_FILE -> '-'; EntryType.DIRECTORY -> 'd'; EntryType.SYMBOLIC_LINK -> 'l'
        EntryType.BLOCK_DEVICE -> 'b'; EntryType.CHARACTER_DEVICE -> 'c'; EntryType.FIFO -> 'p'
        EntryType.SOCKET -> 's'; else -> '?'
    })
    val bits = mode.bits
    for (group in 0..2) {
        val shift = (2 - group) * 3
        append(if (bits and (4 shl shift) != 0) 'r' else '-')
        append(if (bits and (2 shl shift) != 0) 'w' else '-')
        val executable = bits and (1 shl shift) != 0
        val special = bits and (0x800 shr group) != 0
        append(if (special) if (group == 2) if (executable) 't' else 'T' else if (executable) 's' else 'S' else if (executable) 'x' else '-')
    }
}
fun operationName(request: OperationRequest): String = when (request) {
    is OperationRequest.Copy -> "Copy"; is OperationRequest.Move -> "Move"; is OperationRequest.Delete -> "Permanent delete"
    is OperationRequest.Rename -> "Rename"; is OperationRequest.Create -> if (request.kind == CreationKind.DIRECTORY) "Create directory" else "Create file"
    is OperationRequest.Checksum -> request.algorithm.name; is OperationRequest.ReplaceContent -> "Replace content"
    is OperationRequest.SetMode -> "Set mode"; is OperationRequest.SetOwner -> "Set owner"; is OperationRequest.CreateLink -> "Create link"
}
