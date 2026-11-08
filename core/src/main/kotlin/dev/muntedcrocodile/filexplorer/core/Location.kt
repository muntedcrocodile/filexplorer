package dev.muntedcrocodile.filexplorer.core

import java.net.URI

@JvmInline value class EndpointId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class AbsolutePath(val value: String) {
    init { require(value.startsWith('/') && '\u0000' !in value) }
}

enum class RemoteProtocol { SFTP, SMB3, HTTPS_WEBDAV }

/** Non-secret connection identity. Credentials/trust records live outside this model.
 * id distinguishes accounts/namespaces on the same server. Paths are never normalized here.
 */
data class RemoteEndpoint(
    val id: EndpointId,
    val protocol: RemoteProtocol,
    val host: String,
    val port: Int,
    val share: String? = null,
) {
    init {
        require(host.isNotBlank() && host.none { it.isWhitespace() || it in "/@?#" })
        require(port in 1..65535)
        require((protocol == RemoteProtocol.SMB3) == (share != null))
        require(share == null || (share.isNotBlank() && share.none { it in "/\\\u0000" }))
    }
}

/** Identity is independent of display text; a resolved symlink path belongs in metadata.
 * Remote WebDAV paths retain their exact URI encoding; SFTP/SMB paths retain backend spelling.
 * Document IDs are opaque. Archive member names may be unsafe for extraction; browsing does
 * not authorize extraction, and this type deliberately does not sanitize them into aliases.
 */
sealed interface Location {
    data class Local(val navigationPath: AbsolutePath) : Location
    data class Remote(val endpoint: RemoteEndpoint, val path: AbsolutePath) : Location
    data class Document(val documentUri: String, val grantUri: String) : Location {
        init { requireContentUri(documentUri); requireContentUri(grantUri) }
    }
    data class Archive(val container: Location, val memberPath: String) : Location {
        init { require('\u0000' !in memberPath) }
    }
}

private fun requireContentUri(value: String) {
    val uri = URI(value)
    require(uri.scheme == "content" && !uri.rawAuthority.isNullOrEmpty())
    require(uri.rawUserInfo == null && uri.rawFragment == null)
}

enum class BoundaryKind { FILESYSTEM_ROOT, ENDPOINT_ROOT, PROVIDER_GRANT, ARCHIVE_ROOT, ACCESS_LIMIT }
sealed interface ParentNavigation {
    data class Available(val location: Location) : ParentNavigation
    data class Boundary(val kind: BoundaryKind, val reason: String) : ParentNavigation
}

/** A parent row is a navigation control and cannot enter Selection or an OperationRequest. */
sealed interface ListingRow {
    data class Parent(val navigation: ParentNavigation) : ListingRow
    data class Item(val entry: DirectoryEntry) : ListingRow
}
