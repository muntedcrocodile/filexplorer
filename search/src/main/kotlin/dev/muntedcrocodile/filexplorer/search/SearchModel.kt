package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import java.time.Instant

sealed interface NameQuery {
    /** Case-sensitive substring over the complete raw name, including hidden names. Empty matches all. */
    data class Literal(val value: String) : NameQuery { override fun toString() = "Literal(length=${value.length})" }
    /** Whole-name glob: *, ?, character classes, backslash escaping. No path/globstar traversal. */
    data class Glob(val value: String) : NameQuery { override fun toString() = "Glob(length=${value.length})" }
    /** Whole raw-name RE2 match, not substring/window matching. See bounded dialect in README. */
    data class Regex(val value: String) : NameQuery { override fun toString() = "Regex(length=${value.length})" }
}
enum class UnknownFilter { EXCLUDE, INCLUDE_AS_UNKNOWN, MARK_INCOMPLETE }
enum class SyntheticFilter { REJECT_AS_UNKNOWN, USE_RAW_SYNTHETIC }
data class MetadataFilters(
    val types: Set<EntryType>? = null,
    val minimumBytes: Long? = null, val maximumBytes: Long? = null,
    val modifiedFrom: Instant? = null, val modifiedThrough: Instant? = null,
    val ownerId: Long? = null, val groupId: Long? = null,
    val unknown: UnknownFilter = UnknownFilter.MARK_INCOMPLETE,
    val synthetic: SyntheticFilter = SyntheticFilter.REJECT_AS_UNKNOWN,
) {
    init {
        require(minimumBytes == null || minimumBytes >= 0); require(maximumBytes == null || maximumBytes >= 0)
        require(minimumBytes == null || maximumBytes == null || minimumBytes <= maximumBytes)
        require(modifiedFrom == null || modifiedThrough == null || modifiedFrom <= modifiedThrough)
    }
}
data class SearchLimits(
    val maxDepth: Int = 64, val maxItems: Long = 100_000, val maxResults: Long = 10_000,
    val maxDirectories: Int = 10_000, val maxPendingDirectories: Int = 4096,
    val maxTrackedAddressUnits: Long = 4 * 1024 * 1024,
    val maxRawNameUnits: Int = 4096,
    val maxContentFiles: Int = 1000,
) { init {
    require(maxDepth in 0..256 && maxItems > 0 && maxResults > 0 && maxDirectories in 1..100_000)
    require(maxPendingDirectories in 1..100_000 && maxTrackedAddressUnits > 0 && maxRawNameUnits in 1..16_384 && maxContentFiles > 0)
} }
enum class ContentEncoding { AUTO_UNICODE, UTF8, UTF16_LE, UTF16_BE }
/** Remote/provider bytes are opt-in. Permission is a total budget, including BOM/probe bytes. */
sealed interface ContentPermission {
    data object LocalOnly : ContentPermission
    data class AllowRemoteCost(val maxObservedBytes: Long) : ContentPermission { init { require(maxObservedBytes > 0) } }
}
data class LiteralContentQuery(val literal: String, val encoding: ContentEncoding = ContentEncoding.AUTO_UNICODE,
    val maxBytesPerFile: Long = 16 * 1024 * 1024, val maxTotalBytes: Long = 64 * 1024 * 1024,
    val permission: ContentPermission = ContentPermission.LocalOnly) {
    init { require(literal.isNotEmpty() && literal.length <= 8192 && maxBytesPerFile > 0 && maxTotalBytes > 0) }
    override fun toString() = "LiteralContentQuery(length=${literal.length}, encoding=$encoding)"
}
data class SearchRequest(val root: Location, val name: NameQuery = NameQuery.Literal(""),
    val filters: MetadataFilters = MetadataFilters(), val content: LiteralContentQuery? = null,
    val limits: SearchLimits = SearchLimits())
enum class FilterFact { REPORTED, SYNTHETIC_USED, UNKNOWN_INCLUDED }
data class ContentMatch(val firstUtf16Offset: Long, val observedBytes: Long, val observedRemoteBytes: Long,
    val verifiedSource: ObservedObject)
data class SearchMatch(val entry: DirectoryEntry, val filterFacts: Set<FilterFact>, val content: ContentMatch? = null)
enum class SearchIssueCode {
    ACCESS_OR_LISTING, CHANGED_SOURCE, CONTENT_READ, CONTENT_ENCODING, CONTENT_BUDGET, CONTENT_PERMISSION,
    WEAK_CONTENT_EVIDENCE, UNKNOWN_METADATA, UNKNOWN_ENTRY_TYPE, OVERSIZED_NAME,
    DEPTH_LIMIT, ITEM_LIMIT, RESULT_LIMIT, DIRECTORY_LIMIT, PENDING_LIMIT, ADDRESS_MEMORY_LIMIT,
    REPEATED_DIRECTORY, OUTSIDE_BOUNDARY, INVALID_ROOT,
}
data class SearchIssue(val code: SearchIssueCode, val location: Location, val failure: Failure? = null)
data class SearchSummary(val complete: Boolean, val visitedItems: Long, val matchedItems: Long,
    val listedDirectories: Int, val contentFiles: Int, val observedContentBytes: Long,
    val observedRemoteContentBytes: Long, val issues: Long)
sealed interface SearchEvent {
    data class Match(val value: SearchMatch) : SearchEvent
    data class Incomplete(val issue: SearchIssue) : SearchEvent
    data class ContentProgress(val location: Location, val fileBytes: Long, val totalBytes: Long, val remoteBytes: Long) : SearchEvent
    data class Finished(val summary: SearchSummary) : SearchEvent
}
