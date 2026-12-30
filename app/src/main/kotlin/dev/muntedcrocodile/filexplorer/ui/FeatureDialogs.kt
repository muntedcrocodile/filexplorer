// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import dev.muntedcrocodile.filexplorer.workspace.Workspace

/** Entry points into feature packages that are wired after their integration. */
object FeatureDialogs {
    @Composable
    fun CompressDialog(req: DialogRequest.Compress, close: () -> Unit) {
        dev.muntedcrocodile.filexplorer.archive.CreateArchiveDialog(req.items.map { it.location }, req.dir, close, tabId = req.tabId) {
            close(); AppState.clearSelection(req.tabId); AppState.show("Archive job started (see Jobs)")
        }
    }

    @Composable
    fun ExtractDialog(req: DialogRequest.Extract, close: () -> Unit) {
        dev.muntedcrocodile.filexplorer.archive.ExtractDialog(req.archive, req.members, req.dir, close, tabId = req.tabId) {
            close()
            // Only the selection bar names members. Extracting a whole archive from Details leaves the selection alone.
            if (req.members != null) req.tabId?.let(AppState::clearSelection)
            AppState.show("Extract job started (see Jobs)")
        }
    }

    @Composable
    fun ArchiveCopyDialog(req: DialogRequest.ArchiveCopy, close: () -> Unit) {
        dev.muntedcrocodile.filexplorer.archive.StagingConsentDialog(req.request, onReady = {
            if (AppState.dialog === req && Workspace.current(req.ticket)) {
                close()
                Workspace.navigate(req.tabId, req.target)
            } else close()
        }, onDismiss = close, canSubmit = { Workspace.current(req.ticket) })
    }

    @Composable
    fun ArchivePasswordDialog(req: DialogRequest.ArchivePassword, close: () -> Unit) {
        dev.muntedcrocodile.filexplorer.archive.ArchivePasswordDialog(req.container, req.wrong, close, tabId = req.tabId,
            canSubmit = { mayStorePassword(Workspace, req) }) {
            close()
            req.retry?.invoke() ?: dev.muntedcrocodile.filexplorer.workspace.Workspace.refresh(req.tabId)
        }
    }
}
