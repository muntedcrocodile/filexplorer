package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.Deferred

/** These statuses describe enumeration, not a fabricated empty directory. */
enum class ListingStatus { UNLOADED, LOADING, STREAMING, PARTIAL, DENIED, FAILED, CANCELLED, COMPLETE }
data class DirectoryListing(
    val location: Location,
    val status: ListingStatus = ListingStatus.UNLOADED,
    val entries: List<DirectoryEntry> = emptyList(),
    val parent: ParentNavigation = ParentNavigation.Boundary(BoundaryKind.ACCESS_LIMIT, "Parent not loaded"),
    val parentFailure: Failure? = null,
    val totals: Metadata<BlockCount> = unknown(),
    val failures: List<Failure> = emptyList(),
    val directoryIdentity: DirectoryIdentity? = null,
)
enum class SelectionValidity { UNVERIFIED, OBSERVED, VERIFIED, STALE }
/** An address alone never selects its replacement. Evidence is captured, not refreshed in place. */
data class SelectedObject(val source: SourceObject, val validity: SelectionValidity)
/** In-memory custody only: actual original input owner, never persisted/restored as a capability. */
data class HeldTerminalSource(val tab: TabId, val session: SessionId, val binding: ShellBinding, val owner: ShellOwner?,
    val pending: NavigationRequestId?, val reason: String, val observedAt: NativePosition? = null)
data class WorkspaceTab(
    val state: TabState,
    val selected: List<SelectedObject> = emptyList(),
    val listing: DirectoryListing = DirectoryListing(state.navigation.current),
    val navigationAttempt: DirectoryListing? = null,
    val heldTerminal: HeldTerminalSource? = null,
) {
    fun rows(global: ViewSettings): List<ListingRow> = ListingView.rows(listing.entries, listing.parent, state.viewOverrides.resolve(global))
    fun isSelected(entry: DirectoryEntry): Boolean = selected.any {
        (it.validity == SelectionValidity.OBSERVED || it.validity == SelectionValidity.VERIFIED) && it.source.location == entry.location && it.source.expected == entry.evidence
    }
}
data class Bookmark(val id: String, val name: String, val location: Location) {
    init { require(id.isNotBlank() && name.isNotBlank()) }
}
data class WorkspaceSnapshot(
    val tabs: List<WorkspaceTab>, val active: TabId?, val visible: List<TabId>,
    val bookmarks: List<Bookmark>, val defaults: ViewSettings, val presets: List<ViewPreset>,
    val unavailable: Failure? = null,
    val retainedTerminals: List<HeldTerminalSource> = emptyList(),
)
data class ScanResult(val listing: DirectoryListing, val navigationCommitted: Boolean, val failure: Failure? = null)
/** Awaiting/collecting from a screen does not own the scan. Use controller.cancelScan explicitly. */
class ScanTask internal constructor(val id: String, private val result: Deferred<ScanResult>) {
    suspend fun await(): ScanResult = result.await()
}
/** Ephemeral one-use consent preview; never persisted or automatically confirmed. */
data class DeletePreview(val token: String, val tab: TabId, val sources: List<SourceObject>, val recursiveScope: List<SourceObject>? = null)
data class WorkspaceLimits(val maxEntries: Int = 100_000, val maxTabs: Int = 64, val maxHistory: Int = 4096,
    val maxSelection: Int = 10_000, val maxBookmarks: Int = 4096, val maxPresets: Int = 256) {
    init { require(maxEntries in 1..1_000_000 && maxTabs in 1..256 && maxHistory in 1..100_000 &&
        maxSelection in 1..100_000 && maxBookmarks in 1..100_000 && maxPresets in 1..4096) }
}

/** Only confirmed durable facts. No pending requests, scans, job submissions, sessions or output. */
data class SavedTab(val id: TabId, val current: Location, val history: List<Location>,
    val selection: List<SourceObject>, val overrides: ViewOverrides)
data class WorkspaceRecord(val tabs: List<SavedTab> = emptyList(), val active: TabId? = null,
    val visible: List<TabId> = emptyList(), val bookmarks: List<Bookmark> = emptyList(),
    val defaults: ViewSettings = ViewSettings(), val presets: List<ViewPreset> = emptyList())

internal fun unavailableTerminal() = TerminalAvailability.Unavailable(
    ShellUnavailableReason.INTEGRATION_UNAVAILABLE, "No genuine live terminal driver integrated")
internal fun SavedTab.restore() = WorkspaceTab(TabState(id, NavigationState(current, history),
    Selection(selection.map { it.location }.toSet()), overrides, unavailableTerminal()),
    selection.map { SelectedObject(it, SelectionValidity.UNVERIFIED) })
internal fun WorkspaceSnapshot.record() = WorkspaceRecord(tabs.map {
    SavedTab(it.state.id, it.state.navigation.current, it.state.navigation.history,
        it.selected.map { selected -> selected.source }, it.state.viewOverrides)
}, active, visible, bookmarks, defaults, presets)
internal class WorkspaceError(val failure: Failure) : Exception()
internal fun fail(code: FailureCode, message: String): Nothing = throw WorkspaceError(Failure(code, message))
