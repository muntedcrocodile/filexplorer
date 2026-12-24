// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.Context
import android.webkit.MimeTypeMap
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.withRemoteCancellation
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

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
            else -> AppState.push(Overlay.Editor(entry.location, tabId))
        }
    }

    private val admissions = mutableMapOf<String, Job>()

    fun cancelAdmission(tabId: String) {
        admissions.remove(tabId)?.cancel()
        if ((AppState.dialog as? DialogRequest.ArchiveCopy)?.tabId == tabId) AppState.dialog = null
    }

    fun close() {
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
        scope.launch {
            report(withRemoteCancellation {
                inTab(tabId) { dev.muntedcrocodile.filexplorer.editor.Opener.openExternally(app, entry.location, entry.mimeType ?: mimeOf(entry.name), consent) }
            })
        }
    }

    fun share(context: Context, entries: List<Entry>, tabId: String?) {
        val app = context.applicationContext
        scope.launch {
            report(withRemoteCancellation { inTab(tabId) { dev.muntedcrocodile.filexplorer.editor.Opener.share(app, entries.map { it.location }, consent) } })
        }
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

    /** Local directory a shell can start in, or null with the reason the terminal is unavailable. */
    fun shellDirectory(location: Location): Pair<String?, String?> = when (location) {
        is Location.Local -> location.path to null
        is Location.Document -> null to "Document-provider folders have no filesystem path a shell could use"
        is Location.Archive -> null to "Archive contents are not a directory a shell can enter"
        is Location.Remote -> null to "Terminal for this connection is not available"
    }

    fun parentOrNull(location: Location): Location? = runCatching { FileSystems.of(location).parent(location) }.getOrNull()
}
