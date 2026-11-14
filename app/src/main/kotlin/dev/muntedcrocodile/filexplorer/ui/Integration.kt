// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import kotlinx.coroutines.launch
import java.io.File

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
            looksLikeArchive(entry) -> openArchive(context, tabId, entry)
            isMedia(mime) -> openExternally(context, entry)
            else -> AppState.push(Overlay.Editor(entry.location))
        }
    }

    /** Browses an archive as a folder; non-local archives need an explicit, consented local copy first. */
    fun openArchive(context: Context, tabId: String, entry: Entry) {
        val root = dev.muntedcrocodile.filexplorer.archive.archiveRootOf(entry.location)
        scope.launch {
            val request = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { dev.muntedcrocodile.filexplorer.archive.ArchiveStaging.needed(root) }.getOrNull()
            }
            if (request != null) AppState.dialog = DialogRequest.ArchiveCopy(request, tabId, root)
            else Workspace.navigate(tabId, root)
        }
    }

    fun openExternally(context: Context, entry: Entry) {
        val uri = when (val l = entry.location) {
            is Location.Local -> FileProvider.getUriForFile(context, context.packageName + ".files", File(l.path))
            is Location.Document -> l.documentUri()
            else -> { AppState.show("Opening remote or archive files in other apps is not available yet"); return }
        }
        val mime = entry.mimeType ?: mimeOf(entry.name) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(Intent.createChooser(intent, "Open ${entry.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { AppState.show("No app can open this file") }
    }

    fun share(context: Context, entries: List<Entry>) {
        val uris = entries.mapNotNull { e ->
            when (val l = e.location) {
                is Location.Local -> FileProvider.getUriForFile(context, context.packageName + ".files", File(l.path))
                is Location.Document -> l.documentUri()
                else -> null
            }
        }
        if (uris.isEmpty()) { AppState.show("Only local and document-provider files can be shared"); return }
        val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]).setType(entries[0].mimeType ?: mimeOf(entries[0].name) ?: "*/*")
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)).setType("*/*")
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { context.startActivity(Intent.createChooser(intent, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { AppState.show("No app can receive this share") }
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
