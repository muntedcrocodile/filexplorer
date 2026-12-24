// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import android.content.Context
import android.os.Environment
import android.util.Log
import dev.muntedcrocodile.filexplorer.archive.ArchivePasswords
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
        fun fromJson(o: JSONObject) = Tab(
            id = o.getString("id"), location = Location.fromJson(o.getJSONObject("location")),
            back = o.optJSONArray("back").locations(), forward = o.optJSONArray("forward").locations(),
            overrides = ViewOverrides.fromJson(o.optJSONObject("overrides")),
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
)

private fun JSONArray?.locations(): List<Location> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { runCatching { Location.fromJson(getJSONObject(it)) }.getOrNull() }

/**
 * Process-wide workspace: tabs with their own location/history/view overrides, bookmarks,
 * global view defaults and named presets. Persisted to filesDir/workspace.json.
 */
object Workspace {
    private const val TAG = "FXWorkspace"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(WorkspaceState())
    val state: StateFlow<WorkspaceState> = _state.asStateFlow()
    private val _dirs = MutableStateFlow<Map<String, DirState>>(emptyMap())
    val dirs: StateFlow<Map<String, DirState>> = _dirs.asStateFlow()
    private val loads = ConcurrentHashMap<String, Job>()
    private var file: File? = null
    private var saveJob: Job? = null

    /** Listeners told about explorer-originated navigation (used for terminal sync). */
    val navigationListeners = mutableListOf<(tabId: String, location: Location) -> Unit>()

    val home: Location get() = Location.Local(Environment.getExternalStorageDirectory().absolutePath)

    @Synchronized
    fun load(context: Context) {
        if (file != null) return
        val f = File(context.filesDir, "workspace.json")
        file = f
        val loaded = runCatching { if (f.exists()) parse(JSONObject(f.readText())) else null }
            .onFailure { Log.w(TAG, "Workspace state unreadable; starting fresh") }.getOrNull()
        _state.value = loaded?.takeIf { it.tabs.isNotEmpty() } ?: run {
            val t = Tab(location = home)
            (loaded ?: WorkspaceState()).copy(tabs = listOf(t), active = t.id)
        }
        state.value.tabs.forEach { refresh(it.id) }
    }

    private fun parse(o: JSONObject): WorkspaceState {
        val tabs = o.optJSONArray("tabs")?.let { a -> (0 until a.length()).mapNotNull { runCatching { Tab.fromJson(a.getJSONObject(it)) }.getOrNull() } } ?: emptyList()
        val bookmarks = o.optJSONArray("bookmarks")?.let { a ->
            (0 until a.length()).mapNotNull { i -> runCatching { a.getJSONObject(i).let { Bookmark(it.getString("name"), Location.fromJson(it.getJSONObject("location"))) } }.getOrNull() }
        } ?: emptyList()
        val presets = o.optJSONObject("presets")?.let { p -> p.keys().asSequence().associateWith { ViewSettings.fromJson(p.getJSONObject(it)) } } ?: emptyMap()
        return WorkspaceState(
            tabs = tabs, active = o.optString("active").takeIf { id -> tabs.any { it.id == id } } ?: tabs.firstOrNull()?.id,
            split = o.optString("split").takeIf { id -> tabs.any { it.id == id } },
            bookmarks = bookmarks, defaults = ViewSettings.fromJson(o.optJSONObject("defaults")), presets = presets,
        )
    }

    private fun persist() {
        val f = file ?: return
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(300)
            val s = state.value
            val o = JSONObject().put("tabs", JSONArray(s.tabs.map { it.toJson() })).put("active", s.active ?: "")
                .put("split", s.split ?: "").put("defaults", s.defaults.toJson())
                .put("bookmarks", JSONArray(s.bookmarks.map { JSONObject().put("name", it.name).put("location", it.location.toJson()) }))
                .put("presets", JSONObject().also { p -> s.presets.forEach { (k, v) -> p.put(k, v.toJson()) } })
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(f)
        }
    }

    private fun mutate(block: (WorkspaceState) -> WorkspaceState) { _state.update(block); persist() }

    private fun updateTab(id: String, block: (Tab) -> Tab) = mutate { s -> s.copy(tabs = s.tabs.map { if (it.id == id) block(it) else it }) }

    // --- navigation ----------------------------------------------------------

    /** Explorer navigation: records history and notifies listeners (terminal sync). */
    fun navigate(tabId: String, location: Location, fromShell: Boolean = false) {
        val tab = state.value.tab(tabId) ?: return
        if (tab.location == location) { refresh(tabId); return }
        updateTab(tabId) { it.copy(location = location, back = (it.back + it.location).takeLast(50), forward = emptyList()) }
        refresh(tabId)
        if (!fromShell) navigationListeners.forEach { it(tabId, location) }
    }

    fun back(tabId: String) {
        val tab = state.value.tab(tabId) ?: return
        val target = tab.back.lastOrNull() ?: return
        updateTab(tabId) { it.copy(location = target, back = it.back.dropLast(1), forward = listOf(it.location) + it.forward) }
        refresh(tabId)
        navigationListeners.forEach { it(tabId, target) }
    }

    fun forward(tabId: String) {
        val tab = state.value.tab(tabId) ?: return
        val target = tab.forward.firstOrNull() ?: return
        updateTab(tabId) { it.copy(location = target, back = it.back + it.location, forward = it.forward.drop(1)) }
        refresh(tabId)
        navigationListeners.forEach { it(tabId, target) }
    }

    fun refresh(tabId: String) {
        val tab = state.value.tab(tabId) ?: return
        val location = tab.location
        loads[tabId]?.cancel()
        _dirs.update { m -> m + (tabId to (m[tabId]?.takeIf { it.location == location }?.copy(loading = true, error = null) ?: DirState(location))) }
        loads[tabId] = scope.launch {
            val result = try {
                val listing = ArchivePasswords.withTab(tabId) { FileSystems.of(location).list(location) }
                DirState(location, false, listing.entries, listing.totalBlocks, listing.complete, listing.note, null, System.currentTimeMillis())
            } catch (e: FsException) {
                DirState(location, false, error = e, loadedAt = System.currentTimeMillis())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                DirState(location, false, error = FsException(dev.muntedcrocodile.filexplorer.fs.FsError.IO, e.message ?: e.javaClass.simpleName, e))
            }
            if (state.value.tab(tabId)?.location == location) _dirs.update { it + (tabId to result) }
        }
    }

    /** Refreshes every tab showing [location] (after an operation changed it). */
    fun refreshShowing(location: Location?) {
        for (t in state.value.tabs) if (location == null || t.location == location) refresh(t.id)
    }

    // --- tabs ----------------------------------------------------------------

    fun openTab(location: Location, activate: Boolean = true): String {
        val t = Tab(location = location)
        mutate { s -> s.copy(tabs = s.tabs + t, active = if (activate) t.id else s.active) }
        refresh(t.id)
        return t.id
    }

    fun activate(id: String) = mutate { s -> if (s.tabs.any { it.id == id }) s.copy(active = id, split = if (s.split == id) s.active else s.split) else s }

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
        _dirs.update { it - id }
        state.value.tabs.forEach { if (dirs.value[it.id] == null) refresh(it.id) }
        closeListeners.forEach { it(id) }
    }

    val closeListeners = mutableListOf<(String) -> Unit>()

    /** Shows [id] (or a new tab at the active location) as the second pane; null closes the split. */
    fun setSplit(id: String?) = mutate { s ->
        if (id == null) s.copy(split = null)
        else if (id == s.active) s
        else s.copy(split = id)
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
    fun removeBookmark(location: Location) = mutate { s -> s.copy(bookmarks = s.bookmarks.filter { it.location != location }) }

    fun setDefaults(settings: ViewSettings) = mutate { it.copy(defaults = settings) }
    fun setOverrides(tabId: String, overrides: ViewOverrides) = updateTab(tabId) { it.copy(overrides = overrides) }
    fun resetOverrides(tabId: String) = updateTab(tabId) { it.copy(overrides = ViewOverrides()) }

    /** Changes one tab's effective settings (stored as overrides relative to the defaults). */
    fun setTabSettings(tabId: String, settings: ViewSettings) =
        updateTab(tabId) { it.copy(overrides = ViewOverrides.diff(state.value.defaults, settings)) }

    fun savePreset(name: String, settings: ViewSettings) = mutate { it.copy(presets = it.presets + (name to settings)) }
    fun deletePreset(name: String) = mutate { it.copy(presets = it.presets - name) }
}
