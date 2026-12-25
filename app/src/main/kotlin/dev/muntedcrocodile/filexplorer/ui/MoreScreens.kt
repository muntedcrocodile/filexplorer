// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.net.Uri
import android.os.Environment
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.muntedcrocodile.filexplorer.editor.SearchPatternException
import dev.muntedcrocodile.filexplorer.fs.DocumentFileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.remote.withRemoteCancellation
import dev.muntedcrocodile.filexplorer.search.MatchMode
import dev.muntedcrocodile.filexplorer.search.Search
import dev.muntedcrocodile.filexplorer.search.SearchEvent
import dev.muntedcrocodile.filexplorer.search.SearchQuery
import dev.muntedcrocodile.filexplorer.search.TypeFilter
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun OverlayHeader(title: String, onClose: () -> Unit, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.clickable(role = Role.Button, onClick = onClose).semantics { contentDescription = "Close" }.padding(end = 10.dp)) {
            Text("✕", color = Fx.muted, fontSize = 16.sp, modifier = Modifier.clearAndSetSemantics {})
        }
        Text(title, color = Fx.fg, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).semantics { heading() })
        actions()
    }
}

// ---------------------------------------------------------------- Search

/** Bytes for text such as "500 kB", "1.5 GiB" or "2048", or null when it is empty or cannot be read. */
internal fun parseSize(text: String): Long? {
    val (number, unit) = sizeText.matchEntire(text.trim().lowercase())?.destructured ?: return null
    if (unit.isEmpty()) return number.toLongOrNull()
    return (number.toDouble() * sizeUnits.getValue(unit)).toLong()
}

private val sizeUnits = mapOf("b" to 1L, "k" to 1000L, "kb" to 1000L, "kib" to 1024L, "m" to 1_000_000L, "mb" to 1_000_000L,
    "mib" to 1024L * 1024, "g" to 1_000_000_000L, "gb" to 1_000_000_000L, "gib" to 1024L * 1024 * 1024)
private val sizeText = Regex("""([0-9]+(?:\.[0-9]+)?) *([kmg]i?b|[bkmg])?""")

/** Why a size field cannot be used, or null. An empty one is no limit. */
internal fun sizeProblem(text: String): String? =
    if (text.isBlank() || parseSize(text) != null) null else "Use a size such as 500 kB, 10 MB or 4 GiB"

/** What the user typed into the search form. */
internal data class SearchForm(
    val pattern: String = "",
    val mode: MatchMode = MatchMode.LITERAL,
    val caseSensitive: Boolean = false,
    val type: TypeFilter = TypeFilter.ANY,
    val minSize: String = "",
    val maxSize: String = "",
    val days: String = "",
    val content: String = "",
    val hidden: Boolean = true,
) {
    /** False while a size cannot be read: searching without that limit would look as if it had matched. */
    val valid get() = sizeProblem(minSize) == null && sizeProblem(maxSize) == null

    fun query(root: Location, now: Long) = SearchQuery(root, pattern, mode, caseSensitive, type, parseSize(minSize), parseSize(maxSize),
        days.toIntOrNull()?.let { now - it * 86_400_000L }, null, hidden, content = content.ifEmpty { null })
}

/**
 * Each tab's last search, so that opening one result does not lose the others. A new search in the
 * tab replaces it; closing the tab or changing the connection it searched drops it. It is held in
 * memory only, never written to storage, and the oldest go once all of them hold over [maxMatches].
 */
internal class KeptSearches(private val maxMatches: Int = 2 * Search.MAX_MATCHES) {
    private val byTab = LinkedHashMap<String, SearchSession>()

    fun open(tabId: String): SearchSession = byTab[tabId] ?: SearchSession()

    /** Ends [session] if it still runs: nothing searches out of sight. */
    fun keep(tabId: String, session: SearchSession) {
        session.stop()
        byTab.remove(tabId)
        if (session.form == null) return // Nothing was searched.
        byTab[tabId] = session
        while (byTab.size > 1 && byTab.values.sumOf { it.results.size } > maxMatches) forget(byTab.keys.first())
    }

    fun forget(tabId: String) { byTab.remove(tabId)?.close() }

    fun forgetIf(gone: (root: Location) -> Boolean) =
        byTab.filterValues { s -> s.root?.let(gone) == true }.keys.forEach { forget(it) }
}

/** Owns the running job across Activity recreation. Results stay out of saved state. */
internal class SearchSession(
    private val events: (SearchQuery) -> Flow<SearchEvent> = Search::run,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** Where [results] are from and what was asked, or null before the first search. */
    var root by mutableStateOf<Location?>(null)
        private set
    var form: SearchForm? = null
        private set
    val results = mutableStateListOf<SearchEvent.Match>()
    var status by mutableStateOf<String?>(null)
        private set
    /** [status] says what went wrong. */
    var failed by mutableStateOf(false)
        private set
    var running by mutableStateOf(false)
        private set
    /** Whether [status] is worth reading out: how a search starts and ends, not its progress. */
    val announced get() = !running || status == STARTED
    private var cutShort = 0
    /** Matches so far. Past [Search.MAX_MATCHES] they are counted, not listed. */
    private var found = 0
    private var job: Job? = null
    private var generation = 0L
    /** The first [MAX_PROBLEMS] places that were not searched, or not completely. */
    val problems = mutableStateListOf<SearchEvent.Problem>()
    /** How many there were. They are reported, never folded into "not found". */
    var problemCount by mutableIntStateOf(0)
        private set

    private fun fail(text: String) {
        failed = true
        status = visibleText(text)
    }

    private fun broken(e: Throwable, root: Location) =
        "Search stopped after a problem: ${Search.problemText(e, root)} ${foundSoFar()} found so far; the rest was not searched" + firstOnly() + "."

    /** Past the limit the last count is a little old. */
    private fun foundSoFar() = if (found > results.size) "at least $found" else "$found"
    private fun firstOnly() = if (found > results.size) " (showing first ${results.size})" else ""

    /** Stops the search and drops everything it found. */
    fun close() {
        generation++
        job?.cancel()
        running = false
        clear()
        root = null
        form = null
        status = null
    }

    private fun clear() {
        results.clear()
        problems.clear()
        problemCount = 0
        cutShort = 0
        found = 0
        failed = false
    }

    fun stop() {
        if (!running) return
        generation++
        job?.cancel()
        running = false
        status = "Stopped: ${foundSoFar()} found so far" + cutShortText(cutShort) + "; the rest was not searched" + firstOnly()
    }

    fun start(q: SearchQuery, s: dev.muntedcrocodile.filexplorer.workspace.ViewSettings, typed: SearchForm = SearchForm()) {
        if (running) return
        val current = ++generation
        clear()
        root = q.root
        form = typed
        running = true
        status = STARTED
        job = scope.launch {
            try {
                withRemoteCancellation {
                    events(q).flowOn(Dispatchers.IO).collect { ev ->
                        if (generation != current) return@collect
                        when (ev) {
                            is SearchEvent.Match -> { results.add(ev); found = maxOf(found, results.size) }
                            is SearchEvent.Progress -> { found = ev.matches; status = "Searching… ${ev.visited} checked · ${visibleName(ev.current)}" }
                            is SearchEvent.Problem -> {
                                problemCount++
                                if (problems.size < MAX_PROBLEMS) problems.add(ev)
                            }
                            is SearchEvent.CutShort -> cutShort++
                            is SearchEvent.Finished -> {
                                found = ev.matches
                                val rootProblem = nothingSearched(q.root, ev, problems)
                                if (rootProblem != null) {
                                    problems.clear() // The status says it all.
                                    problemCount = 0
                                    fail(rootProblem)
                                } else status = "Finished: ${ev.visited} checked, ${ev.matches} found" +
                                    (if (ev.bytesRead > 0) ", ${Format.size(ev.bytesRead, s.sizeFormat)} of content read" else "") +
                                    cutShortText(cutShort) +
                                    firstOnly()
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SearchPatternException) {
                // Found before anything was searched. The message is for the user.
                if (generation == current) fail(e.message!!)
            } catch (e: Exception) {
                if (generation == current) fail(broken(e, q.root))
            } catch (e: LinkageError) {
                // A class that fails to initialise must not take the app down.
                if (generation == current) fail(broken(e, q.root))
            } finally {
                if (generation == current) running = false
            }
        }
    }

    companion object {
        private const val STARTED = "Searching…"
        /** Enough to see what is wrong. The rest is only counted. */
        const val MAX_PROBLEMS = 100
    }
}

/** What to say when [root] itself could not be read, which must not look like a search without matches. */
internal fun nothingSearched(root: Location, end: SearchEvent.Finished, problems: List<SearchEvent.Problem>): String? =
    problems.firstOrNull()?.takeIf { end.visited == 0 && it.location == root }
        ?.let { "Could not search \"${visibleName(root.name)}\". ${it.message}" }

/** A file read only in part may still hold the text, so the status says how many there were. */
internal fun cutShortText(files: Int): String = when (files) {
    0 -> ""
    1 -> ", 1 large file searched only in its first ${Search.CONTENT_LIMIT_TEXT}"
    else -> ", $files large files searched only in their first ${Search.CONTENT_LIMIT_TEXT}"
}

internal fun contentHint(remote: Boolean): String =
    (if (remote) "Content search downloads each candidate file (up to ${Search.CONTENT_LIMIT_TEXT} each) from this location. " else "") +
        "Only the first ${Search.CONTENT_LIMIT_TEXT} of each file is searched."

internal fun unsearchedPlaces(count: Int): String = if (count == 1) "1 place could not be searched" else "$count places could not be searched"

@Composable
private fun UnsearchedPlaces(session: SearchSession, onClose: () -> Unit) {
    AlertDialog(onDismissRequest = onClose,
        title = { Text(unsearchedPlaces(session.problemCount), fontSize = 14.sp) },
        text = {
            LazyColumn {
                items(session.problems) { p ->
                    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 4.dp)) {
                        Text(visibleName(p.location.display), color = Fx.muted, fontSize = 10.sp)
                        Text(visibleText(p.message), fontSize = 11.sp)
                    }
                }
                val more = session.problemCount - session.problems.size
                if (more > 0) item { Text("$more more are not listed.", color = Fx.muted, fontSize = 10.sp) }
            }
        },
        confirmButton = { TextButton(onClose) { Text("Close") } })
}

@Composable
private fun SizeField(label: String, text: String, options: KeyboardOptions, actions: KeyboardActions, modifier: Modifier, onChange: (String) -> Unit) {
    val problem = sizeProblem(text)
    OutlinedTextField(text, onChange, singleLine = true, label = { Text(label) }, isError = problem != null,
        supportingText = problem?.let { { Text(it, fontSize = 10.sp) } },
        keyboardOptions = options, keyboardActions = actions, modifier = modifier)
}

/** Over two thousand years, and far from overflowing the time it is subtracted from. */
private const val MAX_DAY_DIGITS = 6

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(route: Overlay.Search, onClose: () -> Unit) {
    val (root, tabId) = route
    val session = route.session
    val ws by Workspace.state.collectAsState()
    val last = remember { session.form ?: SearchForm() }
    var pattern by rememberSaveable { mutableStateOf(last.pattern) }
    var mode by rememberSaveable { mutableStateOf(last.mode) }
    var caseSensitive by rememberSaveable { mutableStateOf(last.caseSensitive) }
    var type by rememberSaveable { mutableStateOf(last.type) }
    var minSize by rememberSaveable { mutableStateOf(last.minSize) }
    var maxSize by rememberSaveable { mutableStateOf(last.maxSize) }
    var days by rememberSaveable { mutableStateOf(last.days) }
    var content by rememberSaveable { mutableStateOf(last.content) }
    var hidden by rememberSaveable { mutableStateOf(last.hidden) }
    var showPlaces by remember { mutableStateOf(false) }
    val remote = root is Location.Remote || root is Location.Document

    val form = SearchForm(pattern, mode, caseSensitive, type, minSize, maxSize, days, content, hidden)
    fun start() {
        if (!form.valid) return
        session.start(form.query(root, System.currentTimeMillis()), ws.defaults, form)
    }

    val searchKey = KeyboardOptions(imeAction = ImeAction.Search)
    // The keyboard goes too, because it covers the results. With a size that cannot be read, only the keyboard goes.
    val searchOnKey = KeyboardActions(onSearch = { defaultKeyboardAction(ImeAction.Done); start() })

    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        OverlayHeader("Search", onClose) {
            if (session.running) BarButton("Stop", Fx.danger, onClick = session::stop)
            else BarButton("Search", enabled = form.valid, onClick = ::start)
        }
        // Progress names long paths and must not push the results around. What ended the search is shown whole.
        // TalkBack reads out the start and the end, not each step. The text node is always there, because
        // one that is added together with its text may not be read out. Before a search it takes no space.
        val places = session.problemCount > 0 && !session.running
        val shape = when {
            session.status == null -> Modifier.height(0.dp).requiredSize(1.dp)
            places -> Modifier.clickable(onClickLabel = "Show them", role = Role.Button) { showPlaces = true }.padding(horizontal = 8.dp)
            else -> Modifier.padding(horizontal = 8.dp)
        }
        Text(buildAnnotatedString {
            append(session.status.orEmpty())
            if (places) {
                append(" · ")
                withStyle(SpanStyle(color = Fx.accentText)) { append(unsearchedPlaces(session.problemCount)) }
            }
        }, color = if (session.failed) Fx.dangerText else Fx.muted, fontSize = 10.sp,
            maxLines = if (session.running) 2 else Int.MAX_VALUE,
            modifier = shape.semantics { if (session.announced) liveRegion = LiveRegionMode.Polite })
        if (showPlaces) UnsearchedPlaces(session) { showPlaces = false }
        if (session.running) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Fx.accent, trackColor = Fx.panel2)
        LazyColumn(Modifier.weight(1f)) {
            item(key = "form") {
                Column(Modifier.padding(horizontal = 8.dp)) {
                    Text("In ${visibleName(root.display)} (recursive; links and archives are not followed)", color = Fx.muted, fontSize = 10.sp)
                    OutlinedTextField(pattern, { pattern = it }, singleLine = true, label = { Text("Name") }, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = searchKey, keyboardActions = searchOnKey)
                    FlowRow(Modifier.selectableGroup(), verticalArrangement = Arrangement.Center) {
                        MatchMode.entries.forEach { m -> ChoiceRow(m.label, mode == m) { mode = m } }
                        CheckRow("Match case", caseSensitive) { caseSensitive = it }
                    }
                    if (mode == MatchMode.REGEX) Text("\\w matches letters, digits and _ in any language, \\d matches digits. \\s and \\b know ASCII only.", color = Fx.muted, fontSize = 10.sp)
                    FlowRow(Modifier.selectableGroup()) {
                        TypeFilter.entries.forEach { t -> ChoiceRow(t.label, type == t) { type = t } }
                        CheckRow("Include hidden", hidden) { hidden = it }
                    }
                    Row {
                        SizeField("Min size", minSize, searchKey, searchOnKey, Modifier.weight(1f)) { minSize = it }
                        SizeField("Max size", maxSize, searchKey, searchOnKey, Modifier.weight(1f)) { maxSize = it }
                    }
                    OutlinedTextField(days, { days = it.filter(Char::isDigit).take(MAX_DAY_DIGITS) }, singleLine = true, label = { Text("Modified in the last (days)") }, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = searchKey.copy(keyboardType = KeyboardType.Number), keyboardActions = searchOnKey)
                    OutlinedTextField(content, { content = it }, singleLine = true, label = { Text("Containing text (optional)") }, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = searchKey, keyboardActions = searchOnKey)
                    if (content.isNotEmpty()) Text(contentHint(remote), color = if (remote) Fx.warn else Fx.muted, fontSize = 10.sp)
                }
            }
            session.root?.takeIf { it != root }?.let { from ->
                item(key = "from") {
                    Text("Results from ${visibleName(from.display)}", color = Fx.muted, fontSize = 10.sp,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                }
            }
            items(session.results) { m ->
                Column(Modifier.fillMaxWidth().clickable {
                    onClose()
                    if (m.entry.isDirectory) Workspace.navigate(tabId, m.entry.location)
                    else Workspace.navigate(tabId, m.parent, reveal = m.entry.location)
                }.padding(horizontal = 8.dp, vertical = 4.dp)) {
                    Text(visibleName(m.entry.name) + if (m.entry.isDirectory) "/" else "", color = if (m.entry.isDirectory) Fx.accent else Fx.fg, fontSize = 12.sp)
                    Text(visibleName(m.entry.location.display), color = Fx.muted, fontSize = 9.sp)
                    m.line?.let { Text(it, color = Fx.warn, fontSize = 10.sp, maxLines = 2) }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Locations & access

@Composable
fun LocationsScreen(tabId: String, pickTree: (String) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val ws by Workspace.state.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycle.addObserver(obs); onDispose { lifecycle.removeObserver(obs) }
    }
    val changes by Permissions.changes.collectAsState()
    val trees by produceState<List<Uri>>(emptyList(), refresh, changes) {
        value = withContext(Dispatchers.IO) { runCatching { Permissions.grantedTrees(context) } }
            .onFailure { AppState.show("Could not read persisted folder permissions") }.getOrDefault(emptyList())
    }
    val allFiles = remember(refresh) { Permissions.hasAllFiles() }
    var revoking by rememberSaveable { mutableStateOf<Uri?>(null) }
    revoking?.let { tree -> RevokeDialog(tree) { revoking = null } }
    fun go(l: Location) { onClose(); Workspace.navigate(tabId, l) }
    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        OverlayHeader("Locations & access", onClose)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(10.dp)) {
            SectionTitle("Storage access")
            Text(if (allFiles) "All-files access: granted. Android still hides other apps' private data and some system folders; on GrapheneOS, Storage Scopes can also limit what is visible."
                else "All-files access: not granted. Shared storage will only show what Android allows without it.",
                color = if (allFiles) Fx.fg else Fx.warn, fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                BarButton(if (allFiles) "Manage all-files access" else "Grant all-files access") { Permissions.requestAllFiles(context) }
                BarButton("Add document folder…") { pickTree(tabId) }
            }

            SectionTitle("Places")
            val places = listOf(
                "Shared storage" to Location.Local(Environment.getExternalStorageDirectory().absolutePath),
                "Downloads" to Location.Local(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath),
                "Filesystem root" to Location.Local("/"),
                "App home (shell home)" to Location.Local(java.io.File(context.filesDir, "home").absolutePath),
                "Removable / other volumes" to Location.Local("/storage"),
            )
            places.forEach { (label, loc) -> LocationRow(label, loc.display) { go(loc) } }

            SectionTitle("Document folders you granted")
            if (trees.isEmpty()) Text("None. Use \"Add document folder…\" to grant a folder from any storage provider.", color = Fx.muted, fontSize = 10.sp)
            trees.forEach { uri ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).clickable { go(DocumentFileSystem.rootOf(uri)) }.padding(vertical = 4.dp)) {
                        Text(visibleName(Uri.decode(uri.lastPathSegment ?: uri.toString())), fontSize = 12.sp, color = Fx.accent)
                        Text(uri.toString(), fontSize = 9.sp, color = Fx.muted)
                    }
                    BarButton("Revoke", Fx.danger) { revoking = uri }
                }
            }

            SectionTitle("Bookmarks")
            if (ws.bookmarks.isEmpty()) Text("No bookmarks. Use ☆ in the path bar.", color = Fx.muted, fontSize = 10.sp)
            ws.bookmarks.forEach { b ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        if (unavailable(b.location)) {
                            Text(visibleName(b.name), color = Fx.fg, fontSize = 11.sp)
                            Text(visibleName(b.location.display), color = Fx.muted, fontSize = 9.sp)
                            RebindLocation(b.location) { Workspace.rebindBookmark(b, it) }
                        } else LocationRow(b.name, b.location.display) { go(b.location) }
                    }
                    BarButton("Remove", Fx.danger) { Workspace.removeBookmark(b.location) }
                }
            }

            SectionTitle("Remote")
            LocationRow("Connections (SFTP, SMB, WebDAV)…", "Manage saved servers") { onClose(); AppState.push(Overlay.Connections) }
            SectionTitle("Editor")
            LocationRow("Recovery drafts…", "Unsaved edits kept by the editor") { onClose(); AppState.push(Overlay.Drafts) }
        }
    }
}

@Composable
private fun LocationRow(label: String, detail: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp)) {
        Text(visibleName(label), fontSize = 12.sp, color = Fx.accent)
        Text(visibleName(detail), fontSize = 9.sp, color = Fx.muted)
    }
}

// ---------------------------------------------------------------- About

@Composable
fun AboutScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val version = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).let { "${it.versionName} (${it.longVersionCode})" } }.getOrDefault("?") }
    val scroll = rememberScrollState()
    val licences = rememberLicences()
    var selected by remember { mutableStateOf<Licence?>(null) }
    selected?.let { licence ->
        LicenceScreen(licence) { selected = null }
        return
    }
    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        OverlayHeader("About FileXplorer", onClose)
        Column(Modifier.verticalScroll(scroll).padding(10.dp)) {
            Text("FileXplorer $version", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Text("Free software under the GNU Affero General Public License v3.0 or later. Source: https://github.com/muntedcrocodile/filexplorer",
                fontSize = 11.sp, color = Fx.muted)
            Text(COPYRIGHT, fontSize = 11.sp, color = Fx.muted, modifier = Modifier.padding(top = 4.dp))
            Text("There is no warranty, to the extent permitted by law.", fontSize = 11.sp, color = Fx.muted, modifier = Modifier.padding(top = 4.dp))
            Text("No telemetry. FileXplorer only connects to servers you configure.", fontSize = 11.sp, color = Fx.muted, modifier = Modifier.padding(top = 4.dp))
            SectionTitle("Open-source licences")
            if (licences == null) {
                Text("Loading licences…", color = Fx.muted, fontSize = 11.sp)
            } else if (licences.isEmpty()) {
                Text("Could not read the licence list.", color = Fx.warn, fontSize = 11.sp)
            } else {
                licences.forEach { licence ->
                    LicenceRow(licence) { selected = licence }
                }
            }
        }
    }
}
