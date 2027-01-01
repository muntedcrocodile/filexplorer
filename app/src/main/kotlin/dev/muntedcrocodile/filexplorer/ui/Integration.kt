// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.Context
import android.webkit.MimeTypeMap
import dev.muntedcrocodile.filexplorer.ops.NotedItems
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.withRemoteCancellation
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceState
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

// Encrypted members, and links or nested archives that may lead to one, can need a password
// the tab does not hold (none yet, or it expired). Plain members open without the extra read.
internal fun mayNeedPassword(entry: Entry): Boolean {
    val location = entry.location as? Location.Archive ?: return false
    return "encrypted" in entry.synthetic || "hardlink" in entry.synthetic || entry.linkTarget != null ||
        location.container is Location.Archive
}

/** What a member read may do once its pre-read returns. */
internal sealed interface PasswordGate {
    data object Run : PasswordGate
    /** During the read the tab navigated or closed, or the user went to another page, tab or view:
     * nothing opens and nothing is asked. */
    data object Stale : PasswordGate
    class Ask(val needed: dev.muntedcrocodile.filexplorer.archive.PasswordNeeded) : PasswordGate
}

/** What is in front of the user: the page, the overlay over it, and whether the tab is on screen. */
internal class FrontView(private val page: Page, private val overlay: Overlay?, private val tabShown: Boolean) {
    /** Overlays are compared by identity: the same file closed and opened again is another editor. */
    fun isStill(started: FrontView): Boolean =
        page == started.page && overlay === started.overlay && (tabShown || !started.tabShown)

    companion object {
        fun of(state: WorkspaceState, tabId: String) = FrontView(AppState.page, AppState.overlays.lastOrNull(),
            tabShown = tabId == state.active || tabId == state.split)
    }
}

/** Pre-reads the [entries] that may need a password with [read], then re-checks [ticket] and that
 * the user still has the view in [front] that the read [started] from. */
internal suspend fun passwordGate(
    store: WorkspaceStore, ticket: WorkspaceStore.Ticket, entries: List<Entry>,
    started: FrontView, front: () -> FrontView, read: suspend (Entry) -> Throwable?,
): PasswordGate {
    var needed: dev.muntedcrocodile.filexplorer.archive.PasswordNeeded? = null
    for (entry in entries) {
        if (!mayNeedPassword(entry)) continue
        needed = read(entry)?.let { dev.muntedcrocodile.filexplorer.archive.ArchiveErrors.passwordNeeded(it) } ?: continue
        break
    }
    if (!store.current(ticket) || !front().isStill(started)) return PasswordGate.Stale
    return needed?.let { PasswordGate.Ask(it) } ?: PasswordGate.Run
}

/** The password prompt stores a password only for a tab that exists and, for a member read,
 * is still on the navigation the read began in. */
internal fun mayStorePassword(store: WorkspaceStore, req: DialogRequest.ArchivePassword): Boolean =
    req.ticket?.let { store.current(it) } ?: (store.state.value.tab(req.tabId) != null)

internal suspend fun <T> fileIo(block: suspend () -> T): T =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { withRemoteCancellation(block) }

/** Glue between the explorer and the feature packages (editor, archives, remote, terminal). */
object Integration {
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)

    fun looksLikeArchive(entry: Entry): Boolean = dev.muntedcrocodile.filexplorer.archive.isArchive(entry)

    fun mimeOf(name: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

    private fun isMedia(mime: String?) = mime != null && (mime.startsWith("image/") || mime.startsWith("video/") ||
        mime.startsWith("audio/") || mime == "application/pdf" || mime == "application/vnd.android.package-archive")

    /** Default action for tapping a non-directory entry. */
    fun open(context: Context, tabId: String, entry: Entry) {
        val mime = entry.mimeType ?: mimeOf(entry.name)
        when {
            looksLikeArchive(entry) -> openArchive(tabId, entry)
            isMedia(mime) -> openExternally(context, entry, tabId)
            else -> edit(tabId, entry)
        }
    }

    /** Opens [entry] in the editor, first asking for an archive password its content needs. */
    fun edit(tabId: String, entry: Entry) {
        val open: suspend () -> Unit = { AppState.push(Overlay.Editor(entry.location, tabId)) }
        if (mayNeedPassword(entry)) withPassword(tabId, listOf(entry), Workspace.ticket(tabId), action = open)
        else AppState.push(Overlay.Editor(entry.location, tabId))
    }

    /**
     * Runs [action] once [entries] can be read in the tab's scope. When one needs a password the
     * prompt opens instead; submitting retries under the same [ticket] (a wrong password asks
     * again), and Cancel leaves everything as it was. A tab that navigated or closed gets nothing,
     * and neither does a read that ends after the user left the view it [started] from.
     */
    private fun withPassword(
        tabId: String, entries: List<Entry>, ticket: WorkspaceStore.Ticket?,
        started: FrontView = FrontView.of(Workspace.state.value, tabId), action: suspend () -> Unit,
    ) {
        if (ticket == null) return
        scope.launch {
            val gate = passwordGate(Workspace, ticket, entries, started, { FrontView.of(Workspace.state.value, tabId) }) { entry ->
                inTab(tabId) {
                    fileIo { runCatching { FileSystems.of(entry.location).openInput(entry.location, 0).use { it.read() } }.exceptionOrNull() }
                }
            }
            when (gate) {
                PasswordGate.Stale -> {}
                PasswordGate.Run -> action()
                is PasswordGate.Ask -> if (AppState.dialog == null) {
                    AppState.dialog = DialogRequest.ArchivePassword(gate.needed.container, gate.needed.wrongPassword, tabId, ticket) {
                        withPassword(tabId, entries, ticket, started, action)
                    }
                } else AppState.show(visibleName(gate.needed.container.name) + " needs its password")
            }
        }
    }

    private val admissions = mutableMapOf<String, Job>()

    fun cancelAdmission(tabId: String) {
        admissions.remove(tabId)?.cancel()
        when (val d = AppState.dialog) {
            is DialogRequest.ArchiveCopy -> if (d.tabId == tabId) AppState.dialog = null
            is DialogRequest.ArchivePassword -> if (d.tabId == tabId && d.retry != null) AppState.dialog = null
            else -> {}
        }
    }

    /** The app was closed completely, although its process can live on. Turning the phone does not come here. */
    fun close() {
        NotedItems.drop()
        if (AppState.dialog is DialogRequest.PasteQuestion || AppState.dialog == DialogRequest.Waiting) AppState.dialog = null
        scope.coroutineContext.cancelChildren()
        admissions.clear()
        Consent.dismissAll()
    }

    /** Browses an archive only while its initiating tab and navigation are current. */
    fun openArchive(tabId: String, entry: Entry) {
        val ticket = Workspace.ticket(tabId) ?: return
        val root = dev.muntedcrocodile.filexplorer.archive.archiveRootOf(entry.location)
        cancelAdmission(tabId)
        admissions[tabId] = scope.launch {
            try {
                // In the tab's scope, so the consented copy is the one the tab's listing resolves.
                val probe = inTab(tabId) {
                    fileIo { runCatching { dev.muntedcrocodile.filexplorer.archive.ArchiveStaging.needed(root) } }
                }
                if (!Workspace.current(ticket) || AppState.dialog != null || AppState.overlays.isNotEmpty() ||
                    AppState.page != Page.EXPLORE) return@launch
                val ws = Workspace.state.value
                if (tabId != ws.active && tabId != ws.split) return@launch
                val request = probe.getOrElse {
                    AppState.show(it.message ?: "Could not check archive")
                    return@launch
                }
                if (request != null) AppState.dialog = DialogRequest.ArchiveCopy(request, tabId, root, ticket)
                else Workspace.navigate(tabId, root)
            } finally {
                if (admissions[tabId] === coroutineContext[Job]) admissions.remove(tabId)
            }
        }
    }

    /** Opens a file in another app via a temporary URI grant; remote/archive files are staged first (with consent when large). */
    fun openExternally(context: Context, entry: Entry, tabId: String?) {
        val app = context.applicationContext
        val open: suspend () -> Unit = {
            report(withRemoteCancellation {
                inTab(tabId) { dev.muntedcrocodile.filexplorer.editor.Opener.openExternally(app, entry.location, entry.mimeType ?: mimeOf(entry.name), consent) }
            })
        }
        if (tabId != null && mayNeedPassword(entry)) withPassword(tabId, listOf(entry), Workspace.ticket(tabId), action = open)
        else scope.launch { open() }
    }

    fun share(context: Context, entries: List<Entry>, tabId: String?) {
        val app = context.applicationContext
        val send: suspend () -> Unit = {
            report(withRemoteCancellation { inTab(tabId) { dev.muntedcrocodile.filexplorer.editor.Opener.share(app, entries.map { it.location }, consent) } })
        }
        if (tabId != null && entries.any(::mayNeedPassword)) withPassword(tabId, entries, Workspace.ticket(tabId), action = send)
        else scope.launch { send() }
    }

    /** Archive members use the passwords and staged copies of the tab they were opened from. */
    private suspend fun <T> inTab(tabId: String?, block: suspend () -> T): T =
        if (tabId == null) block() else dev.muntedcrocodile.filexplorer.archive.ArchivePasswords.withTab(tabId, block)

    private val consent = dev.muntedcrocodile.filexplorer.editor.Opener.StageConsent { name, bytes -> Consent.ask(name, bytes) }

    private fun report(o: dev.muntedcrocodile.filexplorer.editor.Opener.Outcome) {
        when (o) {
            is dev.muntedcrocodile.filexplorer.editor.Opener.Outcome.NoApp -> AppState.show("No app can open this file")
            is dev.muntedcrocodile.filexplorer.editor.Opener.Outcome.Failed -> AppState.show(o.message)
            else -> {}
        }
    }

    /**
     * Local directory a shell can start in, or null with the reason the terminal is unavailable.
     * For a remote location the reason applies only when [FeatureScreens.terminalAvailable] is false.
     */
    fun shellDirectory(location: Location): Pair<String?, String?> = when (location) {
        is Location.Local -> location.path to null
        is Location.Document -> null to "Document-provider folders have no filesystem path a shell could use"
        is Location.Archive -> null to "Archive contents are not a directory a shell can enter"
        is Location.Remote -> null to (Remote.shellUnavailableReason(location.connectionId)
            ?: "This connection has changed. Confirm its address first.")
    }

    fun parentOrNull(location: Location): Location? = runCatching { FileSystems.of(location).parent(location) }.getOrNull()
}

/** The folder of [location], or of the outermost archive that holds it: nothing can be written into an archive. */
internal fun folderOutside(location: Location, parentOf: (Location) -> Location? = Integration::parentOrNull): Location? =
    when (val folder = parentOf(location)) {
        is Location.Archive -> folderOutside(folder.container, parentOf)
        else -> folder
    }
