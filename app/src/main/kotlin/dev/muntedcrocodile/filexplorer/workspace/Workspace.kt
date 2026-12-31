// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import android.content.Context
import android.os.Environment
import android.util.Log
import dev.muntedcrocodile.filexplorer.archive.ArchivePasswords
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.LocalNetwork
import java.io.File
import java.util.UUID
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import dev.muntedcrocodile.filexplorer.remote.SignIns
import dev.muntedcrocodile.filexplorer.remote.withRemoteCancellation
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class Tab(
    val id: String = UUID.randomUUID().toString(),
    val location: Location,
    val back: List<Location> = emptyList(),
    val forward: List<Location> = emptyList(),
    val overrides: ViewOverrides = ViewOverrides(),
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("location", location.toJson())
        .put("back", JSONArray(back.takeLast(50).map { it.toJson() })).put("forward", JSONArray(forward.take(50).map { it.toJson() }))
        .put("overrides", overrides.toJson())

    companion object {
        /** [dropped] is called for each history entry or override set that cannot be read. */
        fun fromJson(o: JSONObject, dropped: () -> Unit = {}) = Tab(
            id = o.getString("id"), location = Location.fromJson(o.getJSONObject("location")),
            back = o.optJSONArray("back").locations(dropped), forward = o.optJSONArray("forward").locations(dropped),
            overrides = runCatching { ViewOverrides.fromJson(o.optJSONObject("overrides")) }.getOrElse { dropped(); ViewOverrides() },
        )
    }
}

data class Bookmark(val name: String, val location: Location)

data class WorkspaceState(
    val tabs: List<Tab> = emptyList(),
    val active: String? = null,
    /** Second visible tab in the two-directory workspace, or null for a single pane. */
    val split: String? = null,
    val bookmarks: List<Bookmark> = emptyList(),
    val defaults: ViewSettings = ViewSettings(),
    val presets: Map<String, ViewSettings> = emptyMap(),
    val transfer: TransferDefaults = TransferDefaults(),
) {
    val activeTab get() = tabs.firstOrNull { it.id == active } ?: tabs.firstOrNull()
    fun tab(id: String?) = tabs.firstOrNull { it.id == id }
    fun settingsFor(tab: Tab) = tab.overrides.resolve(defaults)
}

/** Listing of one tab's directory. */
data class DirState(
    val location: Location,
    val loading: Boolean = true,
    val entries: List<Entry> = emptyList(),
    val totalBlocks: Long? = null,
    val complete: Boolean = true,
    val note: String? = null,
    val error: FsException? = null,
    val loadedAt: Long = 0,
    /** Stable for a loading copy, unique for every newly published listing. */
    val contentId: Any = Any(),
)

/** Lossy names or a faulty backend can give two entries one location, which list keys cannot tell apart. */
private suspend fun Listing.distinct(): Listing {
    val seen = HashSet<Location>()
    val repeated = LinkedHashSet<Location>()
    for (e in entries) if (!seen.add(e.location)) repeated.add(e.location)
    if (repeated.isEmpty()) return this
    val reached = reached(repeated)
    val unique = entries.distinctBy { it.location }.map { reached[it.location] ?: it }
    val message = "Some entries have the same address and are shown once."
    val joined = note?.let { it + (if (it.endsWith(".")) " " else "; ") + message } ?: message
    return copy(entries = unique, complete = false, note = joined)
}

/** Which file a shared address opens is the backend's choice, not the listing order. Ask it, so
 * the row describes what operations will change. An address it cannot answer for is left out. */
private suspend fun reached(addresses: Set<Location>): Map<Location, Entry> {
    val found = HashMap<Location, Entry>()
    // Each address is a round trip. A server that repeats everything must not stall the listing.
    for (address in addresses.take(MAX_REPEATED_STATS)) {
        currentCoroutineContext().ensureActive()
        try {
            FileSystems.of(address).stat(address).takeIf { it.location == address }?.let { found[address] = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is FsException && (e.error == FsError.DISCONNECTED || e.error == FsError.AUTH)) break
        }
    }
    return found
}

private const val MAX_REPEATED_STATS = 100

/** Copies of unreadable workspace files kept beside it. */
private const val KEEP_ASIDE = 3

private fun JSONArray?.locations(dropped: () -> Unit): List<Location> =
    if (this == null) emptyList() else (0 until length()).mapNotNull {
        runCatching { Location.fromJson(getJSONObject(it)) }.onFailure { dropped() }.getOrNull()
    }

/**
 * Process-wide workspace: tabs with their own location/history/view overrides, bookmarks,
 * global view defaults and named presets. Persisted to filesDir/workspace.json.
 */
object Workspace : WorkspaceStore()

open class WorkspaceStore internal constructor(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val homePath: () -> String = { Environment.getExternalStorageDirectory().absolutePath },
    private val list: (String, Location) -> Listing = { _, location ->
        location.remoteOrigin()?.let {
            if (!Remote.store.matches(it)) throw FsException(dev.muntedcrocodile.filexplorer.fs.FsError.INVALID,
                "Remote location unavailable. Check its saved connection, then choose \"Use current connection…\".")
        }
        FileSystems.of(location).list(location)
    },
) {
    private val _state = MutableStateFlow(WorkspaceState())
    val state = _state.asStateFlow()
    private val _dirs = MutableStateFlow<Map<String, DirState>>(emptyMap())
    val dirs = _dirs.asStateFlow()
    private val loads = mutableMapOf<String, Job>()
    /** By tab: the last given-up sign-in when the user asked for its list. */
    private val refusalsSeen = mutableMapOf<String, Long>()
    private var started = false
    private var file: File? = null
    private val writer = WorkspaceWriter(scope) { writeWorkspace(checkNotNull(file), it) }
    val saveStatus = writer.status

    val home: Location get() = Location.Local(homePath())

    private val _notice = MutableStateFlow<String?>(null)
    /** A problem with the saved workspace that the user must hear about once. */
    val notice = _notice.asStateFlow()
    fun dismissNotice() { _notice.value = null }

    @Synchronized
    fun load(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        scope.launch { loadFile(File(app.filesDir, "workspace.json")) }
    }

    /**
     * Never replaces a saved workspace it could not fully read: entries that fail to parse are
     * dropped from the session, and the original file is first kept beside it (unreadable-<time>).
     * If the file cannot be kept, nothing is saved this session.
     */
    internal fun loadFile(f: File) {
        val exists = f.exists()
        var dropped = 0
        val loaded = if (!exists) null else try {
            parse(JSONObject(f.readText())) { dropped++ }
        } catch (e: Exception) {
            Log.w("FXWorkspace", "Workspace state unreadable")
            dropped = -1
            null
        }
        var writable = true
        if (dropped != 0) {
            val aside = File(f.parentFile, "${f.name}.unreadable-${System.currentTimeMillis()}")
            // An unreadable file moves aside; a partly read one is copied so the session can save.
            val kept = runCatching { keepAside(f, aside, move = dropped < 0) }.isSuccess
            writable = kept
            _notice.value = when {
                !kept -> "The saved workspace could not be read and could not be kept aside. Changes are not saved this session."
                dropped < 0 -> "The saved workspace could not be read. It was kept as ${aside.name}; starting with a new workspace."
                else -> "$dropped saved workspace entr${if (dropped == 1) "y" else "ies"} could not be read and were left out. The original was kept as ${aside.name}."
            }
        }
        val initial = loaded?.takeIf { it.tabs.isNotEmpty() } ?: run {
            val t = Tab(location = home)
            (loaded ?: WorkspaceState()).copy(tabs = listOf(t), active = t.id)
        }
        synchronized(this) {
            mutate { initial }
            if (writable) {
                file = f
                if (!f.exists()) writer.save(initial)
            }
        }
    }

    /** Makes [aside] durable before any save can replace [f], then keeps only the newest copies. */
    private fun keepAside(f: File, aside: File, move: Boolean) {
        val dir = requireNotNull(f.parentFile)
        if (move) check(f.renameTo(aside)) else {
            val tmp = File(dir, aside.name + ".tmp")
            try {
                f.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it); it.fd.sync() } }
                java.nio.file.Files.move(tmp.toPath(), aside.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally { tmp.delete() }
        }
        // As for saves: a platform that cannot fsync a directory still has the renamed copy.
        runCatching {
            java.nio.channels.FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        }
        val prefix = f.name + ".unreadable-"
        runCatching {
            // The copy just made always stays, whatever the clock said for earlier ones.
            dir.listFiles { _, name -> name != aside.name && name.startsWith(prefix) && name.removePrefix(prefix).toLongOrNull() != null }
                .orEmpty().sortedByDescending { it.name.removePrefix(prefix).toLong() }.drop(KEEP_ASIDE - 1).forEach { it.delete() }
        }
    }

    /** Parses each entry on its own; [dropped] is called for every entry that cannot be read. */
    private fun parse(o: JSONObject, dropped: () -> Unit): WorkspaceState {
        fun <T> each(block: () -> T): T? = runCatching(block).onFailure { dropped() }.getOrNull()
        // A present top-level field of the wrong type is dropped like any unreadable entry.
        fun <T> field(name: String, type: Class<T>): T? {
            if (!o.has(name)) return null
            val value = o.opt(name)
            return if (type.isInstance(value)) type.cast(value) else { dropped(); null }
        }
        val tabs = field("tabs", JSONArray::class.java)?.let { a -> (0 until a.length()).mapNotNull { each { Tab.fromJson(a.getJSONObject(it), dropped) } } } ?: emptyList()
        val bookmarks = field("bookmarks", JSONArray::class.java)?.let { a ->
            (0 until a.length()).mapNotNull { i -> each { a.getJSONObject(i).let { Bookmark(it.getString("name"), Location.fromJson(it.getJSONObject("location"))) } } }
        } ?: emptyList()
        val presets = field("presets", JSONObject::class.java)?.let { p ->
            p.keys().asSequence().toList().mapNotNull { k -> each { k to ViewSettings.fromJson(p.getJSONObject(k)) } }.toMap()
        } ?: emptyMap()
        val active = field("active", String::class.java)
        val split = field("split", String::class.java)
        val defaults = field("defaults", JSONObject::class.java)?.let { d -> each { ViewSettings.fromJson(d) } } ?: ViewSettings()
        // Files saved up to 0.2.1 have none.
        val transfer = field("transfer", JSONObject::class.java)?.let { TransferDefaults.fromJson(it, dropped) } ?: TransferDefaults()
        return WorkspaceState(
            tabs = tabs, active = active.takeIf { id -> tabs.any { it.id == id } } ?: tabs.firstOrNull()?.id,
            split = split.takeIf { id -> tabs.any { it.id == id } },
            bookmarks = bookmarks, defaults = defaults,
            presets = presets, transfer = transfer,
        )
    }

    @Synchronized
    fun retrySave() { if (file != null) writer.save(state.value) }

    /** [tapped] is the tab whose bookmark the user has just tapped, see [refresh]. */
    @Synchronized
    private fun mutate(tapped: String? = null, block: (WorkspaceState) -> WorkspaceState) {
        val old = state.value
        val next = block(old)
        if (next == old) return
        _state.value = next
        retrySave()
        // Only visible tabs own listings. A hidden tab reloads when it reappears.
        val visible = setOfNotNull(next.active, next.split)
        for (id in dirs.value.keys - visible) {
            tickets.remove(id)
            loads.remove(id)?.cancel()
            refusalsSeen.remove(id)
            _dirs.value = dirs.value - id
        }
        for (id in visible) {
            if (dirs.value[id]?.location != next.tab(id)?.location) refresh(id, tapped = id == tapped)
        }
    }

    private fun updateTab(id: String, block: (Tab) -> Tab) = mutate { s -> s.copy(tabs = s.tabs.map { if (it.id == id) block(it) else it }) }

    // --- navigation ----------------------------------------------------------

    /** Probes (including archive admission) must still belong to the same navigation. */
    class Ticket internal constructor(val tabId: String, val origin: Location)
    private val tickets = mutableMapOf<String, Ticket>()
    private val lastCwd = mutableMapOf<String, String?>()
    private val pending = mutableMapOf<String, Tab>()
    private val _pendingTargets = MutableStateFlow<Map<String, Location>>(emptyMap())
    /** Per tab, the location a navigation is waiting on the shell to confirm. */
    val pendingTargets = _pendingTargets.asStateFlow()
    private fun publishPending() { _pendingTargets.value = pending.mapValues { it.value.location } }
    class Reveal(val directory: Location, val target: Location)
    private val _reveals = MutableStateFlow<Map<String, Reveal>>(emptyMap())
    val reveals = _reveals.asStateFlow()
    private val targets = mutableMapOf<String, Location>()
    internal var requestShell: (String, String) -> Boolean = { _, _ -> false }
    internal var onNavigate: (String) -> Unit = {}
    internal var onRejected: (String) -> Unit = {}

    @Synchronized
    fun ticket(tabId: String): Ticket? = state.value.tab(tabId)?.takeIf { tabId !in pending }?.let {
        Ticket(tabId, it.location).also { ticket -> tickets[tabId] = ticket }
    }

    @Synchronized
    fun current(ticket: Ticket) = tickets[ticket.tabId] === ticket && state.value.tab(ticket.tabId)?.location == ticket.origin

    @Synchronized
    fun navigate(tabId: String, location: Location, reveal: Location? = null) {
        val tab = state.value.tab(tabId) ?: return
        val next = if (tab.location == location) tab else
            tab.copy(location = location, back = (tab.back + tab.location).takeLast(50), forward = emptyList())
        request(next, reveal)
    }

    @Synchronized
    fun back(tabId: String) {
        val tab = state.value.tab(tabId) ?: return
        val target = tab.back.lastOrNull() ?: return
        request(tab.copy(location = target, back = tab.back.dropLast(1), forward = listOf(tab.location) + tab.forward))
    }

    @Synchronized
    fun forward(tabId: String) {
        val tab = state.value.tab(tabId) ?: return
        val target = tab.forward.firstOrNull() ?: return
        request(tab.copy(location = target, back = tab.back + tab.location, forward = tab.forward.drop(1)))
    }

    private fun request(next: Tab, reveal: Location? = null) {
        val id = next.id
        tickets.remove(id)
        pending[id] = next
        publishPending()
        targets.remove(id)
        if (reveal != null) targets[id] = reveal
        val location = next.location
        if (location is Location.Local && requestShell(id, location.path)) return
        commit(next)
    }

    /**
     * Stops waiting for the shell; the tab keeps its last confirmed location and history for now.
     * The shell has no cancel for a queued cd. If it later really arrives there, [shellReport]
     * follows it: one shared location (spec "synchronized navigation", ADR-0003/0005) beats a
     * diverged explorer, and the reveal of the abandoned request is not restored.
     */
    @Synchronized
    fun cancelPending(tabId: String) {
        if (pending.remove(tabId) == null) return
        publishPending()
        targets.remove(tabId)
    }

    /**
     * Replaces a tab's (unavailable) location with its rebound equivalent without adding history.
     * History entries on the same confirmed endpoint identity move with it; others stay unavailable.
     */
    @Synchronized
    fun rebind(tabId: String, expected: Location, location: Location) {
        val tab = state.value.tab(tabId) ?: return
        // Only the location the user confirmed, to a known identity on the same connection.
        if (tab.location != expected) return
        val from = expected.remoteOrigin() ?: return
        val to = location.remoteOrigin() ?: return
        if (to.connectionId != from.connectionId || to.fingerprint == null || location != expected.reboundFrom(from, to)) return
        val move = { l: Location -> l.reboundFrom(from, to) }
        request(tab.copy(location = location, back = tab.back.map(move), forward = tab.forward.map(move)))
    }

    /** Called on Main with a fresh snapshot, including immediately after requesting cd. */
    @Synchronized
    internal fun shellReport(id: String, waiting: Boolean, cwd: String?, connected: Boolean) {
        if (waiting) return
        val tab = state.value.tab(id) ?: return
        val changed = lastCwd.put(id, cwd) != cwd
        val next = pending.remove(id)
        if (next != null) {
            publishPending()
            if (connected && cwd != null && next.location == Location.Local(cwd)) return commit(next)
            targets.remove(id)
            onRejected(id)
        }
        // The shell may have moved elsewhere while a request was pending (for example a typed cd).
        if (changed && connected && cwd != null && tab.location is Location.Local && tab.location.path != cwd) {
            commit(tab.copy(location = Location.Local(cwd), back = (tab.back + tab.location).takeLast(50), forward = emptyList()))
        }
    }

    private fun commit(next: Tab) {
        val id = next.id
        tickets.remove(id)
        if (pending.remove(id) != null) publishPending()
        val reveal = targets.remove(id)
        _reveals.value = if (reveal == null) reveals.value - id else reveals.value + (id to Reveal(next.location, reveal))
        onNavigate(id)
        if (state.value.tab(id)?.location == next.location) refresh(id)
        else updateTab(id) { next.copy(overrides = it.overrides) }
    }

    @Synchronized
    fun consumedReveal(id: String, reveal: Reveal) {
        if (reveals.value[id] === reveal) _reveals.value = reveals.value - id
    }

    /**
     * [automatic]: the user did not ask for it, so it does not repeat a sign-in question that was given up.
     * If it replaces a load that the user asked for, a question from before that may still come again.
     * [tapped] only for a bookmark or Retry that the user has just tapped: then the app may ask for access to the local network.
     */
    @Synchronized
    fun refresh(tabId: String, automatic: Boolean = false, tapped: Boolean = false) {
        val tab = state.value.tab(tabId) ?: return
        if (tabId != state.value.active && tabId != state.value.split) return
        val location = tab.location
        val replaced = loads.remove(tabId)?.also { it.cancel() }
        val seen = if (!automatic) SignIns.refusals else if (replaced != null) refusalsSeen[tabId] ?: 0 else 0
        refusalsSeen[tabId] = seen
        val previous = dirs.value[tabId]?.takeIf { it.location == location }
        _dirs.value = dirs.value + (tabId to (previous?.copy(loading = true, error = null) ?: DirState(location)))
        val load = scope.launch(if (tapped) LocalNetwork.tapped() else EmptyCoroutineContext, CoroutineStart.LAZY) {
            val result = try {
                val listing = withRemoteCancellation(RemoteCancellation(refusals = seen)) { ArchivePasswords.withTab(tabId) { list(tabId, location).distinct() } }
                DirState(location, false, listing.entries, listing.totalBlocks, listing.complete, listing.note, null, System.currentTimeMillis())
            } catch (e: FsException) {
                DirState(location, false, error = LocalNetwork.inTab(e), loadedAt = System.currentTimeMillis())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                DirState(location, false, error = FsException(dev.muntedcrocodile.filexplorer.fs.FsError.IO, e.message ?: e.javaClass.simpleName, e))
            }
            synchronized(this@WorkspaceStore) {
                // Job identity is the generation, even for A → B → A or repeated refreshes.
                if (loads[tabId] === coroutineContext[Job] && state.value.tab(tabId)?.location == location) {
                    loads.remove(tabId)
                    _dirs.value = dirs.value + (tabId to result)
                }
            }
        }
        loads[tabId] = load
        load.start()
    }

    @Synchronized
    internal fun loading(id: String) = loads[id]

    @Synchronized
    fun invalidate() {
        for (id in dirs.value.keys) {
            _dirs.value = dirs.value - id
            refresh(id)
        }
    }

    /** Refreshes every tab showing [location] (after an operation changed it). */
    fun refreshShowing(location: Location?) {
        for (t in state.value.tabs) if (location == null || t.location == location) refresh(t.id, automatic = true)
    }

    // --- tabs ----------------------------------------------------------------

    fun openTab(location: Location, activate: Boolean = true, tapped: Boolean = false): String {
        val t = Tab(location = location)
        mutate(t.id.takeIf { tapped }) { s -> s.copy(tabs = s.tabs + t, active = if (activate) t.id else s.active) }
        return t.id
    }

    @Synchronized
    fun activate(id: String, tapped: Boolean = false) {
        val failed = dirs.value[id]?.error != null
        mutate(id.takeIf { tapped }) { s -> if (s.tabs.any { it.id == id }) s.copy(active = id, split = if (s.split == id) s.active else s.split) else s }
        // The tab was on screen already, with its message.
        if (tapped && failed && dirs.value[id]?.error != null) refresh(id, tapped = true)
    }

    @Synchronized
    fun closeTab(id: String) {
        mutate { s ->
            val remaining = s.tabs.filter { it.id != id }
            if (remaining.isEmpty()) {
                val t = Tab(location = home)
                s.copy(tabs = listOf(t), active = t.id, split = null)
            } else {
                val idx = s.tabs.indexOfFirst { it.id == id }
                val active = if (s.active == id) remaining[(idx - 1).coerceAtLeast(0).coerceAtMost(remaining.size - 1)].id else s.active
                val split = s.split.takeIf { it != id && it != active }
                s.copy(tabs = remaining, active = active, split = split)
            }
        }
        tickets.remove(id)
        if (pending.remove(id) != null) publishPending()
        lastCwd.remove(id)
        targets.remove(id)
        _reveals.value = reveals.value - id
        closeListeners.forEach { it(id) }
    }

    val closeListeners = mutableListOf<(String) -> Unit>()

    /** Shows [id] (or a new tab at the active location) as the second pane; null closes the split. */
    fun setSplit(id: String?) = mutate { s ->
        if (id == null) s.copy(split = null)
        else if (id == s.active) s
        else s.copy(split = id)
    }

    /** Shows a tab at [location] beside the active one: one that is there, else a new one. */
    fun showBeside(location: Location) = mutate { s ->
        val there = s.tabs.filter { it.location == location && it.id != s.active }
        when {
            there.any { it.id == s.split } -> s
            there.isNotEmpty() -> s.copy(split = there.first().id)
            else -> Tab(location = location).let { s.copy(tabs = s.tabs + it, split = it.id) }
        }
    }

    fun openSplit() {
        val s = state.value
        val other = s.tabs.firstOrNull { it.id != s.active }?.id ?: openTab(s.activeTab?.location ?: home, activate = false)
        setSplit(other)
    }

    fun moveTab(id: String, delta: Int) = mutate { s ->
        val i = s.tabs.indexOfFirst { it.id == id }
        val j = (i + delta).coerceIn(0, s.tabs.size - 1)
        if (i < 0 || i == j) s else s.copy(tabs = s.tabs.toMutableList().also { l -> val t = l.removeAt(i); l.add(j, t) })
    }

    // --- bookmarks & settings -------------------------------------------------

    fun addBookmark(name: String, location: Location) = mutate { s -> s.copy(bookmarks = s.bookmarks.filter { it.location != location } + Bookmark(name, location)) }
    fun rebindBookmark(bookmark: Bookmark, next: Location) = mutate { s ->
        s.copy(bookmarks = s.bookmarks.map { if (it == bookmark) it.copy(location = next) else it })
    }
    /** Only [bookmark]: another one can have the same location. */
    fun removeBookmark(bookmark: Bookmark) = mutate { s -> s.copy(bookmarks = s.bookmarks - bookmark) }
    fun removeBookmark(location: Location) = mutate { s -> s.copy(bookmarks = s.bookmarks.filter { it.location != location }) }

    /** [change] gets the values of this moment, not those last drawn, so quick changes do not undo each other. */
    fun changeTransfer(change: (TransferDefaults) -> TransferDefaults) = mutate { it.copy(transfer = change(it.transfer)) }
    fun setDefaults(settings: ViewSettings) = mutate { it.copy(defaults = settings) }
    fun setOverrides(tabId: String, overrides: ViewOverrides) = updateTab(tabId) { it.copy(overrides = overrides) }
    fun resetOverrides(tabId: String) = updateTab(tabId) { it.copy(overrides = ViewOverrides()) }

    /** Changes one tab's effective settings (stored as overrides relative to the defaults), keeping its view mode. */
    fun setTabSettings(tabId: String, settings: ViewSettings) =
        updateTab(tabId) { it.copy(overrides = ViewOverrides.diff(state.value.defaults, settings).copy(viewMode = it.overrides.viewMode)) }

    /** List or grid for one tab only; LIST is stored as "inherit". */
    fun setViewMode(tabId: String, mode: ViewMode) =
        updateTab(tabId) { it.copy(overrides = it.overrides.copy(viewMode = mode.takeIf { m -> m != ViewMode.LIST })) }

    fun savePreset(name: String, settings: ViewSettings) = mutate { it.copy(presets = it.presets + (name to settings)) }
    fun deletePreset(name: String) = mutate { it.copy(presets = it.presets - name) }
}
