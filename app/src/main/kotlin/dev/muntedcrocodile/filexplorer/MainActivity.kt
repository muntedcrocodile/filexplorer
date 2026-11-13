package dev.muntedcrocodile.filexplorer

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.ClipboardManager
import android.view.inputmethod.InputMethodManager
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.terminal.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.search.SearchScreenHandle
import dev.muntedcrocodile.filexplorer.connections.ConnectionScreenHandle
import dev.muntedcrocodile.filexplorer.archive.ArchiveScreenHandle
import dev.muntedcrocodile.filexplorer.archives.CreationSource
import dev.muntedcrocodile.filexplorer.operations.*
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.*
import android.widget.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import dev.muntedcrocodile.filexplorer.ui.*
import dev.muntedcrocodile.filexplorer.workspace.*
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId

/** Native technical port of the approved Wrap reference. Views borrow the Application model;
 * Activity destruction detaches observers and never closes jobs, stores or terminal sessions. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class MainActivity : Activity() {
    private val model get() = (application as FileXplorerApplication).screens
    private val access get() = (application as FileXplorerApplication).access
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val frames = LatestDelivery<ScreenSnapshot>({ callback -> main.post { if (!isDestroyed && !isFinishing) callback() } }, ::render)
    private lateinit var root: FrameLayout
    private lateinit var pageHost: LinearLayout
    private lateinit var message: TextView
    private lateinit var bottom: LinearLayout
    private var snapshot = ScreenSnapshot()
    private var bottomKey: Any? = null
    private var displayedPage: WorkspacePage? = null
    private var terminalPane: TerminalPane? = null
    private var paneHost: LinearLayout? = null
    private val panes = linkedMapOf<TabId, DirectoryPane>()
    private var visibleIds: List<TabId> = emptyList()
    private var jobRows: TextRows<JobSnapshot>? = null
    private var jobEmpty: TextView? = null
    private val dialogs = mutableSetOf<AlertDialog>()
    private var drawer: View? = null
    private val drawerBack = OnBackInvokedCallback { closeDrawer() }
    private var settingsKey: Any? = null
    private var deletionDialog: AlertDialog? = null
    private var accessDialog: AlertDialog? = null
    private var deletionToken: String? = null
    private var attached = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        theme.applyStyle(R.style.WrapTokens, true)
        root = FrameLayout(this).apply { id = R.id.workspace_root; setBackgroundColor(color(R.color.wrap_bg)) }
        val column = column(); pageHost = column(); column.weight(pageHost)
        message = label(size = 10f, tone = R.color.wrap_warn).apply {
            id = R.id.workspace_message; setOnClickListener { model.dismissMessage() }
            contentDescription = "Workspace status. Tap to dismiss message."
        }
        column.full(message)
        bottom = line(); bottom.setBackgroundColor(color(R.color.wrap_panel)); column.full(bottom)
        root.full(column, ViewGroup.LayoutParams.MATCH_PARENT)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        setContentView(root); root.requestApplyInsets()
        io.launch { model.state.collect(frames::offer) }
    }
    override fun onStart() { super.onStart(); if (!attached) { attached = true; model.attach() } }
    override fun onStop() { if (attached) { attached = false; model.detach() }; super.onStop() }
    override fun onDestroy() { terminalPane?.close(); terminalPane = null; closeDrawer(); frames.close(); io.cancel(); main.removeCallbacksAndMessages(null); dialogs.toList().forEach { it.dismiss() }; dialogs.clear(); super.onDestroy() }
    private fun onMain(action: () -> Unit) { main.post { if (!isDestroyed && !isFinishing) action() } }
    private fun action(value: ScreenAction) { model.dispatch(value) }
    private fun active(): WorkspaceTab? = snapshot.workspace?.let { w -> w.tabs.find { it.state.id == w.active } }
    private fun settings(tab: WorkspaceTab? = active()) = tab?.state?.viewOverrides?.resolve(snapshot.workspace?.defaults ?: ViewSettings()) ?: snapshot.workspace?.defaults ?: ViewSettings()
    private fun render(next: ScreenSnapshot) {
        snapshot = next
        message.text = when {
            next.failure != null -> "${next.failure.code}: ${next.failure.message}"
            next.starting -> "Opening private application state on IO…"
            next.busy > 0 -> "${next.busy} requested action(s) in progress · ${next.policy}"
            next.notice != null -> next.notice
            next.workspace?.unavailable != null -> "ATTENTION: ${next.workspace.unavailable?.message}"
            else -> "${next.policy} new jobs · in-process terminal custody · no command replay"
        }
        if (displayedPage != next.page) {
            terminalPane?.close(); terminalPane = null
            displayedPage = next.page; pageHost.removeAllViews(); panes.clear(); visibleIds = emptyList(); settingsKey = null; jobRows = null
            when (next.page) {
                WorkspacePage.EXPLORE -> { paneHost = lineOrColumn(); pageHost.weight(paneHost!!) }
                WorkspacePage.TERMINAL -> Unit
                WorkspacePage.JOBS -> buildJobs()
                WorkspacePage.VIEW -> Unit
            }
        }
        when (next.page) {
            WorkspacePage.EXPLORE -> renderExplorer()
            WorkspacePage.TERMINAL -> renderTerminal()
            WorkspacePage.JOBS -> {
                jobRows?.update(next.jobs)
                jobEmpty?.text = when {
                    next.jobsFailure != null -> "Job snapshots unavailable: ${next.jobsFailure.code}; no empty queue claimed"
                    !next.jobsLoaded -> "Waiting for actual durable queue snapshot…"
                    else -> "Actual durable queue is empty"
                }
            }
            WorkspacePage.VIEW -> {
                val key = listOf(next.workspace?.active, next.workspace?.defaults, active()?.state?.viewOverrides, next.workspace?.presets, next.policy)
                if (settingsKey != key) { settingsKey = key; buildSettings() }
            }
        }
        renderBottom()
        next.deletion?.let { if (deletionToken != it.token) showDelete(it) }
        if (next.deletion == null) { deletionDialog?.dismiss(); deletionDialog = null; deletionToken = null }
    }
    private fun lineOrColumn() = column().apply { orientation = if (resources.configuration.screenWidthDp >= 600) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
    private fun renderExplorer() {
        val workspace = snapshot.workspace
        val ids = workspace?.visible.orEmpty()
        val host = paneHost ?: return
        if (ids.isEmpty()) {
            if (host.tag != "empty" || snapshot.opening != host.getTag(R.id.directory_list)) {
                host.removeAllViews(); host.tag = "empty"; host.setTag(R.id.directory_list, snapshot.opening)
                val empty = column(); empty.full(label("No directory confirmed", 11f, R.color.wrap_accent))
                empty.full(openControls())
                val opening = snapshot.opening
                empty.full(label(if (opening == null) "Open an absolute local path or explicitly choose a document tree. Restored directories require Refresh. Access restrictions remain in force."
                    else "${opening.status}: ${displayIdentity(opening.location)}\n${opening.entries.size} entries observed; ${opening.failures.joinToString { it.code.name }}", 10f, R.color.wrap_muted))
                if (opening != null && opening.entries.isNotEmpty()) {
                    empty.full(label("Unconfirmed observations · details only; no selection or job authority", 10f, R.color.wrap_warn))
                    val rows = TextRows<DirectoryEntry>(this, { visible(it.rawName) }, { showDetails(it, ViewSettings()) }).apply { update(opening.entries) }
                    empty.weight(ListView(this).apply { adapter = rows })
                }
                host.addView(empty, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            return
        }
        if (visibleIds != ids || host.tag == "empty") {
            host.tag = null; host.removeAllViews(); visibleIds = ids.toList()
            panes.keys.retainAll(ids.toSet())
            ids.forEach { id ->
                val pane = panes.getOrPut(id) { DirectoryPane(id) }
                (pane.view.parent as? ViewGroup)?.removeView(pane.view)
                val wide = host.orientation == LinearLayout.HORIZONTAL
                host.addView(pane.view, LinearLayout.LayoutParams(if (wide) 0 else ViewGroup.LayoutParams.MATCH_PARENT, if (wide) ViewGroup.LayoutParams.MATCH_PARENT else 0, 1f))
            }
        }
        workspace!!.tabs.filter { it.state.id in ids }.forEach { tab -> panes[tab.state.id]?.render(tab, workspace) }
    }
    private fun openControls() = WrapFlow(this).apply {
        addView(control(getString(R.string.open_local)) { openLocal() }.apply { id = R.id.open_local })
        addView(control(getString(R.string.choose_tree)) { chooseTree() }.apply { id = R.id.choose_tree })
        addView(control(getString(R.string.access)) { showAccess() })
        addView(control(getString(R.string.refresh)) { active()?.let { action(ScreenAction.Refresh(it.state.id)) } })
    }
    private fun renderBottom() {
        val available = model.activeTerminalRoute()
        val enabled = available is Outcome.Success
        val why = (available as? Outcome.Failed)?.failure?.message ?: "Issuer-confirmed local shell"
        val key = listOf(snapshot.page, snapshot.jobs.size, snapshot.jobsLoaded, snapshot.workspace?.active, enabled, why)
        if (bottomKey == key) return
        bottomKey = key
        bottom.removeAllViews()
        fun tab(text: String, id: Int, selected: Boolean = false, click: () -> Unit) {
            bottom.addView(control(text, click).apply { this.id = id; setTextColor(color(if (selected) R.color.wrap_accent else R.color.wrap_muted)) }, LinearLayout.LayoutParams(0, dp(38), 1f))
        }
        tab(getString(R.string.tabs), R.id.bottom_tabs) { openDrawer() }
        tab(getString(R.string.explore), R.id.bottom_explore, snapshot.page == WorkspacePage.EXPLORE) { model.page(WorkspacePage.EXPLORE) }
        tab(getString(R.string.terminal), R.id.bottom_terminal, snapshot.page == WorkspacePage.TERMINAL) { model.showActiveTerminal() }
        bottom.findViewById<Button>(R.id.bottom_terminal).apply { isEnabled = enabled; contentDescription = if (enabled) "Terminal for the confirmed active location" else "Terminal unavailable: $why"; tooltipText = contentDescription }
        tab("${getString(R.string.jobs)} ${if (snapshot.jobsLoaded) snapshot.jobs.size.toString() else "?"}", R.id.bottom_jobs, snapshot.page == WorkspacePage.JOBS) { model.page(WorkspacePage.JOBS) }
        tab(getString(R.string.view_settings), R.id.bottom_view, snapshot.page == WorkspacePage.VIEW) { model.page(WorkspacePage.VIEW) }
    }
    private fun bindingText(binding: ShellBinding): String = when(binding) {
        is ShellBinding.Local -> displayIdentity(binding.directory)
        is ShellBinding.Ssh -> displayIdentity(binding.directory)
    }
    private fun terminalDescription(tab: WorkspaceTab): String = when(val terminal=tab.state.terminal) {
        is TerminalAvailability.Available -> "Terminal attached · last confirmed cwd"
        is TerminalAvailability.Unavailable -> "Terminal unavailable: ${terminal.explanation}"
    }
    private fun heldText(source: HeldTerminalSource) = "Original tab ${source.tab.value}\nSession ${source.session.value}\nSource ${bindingText(source.binding)}\nLast owner ${source.owner}\nLast native position ${source.observedAt}\nPending ${source.pending?.value ?: "none reported"}\n${source.reason}\nNo ACTIVE rejoin, process replacement or termination is implied."
    private fun renderTerminal() {
        val selection=snapshot.terminalSelection
        if(selection==null) { terminalPane?.close();terminalPane=null;pageHost.removeAllViews();pageHost.full(label("No original terminal source selected",11f,R.color.wrap_warn));return }
        val current=terminalPane
        if(current?.selection!=selection) {
            current?.close();pageHost.removeAllViews();terminalPane=TerminalPane(selection).also { pageHost.weight(it.view) }
        }
        terminalPane?.render()
    }
    private inner class TerminalPane(val selection: TerminalSelection) {
        val view=column()
        private val address=label(size=11f,tone=R.color.wrap_accent).apply { setTextIsSelectable(true);movementMethod=LinkMovementMethod.getInstance() }
        private val status=label(size=10f,tone=R.color.wrap_muted).apply { id=R.id.terminal_status }
        private val surface=FileXplorerTerminalView(this@MainActivity).apply { id=R.id.terminal_surface }
        private val keys=column().apply { id=R.id.terminal_extra_keys;setBackgroundColor(color(R.color.wrap_panel));setPadding(dp(4),dp(3),dp(4),dp(3)) }
        private val buttons=mutableListOf<Pair<ExtraKey,Button>>()
        private var engine:TerminalEngine?=null
        private var screen:AutoCloseable?=null
        private var route:TerminalRoute?=null
        private var addressBinding:ShellBinding?=null
        private var addressGeneration=0
        init {
            view.full(address)
            val tools=line().apply {setBackgroundColor(color(R.color.wrap_panel))}
            tools.addView(control("Explore"){model.page(WorkspacePage.EXPLORE)})
            tools.addView(control("Paste"){
                if(validate()==null)return@control
                val clip=getSystemService(ClipboardManager::class.java).primaryClip
                val text=clip?.takeIf { it.itemCount>0 }?.getItemAt(0)?.text
                if(text==null)model.notice("Clipboard has no plain text; no provider content is read")
                else if(text.length>4096)model.report(Failure(FailureCode.INVALID_INPUT,"Paste exceeds bounded terminal action; not sent"))
                else {surface.requestFocus();surface.paste(text.toString())}
            }.apply {isFocusable=false})
            tools.addView(control("Custody"){route?.let { information("Original terminal custody", "Session ${it.session.value}\nSource ${bindingText(it.binding)}\nLast owner ${it.owner}\nLast position ${it.observedAt}\n${it.custody}\n${engine?.state}\nNo reusable SAFE or automatic recovery.") }})
            view.full(tools);view.full(status);view.weight(surface)
            view.full(label("Tap terminal to type · direct PTY input · no automatic replay",9f,R.color.wrap_muted))
            for((rowIndex,row) in terminalExtraKeyRows.withIndex()) {
                val line=line()
                for(key in row) {
                    val button=control(keyLabel(key)) {
                        if(validate()!=null) {
                            surface.extraKey(key)
                            getSystemService(InputMethodManager::class.java).showSoftInput(surface,InputMethodManager.SHOW_IMPLICIT)
                        }
                    }.apply {isFocusable=false;isFocusableInTouchMode=false;setBackgroundResource(R.drawable.terminal_extra_key);setPadding(0,0,0,0);contentDescription="Terminal ${keyLabel(key)}"}
                    buttons+=key to button;line.addView(button,LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.MATCH_PARENT,1f).apply {leftMargin=dp(1);rightMargin=dp(1)})
                }
                keys.addView(line,LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,dp(32)).apply {if(rowIndex>0)topMargin=dp(2)})
            }
            view.full(keys)
        }
        private fun validate():TerminalEngine? = when(val actual=model.terminalEngine(selection)) {
            is Outcome.Failed -> {model.report(actual.failure);null}
            is Outcome.Success -> if(actual.value.first.session==route?.session && actual.value.second===engine)engine else null
        }
        fun render() {
            when(val actual=model.terminalEngine(selection)) {
                is Outcome.Failed -> {
                    screen?.close();screen=null;surface.unbind();engine=null;route=null
                    address.text="Terminal unavailable for this selection";status.text=actual.failure.message
                    buttons.forEach {it.second.isEnabled=false}
                }
                is Outcome.Success -> {
                    route=actual.value.first
                    if(engine!==actual.value.second) {
                        screen?.close();engine=actual.value.second;surface.bind(actual.value.second)
                        screen=actual.value.second.observeScreen { updateStatus() }
                    }
                    val r=actual.value.first
                    if(addressBinding!=r.binding) {
                        addressBinding=r.binding
                        address.text=(if(r.held)"HELD SOURCE · last known binding · " else "")+bindingText(r.binding)
                        address.contentDescription=address.text
                        val generation=++addressGeneration
                        if(!r.held) {
                            val location=when(val binding=r.binding){is ShellBinding.Local->binding.directory;is ShellBinding.Ssh->binding.directory}
                            io.launch {
                                val parents=try{model.ancestors(location)}catch(e:CancellationException){throw e}catch(_:Exception){emptyList()}
                                onMain{if(generation==addressGeneration && route?.selection==r.selection && route?.binding==r.binding) {
                                    bindAddress(address,location,parents){target->if(validate()!=null)action(ScreenAction.Navigate(r.originalTab,target))}
                                }}
                            }
                        }
                    }
                    updateStatus()
                }
            }
        }
        private fun updateStatus() {
            val value=engine?:return;val r=route?:return
            val tab=snapshot.workspace?.tabs?.firstOrNull {it.state.id==r.originalTab}
            status.text="${if(r.held)"Explicit held view; NOT explorer interpreter" else "Packaged zsh · original session"}\n${r.session.value} · ${terminalState(value.state)}\n"+
                (if(r.held)"Last owner ${r.owner}; native ${r.observedAt}; ${r.custody}" else "Confirmed listing ${tab?.listing?.status}; pending ${tab?.state?.navigation?.pending?.target?.let(::displayIdentity) ?: "none"}; ${tab?.state?.navigation?.lastFailure?.message ?: ""}")+
                (value.lastFailure?.let {"\n${it.code}: ${it.message}"} ?: "")
            for((key,button)in buttons) {
                val latched=key==ExtraKey.ControlLatch&&value.modifiers.control || key==ExtraKey.AltLatch&&value.modifiers.alt
                button.isEnabled=true;button.isSelected=latched
                button.setTextColor(color(if(latched)R.color.wrap_focus else R.color.wrap_fg))
                button.contentDescription="Terminal ${keyLabel(key)}"+(if(latched)" latched for next key" else "")
            }
        }
        fun close(){++addressGeneration;screen?.close();screen=null;surface.unbind();engine=null}
    }
    private fun terminalState(state:ShellSessionState):String=when(state) {
        ShellSessionState.Absent->"No attached process observation"
        ShellSessionState.Starting->"Starting"
        is ShellSessionState.Failed->"Source failed: ${state.failure.code}"
        is ShellSessionState.Live->"Original PTY source retained; no idle reservation"
        is ShellSessionState.Disconnected->"Disconnected control; original raw source retained"
        is ShellSessionState.Exited->"Parent exit observed; escaped work not certified absent"
    }
    private fun keyLabel(key:ExtraKey):String=when(key) {
        ExtraKey.ControlLatch->"CTRL";ExtraKey.AltLatch->"ALT";is ExtraKey.Text->key.text
        is ExtraKey.Key->when(key.key){TerminalKey.ESCAPE->"ESC";TerminalKey.HOME->"HOME";TerminalKey.UP->"↑";TerminalKey.END->"END";TerminalKey.PAGE_UP->"PGUP";TerminalKey.TAB->"TAB";TerminalKey.LEFT->"←";TerminalKey.DOWN->"↓";TerminalKey.RIGHT->"→";TerminalKey.PAGE_DOWN->"PGDN";else->key.key.name}
    }
    private inner class DirectoryPane(private val id: TabId) {
        val view = column()
        private var tab: WorkspaceTab? = null
        private val path = label(size = 11f, tone = R.color.wrap_accent).apply { this.id = R.id.exact_path; setTextIsSelectable(true); movementMethod = LinkMovementMethod.getInstance() }
        private val tools = WrapFlow(this@MainActivity)
        private val headers = WrapFlow(this@MainActivity)
        private val status = label(size = 10f, tone = R.color.wrap_muted)
        private val selection = WrapFlow(this@MainActivity)
        private val adapter = DirectoryRows(this@MainActivity, ::activate, { row, value -> action(ScreenAction.Select(id, row, value)) }, { entry -> showDetails(entry, settings(tab)) })
        private var pathGeneration = 0
        private var observedParents: List<Ancestor> = emptyList()
        private var headerKey: Any? = null
        private var toolKey: Any? = null
        private var selectionKey: Any? = null
        init {
            view.setBackgroundColor(color(R.color.wrap_bg)); view.full(path)
            view.full(tools); view.full(status); view.full(headers)
            view.weight(ListView(this@MainActivity).apply { this.id = R.id.directory_list; adapter = this@DirectoryPane.adapter; dividerHeight = dp(1); setBackgroundColor(color(R.color.wrap_bg)) })
            view.full(selection)
        }
        private fun activate(row: ListingRow) {
            val origin = tab ?: return
            when (row) {
                is ListingRow.Parent -> action(ScreenAction.Parent(id))
                is ListingRow.Item -> if (row.entry.metadata.type.valueOrNull() == EntryType.DIRECTORY) action(ScreenAction.Navigate(id, row.entry.location)) else fileActions(row.entry, settings(origin), origin)
            }
        }
        fun render(next: WorkspaceTab, workspace: WorkspaceSnapshot) {
            val previous = tab; tab = next
            val current = next.state.navigation.current; val effective = next.state.viewOverrides.resolve(workspace.defaults)
            if (previous?.state?.navigation?.current != current) {
                path.text = displayIdentity(current); path.contentDescription = "Exact location: ${displayIdentity(current)}"
                val generation = ++pathGeneration
                io.launch {
                    val parents = try { model.ancestors(current) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                    onMain { if (generation == pathGeneration) { observedParents = parents; bindAddress(path, current, parents) } }
                }
            }
            val newToolKey = listOf(workspace.active == id, current, next.listing.parent, next.listing.directoryIdentity, workspace.visible, next.state.shell, next.state.terminal, next.heldTerminal, next.state.navigation.pending, snapshot.starting)
            if (toolKey != newToolKey) {
                toolKey = newToolKey; tools.removeAllViews()
                tools.addView(control(if (workspace.active == id) "● ACTIVE" else "Activate") { action(ScreenAction.Show(id, workspace.visible)) })
                tools.addView(control("..") { action(ScreenAction.Parent(id)) }.apply {
                    this.id = R.id.parent_control
                    isEnabled = next.listing.parent is ParentNavigation.Available
                    contentDescription = "Parent: ${next.listing.parent}"
                })
                tools.addView(control("↶") { tab?.let(::chooseHistory) }.apply { contentDescription = "History" })
                tools.addView(control("⟳") { action(ScreenAction.Refresh(id)) }.apply { contentDescription = "Refresh directory" })
                tools.addView(control("Stop") { action(ScreenAction.CancelScan(id)) })
                tools.addView(control("⌕") { prepareSearch(current, next.listing.directoryIdentity) }.apply {
                    contentDescription = "Prepare recursive search from this shown directory"
                    isEnabled = next.state.navigation.pending == null && !snapshot.starting
                })
                tools.addView(control("☆") {
                    val chosen = tab?.state?.navigation?.current ?: return@control
                    prompt("Bookmark exact location", "Name") { action(ScreenAction.BookmarkCurrent(chosen, it)) }
                }.apply { contentDescription = "Bookmark current location" })
                tools.addView(control("+") { tab?.let(::newObject) }.apply { contentDescription = "Create empty file or directory" })
                tools.addView(control("Ancestors") {
                    val parents = observedParents.toList()
                    if (parents.isEmpty()) model.notice("No accessible backend parent observed; use ../ for current boundary status")
                    else choose("Backend ancestors (bounded to 64)", parents.map { displayIdentity(it.location) }) { action(ScreenAction.Navigate(id, parents[it].location)) }
                })
                if (current is Location.Local) tools.addView(control("Enable local terminal") {
                    action(ScreenAction.EnableTerminal(id, TerminalSize(80,24,0,0)))
                }.apply {
                    this.id = R.id.enable_terminal
                    isEnabled = workspace.active == this@DirectoryPane.id && !snapshot.starting && next.state.navigation.pending == null &&
                        (next.state.shell == ShellSessionState.Absent || next.state.shell == ShellSessionState.Starting)
                    contentDescription = "Explicitly enable or resume the actual local shell for this confirmed location"
                })
                tools.addView(control("Identity") { information("Location identity", "${displayIdentity(current)}\n\n${terminalDescription(next)}\n${next.listing.parent}\nRemote routes require explicit saved-profile Connect in the drawer. Archive staging/publication is explicit in its retained screen; synchronized SSH mapping remains a separate integration.") })
            }
            val attempt = next.navigationAttempt
            status.text = "${next.listing.status} · ${next.listing.entries.size} observed · blocks ${metadata(next.listing.totals) { "${it.count} × ${it.unitBytes} B" }}" +
                (if (next.listing.status == ListingStatus.UNLOADED) "\nRestored context; Refresh explicitly before browsing or choosing an output." else "") +
                (if (attempt != null) "\nNavigation ${attempt.status}: ${displayIdentity(attempt.location)} · ${attempt.entries.size} unconfirmed observations" else "") +
                (next.listing.failures + attempt?.failures.orEmpty() + listOfNotNull(next.listing.parentFailure)).joinToString("", "") { "\n${it.code}: ${it.message}" }
            val key = listOf(effective.fields, effective.sort)
            if (headerKey != key) {
                headerKey = key; headers.removeAllViews(); headers.setBackgroundColor(color(R.color.wrap_panel2))
                (listOf(ListingField.NAME) + effective.fields.filter { it != ListingField.NAME }).forEach { field ->
                    headers.addView(control(field.name.lowercase() + if (effective.sort.field == field) if (effective.sort.direction == SortDirection.ASCENDING) " ↑" else " ↓" else "") {
                        val actual = tab ?: return@control; val old = settings(actual)
                        val direction = if (old.sort.field == field && old.sort.direction == SortDirection.ASCENDING) SortDirection.DESCENDING else SortDirection.ASCENDING
                        action(ScreenAction.Sort(id, SortOrder(field, direction)))
                    })
                }
            }
            adapter.update(snapshot.rows[id].orEmpty(), next, effective)
            val newSelectionKey = next.selected
            if (selectionKey != newSelectionKey) {
                selectionKey = newSelectionKey; selection.removeAllViews()
                if (next.selected.isNotEmpty()) {
                    selection.setBackgroundColor(color(R.color.wrap_panel2))
                    selection.addView(label("${next.selected.size} selected"))
                    selection.addView(control("Clear") { action(ScreenAction.Clear(id)) })
                    selection.addView(control("Copy") { tab?.let { transfer(it, false) } })
                    selection.addView(control("Move") { tab?.let { transfer(it, true) } })
                    selection.addView(control("Delete") { tab?.let(::deletionOptions) })
                    selection.addView(control("More") { tab?.let(::selectionMenu) })
                }
            }
        }
    }
    private fun bindAddress(view: TextView, location: Location, parents: List<Ancestor>, navigate: ((Location)->Unit)? = null) {
        val raw = identity(location); val text = SpannableString(displayIdentity(location))
        if (location is Location.Local) {
            var start = 0
            parents.mapNotNull { it.location as? Location.Local }.reversed().forEach { parent ->
                val prefix = parent.navigationPath.value
                if ((prefix == "/" || raw.startsWith(prefix.trimEnd('/') + "/")) && raw.startsWith(prefix)) {
                    val end = visible(prefix).length
                    if (end > start) { text.setSpan(object : ClickableSpan() { override fun onClick(widget: View) { if(navigate!=null)navigate(parent)else activeFor(view)?.let { action(ScreenAction.Navigate(it, parent)) } } }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE); start = end }
                }
            }
        }
        view.text = text
        view.setOnLongClickListener { if (parents.isNotEmpty()) choose("Observed ancestors (backend handles)", parents.map { displayIdentity(it.location) }) { index -> if(navigate!=null)navigate(parents[index].location)else activeFor(view)?.let { action(ScreenAction.Navigate(it, parents[index].location)) } }; true }
        // Opaque document IDs have no lexical ancestors. Their actual parent is the ../ row;
        // the observed-ancestor chooser never splits a URI into invented IO handles.
    }
    private fun activeFor(view: TextView): TabId? = panes.entries.firstOrNull { (_, pane) -> view.parent === pane.view }?.key
    private fun openLocal() {
        closeDrawer()
        prompt(getString(R.string.open_local), "Absolute path", "/") { path ->
            try { action(ScreenAction.Open(Location.Local(AbsolutePath(path)))) }
            catch (_: IllegalArgumentException) { model.report(Failure(FailureCode.INVALID_INPUT, "Enter an absolute path without NUL; spelling is preserved")) }
        }
    }
    private fun chooseTree() { closeDrawer(); accessDialog?.dismiss(); try { startActivityForResult(access.treePickerIntent(), TREE_REQUEST) } catch (_: Exception) { model.report(Failure(FailureCode.UNSUPPORTED, "Document tree picker unavailable")) } }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == TREE_REQUEST && resultCode == RESULT_OK) {
            val exact = data?.data?.toString(); val flags = data?.flags ?: 0
            if (exact == null) { model.report(Failure(FailureCode.INVALID_INPUT, "Picker returned no URI")); return }
            io.launch { when (val result = access.acceptPickerResult(exact, flags)) {
                is Outcome.Success -> action(ScreenAction.Open(result.value))
                is Outcome.Failed -> model.report(result.failure)
            } }
        }
        if (requestCode == SETTINGS_REQUEST) {
            model.notice("All-files settings returned; visibility remains platform-restricted.")
            showAccess()
        }
    }
    private fun showAccess() { closeDrawer(); accessDialog?.dismiss(); io.launch {
        try {
            val declared = access.allFilesPermissionDeclared(); val signal = access.allFilesSignal(); val grants = access.persistedGrants()
            onMain {
                val content = column()
                content.full(label("All-files declared: $declared\nOS all-files signal: $signal\nStorage Scopes, protected paths and provider restrictions still apply; this is not an exhaustive-visibility claim.", 11f))
                content.full(control("Open all-files settings") { try { startActivityForResult(access.allFilesSettingsIntent(), SETTINGS_REQUEST) } catch (_: Exception) { model.report(Failure(FailureCode.UNSUPPORTED, "All-files settings unavailable")) } })
                content.full(control(getString(R.string.choose_tree)) { chooseTree() })
                content.full(control("Open shared storage (actual OS path)") { accessDialog?.dismiss(); action(ScreenAction.Open(Location.Local(AbsolutePath(Environment.getExternalStorageDirectory().absolutePath)))) })
                content.full(label("Persisted grants (${grants.size}) · no grant is obtained automatically"))
                val list = ListView(this@MainActivity)
                list.adapter = TextRows<dev.muntedcrocodile.filexplorer.storage.StorageAccess.PersistedGrant>(this@MainActivity,
                    { "${visible(it.exactUri)}\nread=${it.read} write=${it.write}" }, { grant ->
                        choose("Exact persisted grant", listOf("Open grant", "Revoke grant")) { option ->
                            if (option == 0) {
                                try {
                                    val uri = Uri.parse(grant.exactUri)
                                    val document = if (DocumentsContract.isTreeUri(uri)) DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)) else uri
                                    accessDialog?.dismiss(); action(ScreenAction.Open(Location.Document(document.toString(), grant.exactUri)))
                                } catch (_: Exception) { model.report(Failure(FailureCode.INVALID_INPUT, "Persisted URI cannot identify a document root")) }
                            } else confirm("Revoke this exact grant?", visible(grant.exactUri)) {
                                io.launch { when (val revoked = access.revokeGrant(grant.exactUri)) {
                                    is Outcome.Success -> { model.notice("Grant revoked; cached listings may be stale. Refresh explicitly."); onMain { showAccess() } }
                                    is Outcome.Failed -> model.report(revoked.failure)
                                } }
                            }
                        }
                    }).apply { update(grants) }
                content.full(list, dp(240))
                accessDialog = AlertDialog.Builder(this@MainActivity).setTitle("Storage access").setView(content).setNegativeButton("Close", null).create().let(::showDialog)
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { model.report(Failure(FailureCode.IO, "Platform access status unavailable")) }
    } }
    private data class DrawerItem(val tab: WorkspaceTab? = null, val bookmark: Bookmark? = null, val held: HeldTerminalSource? = null)
    private fun openDrawer() {
        closeDrawer()
        val overlay = FrameLayout(this).apply { setBackgroundColor(0x88000000.toInt()); setOnClickListener { closeDrawer() } }
        val content = column().apply { setBackgroundColor(color(R.color.wrap_panel)); isClickable = true }
        content.full(label("Tabs · hold a row for split / close / remove", 11f, R.color.wrap_accent)); content.full(openControls())
        content.full(control("Editors / recovery drafts…") { closeDrawer(); editorDocuments() })
        content.full(control("Owned searches…") { closeDrawer(); ownedSearches() })
        content.full(control("Connections / retained routes…") { closeDrawer(); connectionScreens() })
        content.full(control("Archives / retained outputs…") { closeDrawer(); archiveScreens() })
        content.full(control("Prepared operation reviews…") { closeDrawer(); operationReviews() })
        val w = snapshot.workspace
        val items = w?.tabs.orEmpty().map { DrawerItem(tab = it) } + w?.bookmarks.orEmpty().map { DrawerItem(bookmark = it) } + model.heldTerminals().map { DrawerItem(held = it) }
        val adapter = TextRows<DrawerItem>(this, { item -> item.tab?.let { "${if (it.state.id == w?.active) "● " else ""}${displayIdentity(it.state.navigation.current)}\n${it.listing.status} · ${terminalDescription(it)}" }
            ?: item.held?.let { "HELD SOURCE · ${it.session.value}\n${bindingText(it.binding)}\n${it.reason}" }
            ?: "☆ ${visible(item.bookmark!!.name)}\n${displayIdentity(item.bookmark.location)}" }, { item ->
            closeDrawer()
            item.tab?.let { tab -> action(ScreenAction.Show(tab.state.id, listOf(tab.state.id))); model.page(WorkspacePage.EXPLORE) }
                ?: item.held?.let { model.showHeldTerminal(it.tab, it.session) }
                ?: item.bookmark?.let { bookmark -> active()?.let { action(ScreenAction.Navigate(it.state.id, bookmark.location)) } ?: action(ScreenAction.Open(bookmark.location)) }
        }).apply { update(items) }
        content.weight(ListView(this).apply {
            this.adapter = adapter
            setOnItemLongClickListener { _, _, position, _ ->
                val item = adapter.getItem(position)
                if (item.tab != null) choose("Tab", listOf("Show beside active tab", "Close tab")) {
                    closeDrawer(); if (it == 1) action(ScreenAction.Close(item.tab.state.id))
                    else { val current = active()?.state?.id ?: item.tab.state.id; action(ScreenAction.Show(current, listOf(current, item.tab.state.id).distinct())) }
                } else if (item.held != null) information("Retained source custody", heldText(item.held))
                else confirm("Remove bookmark?", visible(item.bookmark!!.name)) { action(ScreenAction.RemoveBookmark(item.bookmark.id)); closeDrawer() }
                true
            }
        })
        overlay.addView(content, FrameLayout.LayoutParams(minOf(dp(320), resources.displayMetrics.widthPixels - dp(28)), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START))
        root.full(overlay, ViewGroup.LayoutParams.MATCH_PARENT); drawer = overlay
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, drawerBack)
    }
    private fun closeDrawer() { drawer?.let { root.removeView(it); onBackInvokedDispatcher.unregisterOnBackInvokedCallback(drawerBack) }; drawer = null }
    private fun chooseHistory(tab: WorkspaceTab) {
        val history = tab.state.navigation.history.toList()
        choose("Exact history", history.map { displayIdentity(it) }) { action(ScreenAction.History(tab.state.id, it)) }
    }
    private fun sources(tab: WorkspaceTab) = tab.selected.map { it.source }
    private fun operationRuntime(action: (ApplicationRuntime) -> Unit) {
        io.launch {
            when (val result = (application as FileXplorerApplication).runtime.currentRuntime()) {
                is Outcome.Failed -> model.report(result.failure)
                is Outcome.Success -> onMain { action(result.value) }
            }
        }
    }
    private fun operationReviews() = operationRuntime { runtime -> io.launch {
        try {
            val reviews = runtime.withServices { operations?.pendingReviews().orEmpty() }
            onMain {
                if (reviews.isEmpty()) information("Prepared reviews", "No unconsumed review in this original runtime. Admissions and unknown outcomes remain separately inspectable under Jobs custody.")
                else choose("Prepared one-use reviews", reviews.map { "${operationName(it.request)} · ${it.semantics} · ${visible(it.token)}" }) { showOperationReview(runtime, reviews[it]) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { model.report(Failure(FailureCode.DISCONNECTED, "Original review runtime is closed; no reopen or replay")) }
    } }
    private fun observedRows(tab: WorkspaceTab): List<DirectoryEntry>? {
        val selected = sources(tab)
        if (tab.listing.status != ListingStatus.COMPLETE || tab.state.navigation.pending != null || selected.isEmpty() || selected.size > 128) {
            model.report(Failure(FailureCode.UNSUPPORTED, "Choose 1–128 regular-file observations from a complete listing")); return null
        }
        val rows = selected.map { source -> tab.listing.entries.singleOrNull { it.location == source.location && it.evidence == source.expected } }
        if (rows.any { it == null || it.metadata.type.valueOrNull() != EntryType.REGULAR_FILE }) {
            model.report(Failure(FailureCode.CHANGED, "Original regular-file observations are unavailable; no replacement or recursive scope adopted")); return null
        }
        return rows.filterNotNull().toList()
    }
    private fun observeOperationParent(runtime: ApplicationRuntime, tab: WorkspaceTab, offer: (DirectoryEntry) -> OperationOffer) =
        observeChosenParent(runtime, tab) { observedOffer(runtime, offer(it)) }
    private fun observeChosenParent(runtime: ApplicationRuntime, tab: WorkspaceTab, accept: (DirectoryEntry) -> Unit) {
        val chosen = tab.state.navigation.current; val identity = tab.listing.directoryIdentity
        if (tab.listing.status != ListingStatus.COMPLETE || tab.state.navigation.pending != null) {
            model.report(Failure(FailureCode.UNSUPPORTED, "Choose a complete destination listing first")); return
        }
        io.launch {
            try {
                val result = runtime.withServices {
                    when (val inspected = files.inspect(chosen)) {
                        is Outcome.Failed -> inspected
                        is Outcome.Success -> {
                            val row = inspected.value
                            if (row.location != chosen || row.metadata.type != Metadata.Reported(EntryType.DIRECTORY) ||
                                (identity != null && (identity.location != chosen || row.evidence.objectToken != identity.objectToken)))
                                Outcome.Failed(Failure(FailureCode.CHANGED, "Chosen parent changed; original available identity is still required"))
                            else Outcome.Success(row)
                        }
                    }
                }
                when (result) {
                    is Outcome.Failed -> model.report(result.failure)
                    is Outcome.Success -> onMain { accept(result.value) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { model.report(Failure(FailureCode.DISCONNECTED, "Original operation runtime is closed")) }
        }
    }
    private fun observedSelection(tab: WorkspaceTab) {
        val rows = observedRows(tab) ?: return
        choose("Explicit observed-path file operation", listOf("Copy to a chosen tab…", "Rename one file…", "Permanently delete chosen files…")) { option ->
            when (option) {
                0 -> {
                    val choices = snapshot.workspace?.tabs.orEmpty().filter { it.state.id != tab.state.id && it.listing.status == ListingStatus.COMPLETE && it.state.navigation.pending == null }.toList()
                    if (choices.isEmpty()) { model.report(Failure(FailureCode.UNSUPPORTED, "Open a complete destination tab first")); return@choose }
                    choose("Exact observed output directory", choices.map { displayIdentity(it.state.navigation.current) }) { index ->
                        operationRuntime { runtime -> observeOperationParent(runtime, choices[index]) { parent ->
                            OperationOffer.Copy(rows, parent, options = TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))
                        } }
                    }
                }
                1 -> {
                    if (rows.size != 1) { model.report(Failure(FailureCode.INVALID_INPUT, "Choose exactly one file")); return@choose }
                    prompt("Observed rename", "New raw single name") { name -> operationRuntime { runtime ->
                        observeOperationParent(runtime, tab) { parent -> OperationOffer.Rename(rows.single(), parent, name) }
                    } }
                }
                2 -> operationRuntime { observedOffer(it, OperationOffer.Delete(rows, Instant.EPOCH)) }
            }
        }
    }
    private fun interpretationChoices(location: Location): List<ObservedPathInterpretation> = listOf(ObservedPathInterpretation.REPORTED_REGULAR_FILE) +
        when ((location as? Location.Remote)?.endpoint?.protocol) {
            RemoteProtocol.SFTP -> listOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
            RemoteProtocol.SMB3 -> listOf(ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
            RemoteProtocol.HTTPS_WEBDAV -> listOf(ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
            null -> emptyList()
        }
    private fun observedOffer(runtime: ApplicationRuntime, offer: OperationOffer) {
        val rows = when (offer) { is OperationOffer.Copy -> offer.sources; is OperationOffer.Rename -> listOf(offer.source); is OperationOffer.Delete -> offer.sources; is OperationOffer.Create -> emptyList() }
        val parent = when (offer) { is OperationOffer.Copy -> offer.destination; is OperationOffer.Rename -> offer.parent; is OperationOffer.Create -> offer.parent; is OperationOffer.Delete -> null }
        val content = column()
        content.full(label("Explicit observed-path choice · ${operationNameForOffer(offer)}\nA replacement at the same address may be affected despite rechecks. Reads are not snapshots; output/partial bytes can be visible and writes non-atomic. Durability is NOT_CONFIRMED. Every original available fact remains required. No Move, recursive effects or policy upgrade."))
        val kinds = rows.map { row ->
            content.full(label("${displayIdentity(row.location)}\nOriginal type: ${row.metadata.type}"))
            val choices = interpretationChoices(row.location)
            val field = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, choices.map { it.name }) }
            content.full(field); Triple(row.location, choices, field)
        }
        val outputChoices = parent?.let { interpretationChoices(it.location) }
        val output = outputChoices?.let { choices ->
            content.full(label("Chosen output parent ${displayIdentity(parent.location)}"))
            Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, choices.map { it.name }); content.full(this) }
        }
        content.full(label("SFTP_PATH_RESOLUTION explicitly accepts raced symlink components: even nontruncating OPEN may touch/block on a raced nonregular object before FSTAT. Positive regular handle and all original facts gate bytes/truncation; abort does not certify remote termination. SMB/DAV choices preserve synthetic provenance and require actual backend eligibility. Unsupported ports refuse. Copy requests SHA256 read-back and does not preserve mode/mtime."))
        val bytes = EditText(this).apply { hint = "Total source / prehash / read-back bytes"; setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_NUMBER; filters = arrayOf(android.text.InputFilter.LengthFilter(19)); setText("268435456") }
        val entries = EditText(this).apply { hint = "Directory scan entries, 1–100000"; setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_NUMBER; filters = arrayOf(android.text.InputFilter.LengthFilter(6)); setText("10000") }
        content.full(label("Explicit application byte and name-scan bounds; not wire/RPC/provider cost limits")); content.full(bytes); content.full(entries)
        val accepted = CheckBox(this).apply { text = if (offer is OperationOffer.Delete) "I accept these risks and permanently deleting these exact chosen file observations" else "I accept these explicit observed-path risks and bounds" }; content.full(accepted)
        val parentRisk = if ((parent?.location as? Location.Remote)?.endpoint?.protocol == RemoteProtocol.HTTPS_WEBDAV &&
            (offer is OperationOffer.Create && offer.kind == CreationKind.EMPTY_FILE || offer is OperationOffer.Copy && rows.size == 1))
            CheckBox(this).apply {
                text = "For this single DAV file only, I separately accept parent substitution risk if the acknowledged create changes its reported creation time. Keep original/post facts and verify final bytes; no recursion or source deletion."
                content.full(this)
            } else null
        val dialog = AlertDialog.Builder(this).setTitle("Choose observed semantics").setView(ScrollView(this).apply { addView(content) }).setNegativeButton("Cancel", null)
            .setPositiveButton("Prepare one-use review") { _, _ ->
                val cap = bytes.text.toString().toLongOrNull(); val scan = entries.text.toString().toIntOrNull()
                if (!accepted.isChecked || cap == null || cap < 0 || scan == null || scan !in 1..100000) { model.report(Failure(FailureCode.INVALID_INPUT, "Explicit valid bounds and consent are required")); return@setPositiveButton }
                val at = Instant.now(); val chosen = if (offer is OperationOffer.Delete) offer.copy(confirmedAt = at) else offer
                val assurance = OperationAssurance.ObservedPath(at, ObservedPathLimits(maxOf(1, rows.size), cap, scan),
                    kinds.associate { (location, options, field) -> location to options[field.selectedItemPosition] },
                    outputChoices?.get(output!!.selectedItemPosition) ?: ObservedPathInterpretation.REPORTED_REGULAR_FILE,
                    if (parentRisk?.isChecked == true) ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK else ObservedParentPolicy.ORIGINAL_FACTS)
                io.launch {
                    try {
                        val result = runtime.withServices {
                            val actual = operations ?: return@withServices Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Operation model unavailable"))
                            when (val available = actual.availability()) { is Outcome.Failed -> available; is Outcome.Success -> actual.prepare(chosen, assurance) }
                        }
                        when (result) { is Outcome.Failed -> model.report(result.failure); is Outcome.Success -> onMain { showOperationReview(runtime, result.value) } }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { model.report(Failure(FailureCode.DISCONNECTED, "Original runtime closed; inspect retained reviews/admissions, no automatic retry")) }
                }
            }.create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false; accepted.setOnCheckedChangeListener { _, checked -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked } }
        showDialog(dialog)
    }
    private fun operationNameForOffer(offer: OperationOffer) = when (offer) { is OperationOffer.Copy -> "Copy"; is OperationOffer.Create -> "Create file"; is OperationOffer.Rename -> "Rename"; is OperationOffer.Delete -> "Permanent deletion" }
    private fun showOperationReview(runtime: ApplicationRuntime, review: OperationReview) {
        val consent = review.request.observedPathConsent()
        val content = column(); content.full(label("${operationName(review.request)} · ${review.semantics}\nActual new-job policy ${review.newJobPolicy}\n${review.disclosures.joinToString("\n\n")}\nOriginal caps: ${consent?.limits}\nOutput interpretation: ${consent?.outputInterpretation}"))
        val rows = review.originalSources + listOfNotNull(review.chosenParent)
        content.full(ListView(this).apply { adapter = TextRows<DirectoryEntry>(this@MainActivity, { row ->
            "${consent?.sources?.firstOrNull { it.location == row.location }?.interpretation ?: "OUTPUT PARENT"}\n${details(row, settings())}"
        }, {}).apply { update(rows) } }, dp(280))
        AlertDialog.Builder(this).setTitle("Queue this exact review once?").setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("Keep review", null).setNeutralButton("Discard review") { _, _ -> io.launch {
                try { runtime.withServices { operations?.discardReview(review) } } catch (e: CancellationException) { throw e } catch (_: Exception) { model.report(Failure(FailureCode.DISCONNECTED, "Original review owner closed")) }
            } }.setPositiveButton("Queue once") { _, _ -> io.launch {
                try {
                    val result = runtime.withServices { operations?.submit(review) ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Operation model unavailable")) }
                    when (result) {
                        is Outcome.Failed -> model.report(result.failure)
                        is Outcome.Success -> { model.notice("Actual admitted job ${result.value.value}; inspect actual items/receipts in Jobs"); model.refreshJobs(); model.page(WorkspacePage.JOBS) }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { model.report(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Submission delivery unavailable; inspect original admission custody, never replay")) }
            } }.create().let(::showDialog)
    }
    private fun boundParent(tab: WorkspaceTab): DirectoryIdentity? {
        val identity = tab.listing.directoryIdentity
        if (tab.listing.status != ListingStatus.COMPLETE || tab.state.navigation.pending != null || identity?.location != tab.state.navigation.current) {
            model.report(Failure(FailureCode.UNSUPPORTED, "Refresh and confirm the chosen directory before creating/renaming/output")); return null
        }
        return identity
    }
    private fun newObject(tab: WorkspaceTab) {
        choose("Create in ${displayIdentity(tab.state.navigation.current)}", listOf("Empty file", "Directory", "Symbolic link…", "Explicit observed-path empty file…")) { kind ->
            if (kind == 3) {
                prompt("Observed new empty file", "Raw single name") { name -> operationRuntime { runtime -> observeOperationParent(runtime, tab) { OperationOffer.Create(it, name, CreationKind.EMPTY_FILE) } } }
                return@choose
            }
            val parent = boundParent(tab) ?: return@choose
            prompt("Create · ${snapshot.policy} (no automatic downgrade)", "Raw single name") { name ->
                if (kind < 2) action(ScreenAction.Create(parent, name, if (kind == 0) CreationKind.EMPTY_FILE else CreationKind.DIRECTORY))
                else prompt("Symbolic link target (stored as supplied)", "Raw target; not traversed") { target ->
                    if (target.isEmpty() || target.length > 16384 || '\u0000' in target) model.report(Failure(FailureCode.INVALID_INPUT, "A bounded nonempty link target without NUL is required"))
                    else confirm("Create symbolic link?", "${displayIdentity(parent.location)}\nNew name: ${visible(name)}\nStored target: ${visible(target)}\n${snapshot.policy}; backend restrictions remain, no target traversal or overwrite fallback.") {
                        action(ScreenAction.SymbolicLink(parent, name, target))
                    }
                }
            }
        }
    }
    private fun transfer(tab: WorkspaceTab, move: Boolean) {
        val sources = sources(tab)
        val choices = snapshot.workspace?.tabs.orEmpty().filter { it.state.id != tab.state.id && it.listing.status == ListingStatus.COMPLETE && it.listing.directoryIdentity != null && it.state.navigation.pending == null }
        if (choices.isEmpty()) { model.report(Failure(FailureCode.UNSUPPORTED, "Open and Refresh another destination tab first; weak or unloaded destinations cannot authorize output")); return }
        val targets = choices.map { it.listing.directoryIdentity!! }
        choose("${if (move) "Move" else "Copy"} to earlier chosen directory", targets.map { displayIdentity(it.location) }) { index ->
            val destination = targets[index]
            val content = column(); content.full(label("${sources.size} exact source object(s)\n${displayIdentity(destination.location)}\n${snapshot.policy}: unsupported guarantees refuse. Move retains source unless identity, read-back SHA256 and durability checks pass."))
            val hash = CheckBox(this).apply { text = "Read-back SHA256"; isChecked = move; isEnabled = !move }
            val mode = CheckBox(this).apply { text = "Preserve mode where supported"; isChecked = true }
            val modified = CheckBox(this).apply { text = "Preserve modification time where supported"; isChecked = true }
            content.full(hash); content.full(mode); content.full(modified)
            AlertDialog.Builder(this).setTitle(if (move) "Confirm move" else "Confirm copy").setView(content).setNegativeButton("Cancel", null).setPositiveButton("Queue") { _, _ ->
                action(ScreenAction.Transfer(tab.state.id, sources, destination, move, TransferOptions(if (hash.isChecked) CopyVerification.SHA256_READ_BACK else CopyVerification.BYTE_COUNT, modified.isChecked, mode.isChecked)))
            }.create().let(::showDialog)
        }
    }
    private fun selectionMenu(tab: WorkspaceTab) {
        val sources = sources(tab)
        choose("Selected objects", listOf("Details", "Rename one object", "SHA256", "SHA512", "Set numeric mode…", "Set numeric owner/group…", "Create hard link…", "Create archive from original regular files…", "Explicit observed-path file operation…")) { option -> when (option) {
            0 -> information("Exact selected objects", sources.joinToString("\n\n") { displayIdentity(it.location) } + "\n\nSelection is revalidated before destructive consent and submission.")
            1 -> {
                if (sources.size != 1) { model.report(Failure(FailureCode.INVALID_INPUT, "Select exactly one object for rename")); return@choose }
                val parent = boundParent(tab) ?: return@choose
                prompt("Rename · ${snapshot.policy}", "New raw single name") { action(ScreenAction.Rename(tab.state.id, sources, parent, it)) }
            }
            2, 3 -> action(ScreenAction.Checksum(tab.state.id, sources, if (option == 2) ChecksumAlgorithm.SHA256 else ChecksumAlgorithm.SHA512))
            4 -> {
                if (sources.size != 1) { model.report(Failure(FailureCode.INVALID_INPUT, "Select exactly one object for mode changes")); return@choose }
                prompt("Set mode on original selected object", "Octal mode, 0000–7777") { raw ->
                    if (!raw.matches(Regex("[0-7]{3,4}"))) model.report(Failure(FailureCode.INVALID_INPUT, "Enter three or four octal digits"))
                    else confirm("Set mode ${raw.padStart(4, '0')}?", "${displayIdentity(sources.single().location)}\nSpecial bits are included exactly. Permissions may restrict future reading/cleanup. Backend permission/evidence checks still apply.") {
                        action(ScreenAction.SetMode(tab.state.id, sources, PosixMode(raw.toInt(8))))
                    }
                }
            }
            5 -> {
                if (sources.size != 1) { model.report(Failure(FailureCode.INVALID_INPUT, "Select exactly one object for ownership changes")); return@choose }
                val content = column();content.full(label("${displayIdentity(sources.single().location)}\nNumeric IDs only; leave a field blank to retain it. This does not acquire root or bypass backend permissions."))
                val uid = EditText(this).apply { hint = "UID (blank retains)"; filters = arrayOf(android.text.InputFilter.LengthFilter(10)); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_NUMBER }
                val gid = EditText(this).apply { hint = "GID (blank retains)"; filters = arrayOf(android.text.InputFilter.LengthFilter(10)); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_NUMBER }
                content.full(uid);content.full(gid)
                AlertDialog.Builder(this).setTitle("Set numeric owner/group").setView(content).setNegativeButton("Cancel", null).setPositiveButton("Queue") { _, _ ->
                    fun number(raw: String): Long? = raw.takeIf { it.isNotEmpty() }?.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
                    val u = uid.text.toString();val g = gid.text.toString();val user = number(u);val group = number(g)
                    if ((u.isNotEmpty() && user == null) || (g.isNotEmpty() && group == null) || (user == null && group == null)) model.report(Failure(FailureCode.INVALID_INPUT, "Supply at least one numeric ID in 0..2147483647"))
                    else action(ScreenAction.SetOwner(tab.state.id, sources, user?.let { Principal(it, null) }, group?.let { Principal(it, null) }))
                }.create().let(::showDialog)
            }
            6 -> {
                if (sources.size != 1) { model.report(Failure(FailureCode.INVALID_INPUT, "Select exactly one source for a hard link")); return@choose }
                val parent = boundParent(tab) ?: return@choose
                prompt("Hard link in chosen directory · ${snapshot.policy}", "New raw single name") { name ->
                    confirm("Create hard link?", "${displayIdentity(sources.single().location)}\nChosen parent ${displayIdentity(parent.location)}\nNew name ${visible(name)}. This aliases the same inode; later writes affect both names. Cross-filesystem, directory and unsupported guarantees refuse.") {
                        action(ScreenAction.HardLink(tab.state.id, sources, parent, name))
                    }
                }
            }
            7 -> {
                if (tab.listing.status != ListingStatus.COMPLETE || sources.isEmpty() || sources.size > 256) { model.report(Failure(FailureCode.UNSUPPORTED, "Choose up to 256 regular files from a complete current listing")); return@choose }
                val entries = sources.map { source -> tab.listing.entries.singleOrNull { it.location == source.location && it.evidence == source.expected } }
                if (entries.any { it == null || it.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE) }) { model.report(Failure(FailureCode.CHANGED, "Original selected regular-file rows are unavailable; no replacement or guessed names adopted")); return@choose }
                prepareArchive(creation = entries.map { row -> CreationSource(row!!.rawName, SourceObject(row.location, row.evidence)) })
            }
            8 -> observedSelection(tab)
        } }
    }
    private fun deletionOptions(tab: WorkspaceTab) {
        val sources = sources(tab)
        choose("Prepare permanent deletion preview", listOf("Selected objects; directories must be empty", "Complete bounded recursive membership (links are leaves)")) {
            action(ScreenAction.PreviewDelete(tab.state.id, sources, it == 1))
        }
    }
    private fun showDelete(preview: DeletePreview) {
        deletionDialog?.dismiss(); deletionToken = preview.token
        val members = preview.recursiveScope ?: preview.sources
        val content = column(); content.full(label("PERMANENT · ${members.size} exact member(s)\nNo trash or rollback. Includes roots; symlinks are not followed. New/unplanned members or changed evidence refuse. ${snapshot.policy} never upgrades unsupported guarantees.", 11f, R.color.wrap_danger))
        content.full(ListView(this).apply { adapter = TextRows<SourceObject>(this@MainActivity, { displayIdentity(it.location) }, {}).apply { update(members) } }, dp(280))
        deletionDialog = AlertDialog.Builder(this).setTitle("Confirm exact deletion membership").setView(content)
            .setNegativeButton("Cancel") { _, _ -> action(ScreenAction.DismissDelete) }
            .setPositiveButton("Delete permanently (${members.size})") { _, _ -> action(ScreenAction.ConfirmDelete(preview)) }
            .setOnCancelListener { action(ScreenAction.DismissDelete) }.create().let(::showDialog)
    }
    private fun showDetails(entry: DirectoryEntry, settings: ViewSettings) = information("Object details", details(entry, settings))
    private fun launchArchive(handle: ArchiveScreenHandle) {
        try { startActivity(ArchiveActivity.intent(this, handle)) }
        catch (_: Exception) { model.report(Failure(FailureCode.UNSUPPORTED, "Archive Activity unavailable; prepared handle remains in Archives / retained outputs")) }
    }
    private fun archiveScreens() {
        val archives = (application as FileXplorerApplication).archiveScreens
        val owned = archives.states.value.values.toList()
        choose("Archives / retained outputs", listOf("Prepare a screen for retained owners…") + owned.map {
            "${it.source?.let { source -> displayIdentity(source.location) } ?: "Creation / retained owners"}\n${if (it.runtimeAvailable) "Original runtime" else "Runtime unavailable"} · sessions ${it.sessions.size} · actual owners ${it.resources.size} · reader attention ${it.readerAttention.size}"
        }) { index -> if (index == 0) prepareArchive() else launchArchive(owned[index - 1].id) }
    }
    private fun prepareArchive(source: SourceObject? = null, creation: List<CreationSource> = emptyList()) {
        // Freeze shown observations before the chooser can outlive a tab/list replacement.
        val inputs = creation.toList()
        val targets = snapshot.workspace?.tabs.orEmpty().filter {
            it.listing.status == ListingStatus.COMPLETE && it.state.navigation.pending == null &&
                it.listing.directoryIdentity?.location == it.state.navigation.current
        }.mapNotNull { it.listing.directoryIdentity?.let(::DirectoryBinding) }
        choose("Choose earlier observed archive output directory", listOf("Browse / stage only; no output authority") + targets.map { displayIdentity(it.parent.location) }) { index ->
            val binding = if (index == 0) null else targets[index - 1]
            val archives = (application as FileXplorerApplication).archiveScreens
            io.launch {
                when (val prepared = archives.prepare(source, inputs, binding)) {
                    is Outcome.Success -> onMain { launchArchive(prepared.value) }
                    is Outcome.Failed -> model.report(prepared.failure)
                }
            }
        }
    }
    private fun launchConnections(handle: ConnectionScreenHandle) {
        try { startActivity(ConnectionsActivity.intent(this, handle)) }
        catch (_: Exception) { model.report(Failure(FailureCode.UNSUPPORTED, "Connections Activity unavailable; prepared screen remains in Connections / retained routes")) }
    }
    private fun connectionScreens() {
        val connections = (application as FileXplorerApplication).connectionScreens
        val owned = connections.states.value.values.toList()
        choose("Connections / retained routes", listOf("Prepare a new connections screen…") + owned.map {
            "${if (it.runtimeAvailable) "Original runtime" else "Runtime unavailable"} · saved ${it.profiles.size} · routes ${it.routes.size} · owned imports ${it.imports.size}"
        }) { index ->
            if (index == 0) io.launch {
                when (val prepared = connections.prepare()) {
                    is Outcome.Success -> onMain { launchConnections(prepared.value) }
                    is Outcome.Failed -> model.report(prepared.failure)
                }
            } else launchConnections(owned[index - 1].id)
        }
    }
    private fun launchSearch(handle: SearchScreenHandle) {
        try { startActivity(SearchActivity.intent(this, handle)) }
        catch (_: Exception) { model.report(Failure(FailureCode.UNSUPPORTED, "Search Activity unavailable; prepared handle remains in Owned searches")) }
    }
    private fun prepareSearch(location: Location, expected: DirectoryIdentity?) {
        val app = application as FileXplorerApplication
        io.launch {
            try {
            when (val opened = app.runtime.open(app.runtime.state.value.configuration ?: RuntimeConfiguration())) {
                is Outcome.Failed -> model.report(opened.failure)
                is Outcome.Success -> {
                    val selected = opened.value.withServices {
                        when (val result = files.inspect(location)) {
                            is Outcome.Failed -> result
                            is Outcome.Success -> when {
                                result.value.location != location || (expected != null &&
                                    (expected.location != location || result.value.evidence.objectToken != expected.objectToken)) ->
                                    Outcome.Failed(Failure(FailureCode.CHANGED, "Shown search directory identity changed; no replacement adopted", location))
                                result.value.metadata.type != Metadata.Reported(EntryType.DIRECTORY) ->
                                    Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Search requires a reported directory", location))
                                else -> Outcome.Success(SourceObject(result.value.location, result.value.evidence))
                            }
                        }
                    }
                    when (selected) {
                        is Outcome.Failed -> model.report(selected.failure)
                        is Outcome.Success -> when (val prepared = app.searchScreens.prepare(selected.value)) {
                            is Outcome.Failed -> model.report(prepared.failure)
                            is Outcome.Success -> onMain { launchSearch(prepared.value) }
                        }
                    }
                }
            }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { model.report(Failure(FailureCode.DISCONNECTED, "Original search runtime unavailable; inspect Owned searches before retrying")) }
        }
    }
    private fun ownedSearches() {
        val searches = (application as FileXplorerApplication).searchScreens
        val owned = searches.states.value.values.toList()
        if (owned.isEmpty()) { information("Owned searches", "No prepared search screens; use ⌕ in a shown directory. Preparing does not start a query."); return }
        choose("Application-owned searches", owned.map { "${displayIdentity(it.root.location)}\n${it.run?.phase ?: "PREPARED"} · ${it.run?.observations?.size ?: 0} retained observations" }) { index ->
            val selected = owned[index]
            choose("Prepared search", listOf("Open retained screen", "Close and cancel this search")) { action ->
                if (action == 0) launchSearch(selected.id)
                else io.launch { when (val result = searches.close(selected.id)) {
                    is Outcome.Failed -> model.report(result.failure)
                    is Outcome.Success -> model.notice("Search closed; no query replay")
                } }
            }
        }
    }
    private fun fileActions(entry: DirectoryEntry, settings: ViewSettings, origin: WorkspaceTab) {
        if (entry.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) { showDetails(entry, settings); return }
        // The displayed row is the chosen authority; never resolve a later list position.
        val source = SourceObject(entry.location, entry.evidence)
        choose(visible(entry.rawName), listOf("Details", "Open editor / read-only viewer…", "Archive browse / extract…", "Explicit observed open…", "Prepare observed save to this chosen file…")) { option ->
            when (option) {
                0 -> showDetails(entry, settings)
                1 -> editorReadConsent(source)
                2 -> prepareArchive(source)
                3 -> observedEditorChoice(entry)
                4 -> chooseObservedSave(entry, origin)
            }
        }
    }
    private fun launchEditor(handle: EditorDocumentHandle) {
        try { startActivity(EditorActivity.intent(this, handle)) }
        catch (_: Exception) { model.report(Failure(FailureCode.UNSUPPORTED, "Editor Activity unavailable; prepared document remains in Editors / recovery drafts")) }
    }
    private fun editorReadConsent(source: SourceObject) {
        val app = application as FileXplorerApplication
        val required = (app.runtime.state.value.configuration ?: RuntimeConfiguration()).editor.editingBytes.toLong() + 1
        val form = column()
        form.full(label(displayIdentity(source.location), 10f, R.color.wrap_accent))
        form.full(label("Opening can read up to the configured edit limit+1 ($required content bytes). If read-only, the viewer rereads from byte0 under a separate cap. These are observed content bytes, not wire/billing limits. Changed chosen evidence refuses; weak evidence stays read-only. No save or job policy change.", 10f, R.color.wrap_muted))
        fun bytesField(label: String, default: Long): EditText {
            form.full(this@MainActivity.label(label, 10f))
            return EditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(android.text.InputFilter.LengthFilter(20))
                setSingleLine(); setText(default.toString()); contentDescription = label
                form.full(this)
            }
        }
        val open = bytesField("Maximum opening content bytes", required)
        val viewer = bytesField("Maximum additional viewer content bytes", 1048576)
        AlertDialog.Builder(this).setTitle("Explicit editor / viewer read costs").setView(form)
            .setNegativeButton("Cancel", null).setPositiveButton("Open chosen observation") { _, _ ->
                val opening = open.text.toString().toLongOrNull()
                val viewing = viewer.text.toString().toLongOrNull()
                if (opening == null || opening !in required..(64L*1024*1024+1) || viewing == null || viewing !in 0..64L*1024*1024) {
                    model.report(Failure(FailureCode.INVALID_INPUT, "Opening allowance must cover the configured limit+1; viewer allowance must be0..64MiB"))
                } else {
                    val consent = EditorReadConsent(opening, viewing)
                    io.launch {
                        when (val result = app.editorScreens.prepareOpen(source, consent)) {
                            is Outcome.Success -> onMain { launchEditor(result.value) }
                            is Outcome.Failed -> model.report(result.failure)
                        }
                    }
                }
            }.create().let(::showDialog)
    }
    /** Separate explicit choices use the ACTUAL full row, never SourceObject/display parsing.
     * Parent observation comes from the originating pane, including an inactive split pane. */
    private fun chooseObservedSave(row: DirectoryEntry, origin: WorkspaceTab) {
        if (origin.listing.status != ListingStatus.COMPLETE || origin.state.navigation.pending != null ||
            origin.listing.entries.none { it == row }) {
            model.report(Failure(FailureCode.CHANGED, "Original complete file row unavailable; no new target inferred")); return
        }
        val editors = (application as FileXplorerApplication).editorScreens
        val choices = editors.documents.value.values.filter { !it.closed && it.mode == EditorMode.EDITABLE &&
            it.observed != null && it.source.location == row.location }.toList()
        if (choices.isEmpty()) { information("Observed save preparation", "Open an explicit observed editable draft for this exact address first. This action never converts a strong draft or viewer."); return }
        choose("Choose retained observed draft", choices.map { "${it.handle.value} · revision${it.window.revision}${if (it.dirty) " · DIRTY" else ""}" }) { index ->
            operationRuntime { runtime -> observeChosenParent(runtime, origin) { parent -> observedEditorChoice(row, choices[index], parent) } }
        }
    }
    private fun observedEditorChoice(row: DirectoryEntry, document: EditorDocumentState? = null, parent: DirectoryEntry? = null) {
        val app = application as FileXplorerApplication
        val form = column(); val saving = document != null
        form.full(label("${displayIdentity(row.location)}\nOriginal full metadata and every available ID/revision remain required. ${row.metadata.type}"))
        form.full(label(if (saving) "Prepare only this retained draft for a separately confirmed non-atomic save. A replacement at the same address may be affected; partial bytes may be visible. Policy stays unchanged, durability NOT_CONFIRMED. No cleanup is authorized."
            else "Read this exact observation without snapshot or durable-identity claims. The chosen content cap belongs to one actual reader across pages. Editable draft requires actual EOF within its editing limit; refusal never reopens as a viewer."))
        val kinds = interpretationChoices(row.location)
        val interpretation = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, kinds.map { it.name }) }
        form.full(interpretation)
        form.full(label("SFTP path resolution accepts raced symlink components: nontruncating OPEN can touch/block on a raced nonregular object before FSTAT; positive regular-handle checks gate bytes/truncation. SMB/DAV interpretations retain synthetic provenance. Unsupported concrete ports refuse; no fallback."))
        val purposes = listOf(ObservedEditorPurpose.TEXT_VIEWER, ObservedEditorPurpose.HEX_VIEWER, ObservedEditorPurpose.EDITABLE_DRAFT)
        val purpose = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, purposes.map { it.name }) }
        if (!saving) { form.full(label("Explicit mode · Unicode BOM/strict UTF decoding; hex displays bytes")); form.full(purpose) }
        val cap = EditText(this).apply { setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(19)); setText(if (saving) "268435456" else "1048576") }
        form.full(label(if (saving) "Total source/prehash/read-back byte bound; not wire/provider cost" else "Maximum observed content bytes, 1..64MiB (editable allows one extra probe byte); not wire/provider cost")); form.full(cap)
        val scan = EditText(this).apply { setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(6)); setText("10000") }
        if (saving) { form.full(label("Chosen parent ${displayIdentity(requireNotNull(parent).location)}\n${parent.metadata}\nDirectory scan bound, 1..100000")); form.full(scan) }
        val accepted = CheckBox(this).apply { text = if (saving) "I choose this exact target/parent and accept non-atomic observed-save risks" else "I choose these observed-read semantics and content costs" }; form.full(accepted)
        val dialog = AlertDialog.Builder(this).setTitle(if (saving) "Prepare exact observed save" else "Explicit observed editor / viewer")
            .setView(ScrollView(this).apply { addView(form) }).setNegativeButton("Cancel", null)
            .setPositiveButton(if (saving) "Prepare only" else "Open chosen observation") { _, _ ->
                val bytes = cap.text.toString().toLongOrNull(); val chosen = kinds[interpretation.selectedItemPosition]
                val mode = purposes[purpose.selectedItemPosition]; val count = scan.text.toString().toIntOrNull()
                val maximum = 64L * 1024 * 1024 + if (mode == ObservedEditorPurpose.EDITABLE_DRAFT) 1 else 0
                if (!accepted.isChecked || bytes == null || bytes <= 0 || (!saving && bytes > maximum) ||
                    (saving && (count == null || count !in 1..100000))) {
                    model.report(Failure(FailureCode.INVALID_INPUT, "Explicit valid bounds and choice required")); return@setPositiveButton
                }
                val source = ObservedPathSource(row.location, PathObservation.from(row), chosen)
                val at = Instant.now()
                if (document == null) {
                    val request = ObservedReadRequest(source, at, bytes)
                    io.launch { when (val result = app.editorScreens.prepareObserved(request, mode)) {
                        is Outcome.Failed -> model.report(result.failure)
                        is Outcome.Success -> onMain { launchEditor(result.value) }
                    } }
                } else {
                    val actualParent = requireNotNull(parent)
                    val consent = ObservedPathConsent(listOf(source), ObservedPathDirectory(actualParent.location, PathObservation.from(actualParent)),
                        at, ObservedPathLimits(1, bytes, requireNotNull(count)), chosen)
                    io.launch { when (val result = app.editorScreens.prepareObservedSave(document.handle, SavePolicy.EXPLICIT_NON_ATOMIC_RISK, consent)) {
                        is Outcome.Failed -> model.report(result.failure)
                        is Outcome.Success -> onMain { launchEditor(document.handle) } // Submission remains a separate actual-token confirmation.
                    } }
                }
            }.create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            accepted.setOnCheckedChangeListener { _, checked -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked } }
        showDialog(dialog)
    }
    private fun editorDocuments() {
        val editor = (application as FileXplorerApplication).editorScreens
        val documents = editor.documents.value.values.toList()
        val actions = documents.map { "${it.mode} · ${displayIdentity(it.source.location)}${if (it.dirty) " · DIRTY" else ""}${if (it.closed) " · original runtime closed" else ""}" } + "Restore an actual private recovery draft…"
        choose("Application-owned editors", actions) { index ->
            if (index < documents.size) launchEditor(documents[index].handle)
            else io.launch {
                when (val result = editor.drafts()) {
                    is Outcome.Failed -> model.report(result.failure)
                    is Outcome.Success -> onMain {
                        if (result.value.isEmpty()) information("Recovery drafts", "No private recovery drafts recorded")
                        else choose("Actual private draft IDs", result.value.map { it.value }) { draft ->
                            val id = result.value[draft]
                            io.launch {
                                when (val restored = editor.restoreDraft(id)) {
                                    is Outcome.Success -> onMain { launchEditor(restored.value) }
                                    is Outcome.Failed -> model.report(restored.failure)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    private fun buildJobs() {
        pageHost.full(label("Actual durable jobs · pause/resume/cancel/conflicts", 11f, R.color.wrap_accent))
        pageHost.full(label("Tap a job for evidence/results and controls. Source retained on uncertainty; results never imply unsupported success.", 10f, R.color.wrap_muted))
        pageHost.full(control("Owner custody / admission records…") { inspectJobCustody() }.apply { id = R.id.job_custody })
        val adapter = TextRows<JobSnapshot>(this, { job ->
            "${operationName(job.request)} · ${job.state}\n${job.id.value}\n${job.items.count { it.state == ItemState.COMPLETED }}/${job.items.size} completed · ${job.conflicts.size} conflicts · ${job.failures.size + job.items.sumOf { it.failures.size }} failure(s)"
        }, ::jobMenu)
        jobRows = adapter; adapter.update(snapshot.jobs)
        pageHost.weight(ListView(this).apply { this.adapter = adapter; emptyView = label("Waiting for actual queue snapshot…").also { jobEmpty = it; pageHost.full(it) } })
    }
    private fun jobMenu(job: JobSnapshot) {
        choose("${operationName(job.request)} · ${job.state}", listOf("Details / retained results", "Pause", "Resume", "Cancel", "Resolve exact conflict")) { choice -> when (choice) {
            0 -> {
                val content = column()
                content.full(label("${job.id.value} · ${job.state}\nPolicy is journal-owned; current default does not relabel restored work.\n${job.failures.joinToString { it.code.name }}"))
                content.full(ListView(this).apply {
                    adapter = TextRows<ItemSnapshot>(this@MainActivity, { item -> buildString {
                        append("${item.state} ${item.completedBytes}/${item.totalBytes ?: "?"} B\n")
                        item.source?.let { append("Source: ${displayIdentity(it)}\n") }
                        item.destination?.let { append("Destination: ${displayIdentity(it)}\n") }
                        item.checksum?.let { append("${it.algorithm}: ${it.hex}\n") }
                        item.failures.forEach { append("${it.code}: ${it.message}\n") }
                        item.metadataLosses.forEach { append("Metadata loss: $it\n") }
                        item.observedPathResult?.let { append(observedJobResultText(it)) }
                    } }, {}).apply { update(job.items) }
                }, dp(340))
                AlertDialog.Builder(this).setTitle("Retained job results").setView(content).setPositiveButton("Close", null).create().let(::showDialog)
            }
            1 -> action(ScreenAction.Control(job.id, JobControl.Pause))
            2 -> action(ScreenAction.Control(job.id, JobControl.Resume))
            3 -> confirm("Cancel actual job?", "Completed items remain; uncertain effects need reconciliation.") { action(ScreenAction.Control(job.id, JobControl.Cancel)) }
            4 -> if (job.conflicts.isEmpty()) model.notice("No outstanding conflict in this snapshot") else {
                val conflicts = job.conflicts.toList()
                choose("Observed destination conflict", conflicts.map { displayIdentity(it.destination.location) }) { index ->
                    val conflict = conflicts[index]
                    choose("Explicit choice for ${displayIdentity(conflict.destination.location)}", listOf("Replace observed destination", "Skip", "Keep both with explicit new name")) { resolution -> when (resolution) {
                        0 -> confirm("Replace this observed destination?", displayIdentity(conflict.destination.location)) { action(ScreenAction.Control(job.id, JobControl.Resolve(conflict.id, ConflictResolution.Replace))) }
                        1 -> action(ScreenAction.Control(job.id, JobControl.Resolve(conflict.id, ConflictResolution.Skip)))
                        2 -> prompt("Keep both", "New raw name") { action(ScreenAction.Control(job.id, JobControl.Resolve(conflict.id, ConflictResolution.KeepBoth(it)))) }
                    } }
                }
            }
        } }
    }
    private fun inspectJobCustody() {
        val owner = (application as FileXplorerApplication).runtime
        io.launch {
            when (val result = owner.inspectJobCustody(1000)) {
                is Outcome.Failed -> model.report(result.failure)
                is Outcome.Success -> onMain {
                    val inspection = result.value
                    val presentation = jobCustodyPresentation(inspection)
                    val content = column(); content.full(label(presentation.summary))
                    content.full(control("Inspect original admission records…") { inspectOperationAdmissions(owner) })
                    content.full(control("Inspect actual backend IO custody…") { inspectBackendIo(owner) })
                    val addresses = inspection.owner?.unconfirmed?.entries.orEmpty()
                    if (addresses.isNotEmpty()) content.full(ListView(this@MainActivity).apply {
                        adapter = TextRows<dev.muntedcrocodile.filexplorer.jobs.ObservedPathCustody>(this@MainActivity, {
                            "${it.persistence} · ${it.operation}\nJob ${visible(it.job.value)} / item ${visible(it.item.value)}\nBackend ${visible(it.backendId)} / operation ${visible(it.operationId)}\n${displayIdentity(it.location)}\nObservation ${if (it.observation == null) "unavailable" else "retained; not durable identity"}"
                        }, { fact -> information("Unconfirmed address facts", "${displayIdentity(fact.location)}\nJob ${visible(fact.job.value)} / item ${visible(fact.item.value)}\n${fact.persistence}\n${fact.observation?.let { details(DirectoryEntry(fact.location, it.rawName, it.metadata, it.evidence), settings()) } ?: "No returned observation. Do not infer identity or ownership from the path."}") }).apply { update(addresses) }
                    }, dp(280))
                    content.full(control("Acknowledge these address facts only…") { acknowledgeJobFacts(owner, inspection) }.apply { isEnabled = presentation.canAcknowledgeAddressFacts })
                    AlertDialog.Builder(this@MainActivity).setTitle("Original job-owner custody").setView(ScrollView(this@MainActivity).apply { addView(content) }).setPositiveButton("Close", null).create().let(::showDialog)
                }
            }
        }
    }
    private fun acknowledgeJobFacts(owner: ApplicationRuntimeOwner, inspection: ApplicationJobInspection) {
        val content = column()
        content.full(label("Generation ${inspection.generation?.value}\nThis releases only the retained current-process address record after actual confirmed closure. It does not fix files, confirm completion/durability, clean partials, retry an operation or repair a failed store. Changed facts refuse."))
        val recorded = CheckBox(this).apply { text = "I have reviewed and recorded these exact address facts elsewhere" }; content.full(recorded)
        val dialog = AlertDialog.Builder(this).setTitle("Address facts only").setView(content).setNegativeButton("Cancel", null)
            .setPositiveButton("Acknowledge metadata") { _, _ -> if (recorded.isChecked) io.launch {
                when (val result = owner.acknowledgeJobAddressFacts(inspection, AddressFactDisposition.ADDRESS_FACTS_ONLY)) {
                    is Outcome.Success -> model.notice("Address metadata acknowledged; no file effect performed. Explicit owner shutdown/open remains separate.")
                    is Outcome.Failed -> model.report(result.failure)
                }
            } }.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            recorded.setOnCheckedChangeListener { _, checked -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked }
        }
        showDialog(dialog)
    }
    private fun inspectBackendIo(owner: ApplicationRuntimeOwner) {
        when (val inspected = owner.inspectOwnedIo(1000)) {
            is Outcome.Failed -> model.report(inspected.failure)
            is Outcome.Success -> {
                val value = inspected.value; val content = column()
                content.full(label("Original backend generation ${value.generation ?: "none"}\n${value.entries.size} actual owned IO record(s)${if (value.truncated) " · TRUNCATED" else ""}\nFacts only: no retry, file cleanup, adoption or close acknowledgement. An uncertain concrete resource blocks runtime release. Legacy ports are not relabeled owned by this inspection."))
                content.full(ListView(this).apply {
                    adapter = TextRows<dev.muntedcrocodile.filexplorer.storage.OwnedIoCustodyFact>(this@MainActivity, { fact ->
                        "${fact.operation} · ${fact.phase}\n${visible(fact.backendId)} · ${visible(fact.owner.value)}\n${fact.attribution?.let(::displayIdentity) ?: "Address unavailable"}\n${fact.cleanupFailure?.message ?: ""}"
                    }, { fact -> information("Original IO facts", "${fact.phase} · ${fact.operation}\n${fact.read?.let { "Observed bytes ${it.observedBytes}; actual read calls ${it.readCalls}; EOF ${it.eofObserved}" } ?: "No reader receipt"}\n${fact.source?.let { details(DirectoryEntry(it.location, it.expected.rawName, it.expected.metadata, it.expected.evidence), settings()) } ?: "No source observation"}") }).apply { update(value.entries) }
                }, dp(300))
                AlertDialog.Builder(this).setTitle("Actual backend IO custody").setView(content).setPositiveButton("Close", null).create().let(::showDialog)
            }
        }
    }
    private fun inspectOperationAdmissions(owner: ApplicationRuntimeOwner) {
        when (val result = owner.operationAdmissions()) {
            is Outcome.Failed -> model.report(result.failure)
            is Outcome.Success -> {
                if (result.value.isEmpty()) { information("Original admissions", "No retained operation-model admissions. This is not a statement about every job in the durable queue."); return }
                val records = result.value
                choose("Original admissions · no replay", records.map { "${it.phase} · ${operationName(it.request)} · ${it.actualJob?.value ?: "ID unknown"}" }) { index ->
                    val record = records[index]
                    choose("${record.phase} · ${visible(record.attempt)}", listOf("Inspect frozen request facts", "Look up committed actual ID (read-only)")) { option ->
                        if (option == 1) io.launch {
                            when (val found = owner.reconcileOperationAdmission(record.attempt)) {
                                is Outcome.Success -> model.notice("Confirmed original admission ID: ${found.value.value}; no resubmission")
                                is Outcome.Failed -> model.report(found.failure)
                            }
                        } else {
                            val content = column(); content.full(label("${record.registration} · ${record.phase}\nActual ID: ${record.actualJob?.value ?: "UNKNOWN"}\n${record.failure?.let { "${it.code}: ${it.message}" } ?: ""}\nSemantics: ${if (record.request.observedPathConsent() == null) "STRONG" else "OBSERVED_PATH · replacement risk / non-snapshot / durability NOT_CONFIRMED"}"))
                            val entries = record.originalSources + listOfNotNull(record.chosenParent)
                            content.full(ListView(this).apply { adapter = TextRows<DirectoryEntry>(this@MainActivity, { details(it, settings()) }, {}).apply { update(entries) } }, dp(300))
                            AlertDialog.Builder(this).setTitle("Frozen original request observations").setView(ScrollView(this).apply { addView(content) }).setPositiveButton("Close", null).create().let(::showDialog)
                        }
                    }
                }
            }
        }
    }
    private fun buildSettings() {
        pageHost.removeAllViews()
        val content = column(); pageHost.weight(ScrollView(this).apply { addView(content) })
        content.full(label("View · defaults / overrides / presets", 11f, R.color.wrap_accent))
        val current = active(); val effective = settings(current)
        val global = CheckBox(this).apply { text = "Edit global defaults"; isChecked = current == null }
        content.full(global)
        var displayed = effective
        val size = Spinner(this); val grouping = Spinner(this); val timezone = Spinner(this)
        fun <T> options(spinner: Spinner, values: List<T>) { spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, values.map { it.toString() }) }
        options(size, SizeFormat.entries); options(grouping, Grouping.entries); options(timezone, TimezoneSetting.entries)
        content.full(label("Sizes")); content.full(size); content.full(label("Grouping (sorting uses raw values)")); content.full(grouping); content.full(label("Timezone")); content.full(timezone)
        val hidden = CheckBox(this).apply { text = "Show hidden entries" }; content.full(hidden)
        val fields = effective.fields.toMutableSet(); fields.add(ListingField.NAME)
        val fieldsButton = control("Visible metadata fields") {
            val values = ListingField.entries
            AlertDialog.Builder(this).setTitle("Fields; Name always displayed in this screen").setMultiChoiceItems(values.map { it.name }.toTypedArray(), values.map { it in fields }.toBooleanArray()) { dialog, index, checked ->
                if (checked) fields.add(values[index]) else if (values[index] != ListingField.NAME) fields.remove(values[index])
                else (dialog as AlertDialog).listView.setItemChecked(index, true)
            }.setPositiveButton("Done", null).create().let(::showDialog)
        }; content.full(fieldsButton)
        val pattern = EditText(this).apply { hint = "strftime"; filters = arrayOf(android.text.InputFilter.LengthFilter(2048)); maxLines = 4 }; content.full(pattern)
        val sample = label(size = 10f, tone = R.color.wrap_muted); content.full(sample)
        fun fill(value: ViewSettings) {
            displayed = value; size.setSelection(value.sizeFormat.ordinal); grouping.setSelection(value.grouping.ordinal); timezone.setSelection(value.timezone.ordinal)
            hidden.isChecked = value.showHidden; fields.clear(); fields.addAll(value.fields); fields.add(ListingField.NAME); pattern.setText(value.timestampFormat.pattern)
            sample.text = "Sample: ${value.formatTimestamp(Instant.now(), ZoneId.systemDefault())}"
        }
        fill(effective)
        global.setOnCheckedChangeListener { _, checked -> fill(if (checked) snapshot.workspace?.defaults ?: ViewSettings() else effective) }
        content.full(control("Validate sample") {
            when (val parsed = StrftimeFormat.parse(pattern.text.toString())) {
                is Outcome.Failed -> pattern.error = parsed.failure.message
                is Outcome.Success -> { pattern.error = null; sample.text = displayed.copy(timestampFormat = parsed.value, timezone = TimezoneSetting.entries[timezone.selectedItemPosition]).formatTimestamp(Instant.now(), ZoneId.systemDefault()) }
            }
        })
        content.full(control("Apply settings") {
            when (val parsed = StrftimeFormat.parse(pattern.text.toString())) {
                is Outcome.Failed -> { pattern.error = parsed.failure.message; model.report(parsed.failure) }
                is Outcome.Success -> {
                    val settings = displayed.copy(fields = fields.toSet(), sizeFormat = SizeFormat.entries[size.selectedItemPosition], grouping = Grouping.entries[grouping.selectedItemPosition], timezone = TimezoneSetting.entries[timezone.selectedItemPosition], showHidden = hidden.isChecked, timestampFormat = parsed.value)
                    if (global.isChecked || current == null) action(ScreenAction.Defaults(settings)) else action(ScreenAction.Overrides(current.state.id, settings))
                }
            }
        })
        content.full(control("strftime generator (external browser)") { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(StrftimeFormat.GENERATOR_URL))) } catch (_: Exception) { model.notice("No external browser available") } })
        current?.let { tab -> content.full(control("Reset tab to inherited defaults") { action(ScreenAction.Reset(tab.state.id)) }) }
        content.full(control("Save named preset from current confirmed settings") { prompt("Save preset", "Name") { action(ScreenAction.PresetSave(it, if (global.isChecked) null else current?.state?.id)) } })
        content.full(control("Apply / remove named preset") {
            val presets = snapshot.workspace?.presets.orEmpty().toList()
            if (presets.isEmpty()) { model.notice("No persisted presets"); return@control }
            choose("Named presets", presets.map { it.name }) { index ->
                choose(presets[index].name, listOf("Apply to active tab", "Remove preset")) { option ->
                    if (option == 1) action(ScreenAction.PresetRemove(presets[index].name)) else current?.let { action(ScreenAction.PresetApply(it.state.id, presets[index].name)) }
                }
            }
        })
        content.full(control("New-job mutation policy: ${snapshot.policy}") { choosePolicy() })
        content.full(control(getString(R.string.access)) { showAccess() })
        content.full(label("${active()?.let(::terminalDescription) ?: "No active terminal location"}\nExternal open/share remains a follow-on integration; editor, search, connection and archive screens retain their original Application runtime. The user tests GrapheneOS; shared real-phone acceptance is the initial release gate.", 10f, R.color.wrap_muted))
    }
    private fun choosePolicy() {
        val values = MutationGuarantee.entries; var choice = snapshot.policy.ordinal
        AlertDialog.Builder(this).setTitle("Explicit policy for NEW jobs").setMessage("CONDITIONAL is strict by default; unsupported primitives refuse. CHECKED accepts that another process can replace a pathname between an identity check and an operation. For new directories, it can observe a replacement between directory creation and opening it. It does not waive data/namespace durability or source-retention requirements. Changing policy awaits runtime shutdown/reopen; old jobs keep their persisted policy and restored destinations need explicit Refresh. No automatic retry or non-atomic editor save is enabled.")
            .setSingleChoiceItems(values.map { it.name }.toTypedArray(), choice) { _, index -> choice = index }
            .setNegativeButton("Cancel", null).setPositiveButton("Use selected policy") { _, _ -> model.choosePolicy(values[choice]) }.create().let(::showDialog)
    }
    private fun showDialog(dialog: AlertDialog): AlertDialog {
        dialogs += dialog
        dialog.setOnDismissListener { dialogs -= dialog }
        dialog.show()
        return dialog
    }
    private fun information(title: String, text: String) {
        val view = label(text).apply { setTextIsSelectable(true) }
        AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(view) }).setPositiveButton("Close", null).create().let(::showDialog)
    }
    private fun choose(title: String, choices: List<String>, selected: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setItems(choices.toTypedArray()) { _, index -> selected(index) }.setNegativeButton("Cancel", null).create().let(::showDialog)
    }
    private fun confirm(title: String, text: String, confirmed: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setNegativeButton("Cancel", null).setPositiveButton("Confirm") { _, _ -> confirmed() }.create().let(::showDialog)
    }
    private fun prompt(title: String, hint: String, initial: String = "", entered: (String) -> Unit) {
        val input = EditText(this).apply { this.hint = hint; setText(initial); filters = arrayOf(android.text.InputFilter.LengthFilter(16384)); maxLines = 5 }
        AlertDialog.Builder(this).setTitle(title).setView(input).setNegativeButton("Cancel", null).setPositiveButton("Continue") { _, _ -> entered(input.text.toString()) }.create().let(::showDialog)
    }
    companion object { private const val TREE_REQUEST = 310; private const val SETTINGS_REQUEST = 311 }
}
