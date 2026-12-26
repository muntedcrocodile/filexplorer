// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.muntedcrocodile.filexplorer.fs.DocumentFileSystem
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ALL_FILES_PATH = "Android's settings → Apps → Special app access → All files access → FileXplorer"

/** [asked] when the user has already tapped Grant and the access is still off. */
internal fun accessOffText(asked: Boolean) =
    if (asked) "All-files access is still off. If Grant doesn't help, open $ALL_FILES_PATH."
    else "All-files access is off: shared storage listings may be incomplete."

object Permissions {
    fun hasAllFiles() = Environment.isExternalStorageManager()

    /** Set once the user asked for all-files access, so that a page of Android's that did nothing does not end the way there. */
    internal var askedForAllFiles by mutableStateOf(false)
        private set

    fun requestAllFiles(context: Context) {
        askedForAllFiles = true
        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + context.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { AppState.show("Open $ALL_FILES_PATH") }
        }
    }

    fun grantedTrees(context: Context): List<Uri> =
        context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }
            .filter { runCatching { android.provider.DocumentsContract.getTreeDocumentId(it) }.isSuccess }

    fun takeTree(context: Context, uri: Uri) {
        val resolver = context.contentResolver
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        try {
            resolver.takePersistableUriPermission(uri, read or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            resolver.takePersistableUriPermission(uri, read)
        }
        check(uri in grantedTrees(context))
        changes.update { it + 1 }
    }

    private val actions = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** Counts folders granted and revoked here. Changes made in Android's settings show when the app comes back. */
    internal val changes = MutableStateFlow(0)
    /** The granted folders as last read, or null. Kept, so that a page which shows them has its full height at once. */
    internal val trees = MutableStateFlow<List<Uri>?>(null)

    fun revoke(context: Context, uri: Uri) {
        val app = context.applicationContext
        actions.launch {
            withContext(Dispatchers.IO) { runCatching { releaseTree(app, uri) } }
                .onFailure { AppState.show("Could not revoke access to this folder") }
            Workspace.invalidate()
            changes.update { it + 1 }
        }
    }

    private fun releaseTree(context: Context, uri: Uri) {
        val resolver = context.contentResolver
        val held = resolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return
        val flags = grantFlags(held.isReadPermission, held.isWritePermission)
        resolver.releasePersistableUriPermission(uri, flags)
        check(resolver.persistedUriPermissions.none { it.uri == uri && (it.isReadPermission || it.isWritePermission) })
    }
}

internal fun grantFlags(read: Boolean, write: Boolean): Int =
    (if (read) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
        (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)

/** Always registered, including while the workspace is restoring after process death. */
@Composable
internal fun documentPicker(): (String) -> Unit {
    val app = LocalContext.current.applicationContext
    var owner by rememberSaveable { mutableStateOf<String?>(null) }
    var result by rememberSaveable { mutableStateOf<Uri?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        result = uri
        if (uri == null) owner = null
    }
    LaunchedEffect(owner, result) {
        val uri = result ?: return@LaunchedEffect
        val tabId = owner ?: return@LaunchedEffect
        val location = withContext(Dispatchers.IO) {
            runCatching {
                val root = DocumentFileSystem.rootOf(uri)
                Permissions.takeTree(app, uri)
                root
            }.getOrNull()
        }
        val ws = Workspace.state.first { it.activeTab != null }
        when {
            location == null -> AppState.show("Could not keep access to this folder. Choose a provider that supports persistent access.")
            ws.tab(tabId) == null -> AppState.show("Folder access saved. The original tab is no longer open.")
            else -> {
                Workspace.navigate(tabId, location)
                AppState.leaveSettings()
                Workspace.refreshShowing(null)
            }
        }
        owner = null
        result = null
    }
    return { id ->
        if (owner == null) {
            owner = id
            runCatching { launcher.launch(null) }.onFailure {
                owner = null
                AppState.show("Could not open the document folder picker")
            }
        }
    }
}
