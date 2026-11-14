// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/** Entry points into feature packages that are wired after their integration. */
object FeatureDialogs {
    @Composable
    fun CompressDialog(req: DialogRequest.Compress, close: () -> Unit) {
        AlertDialog(onDismissRequest = close, confirmButton = { TextButton(close) { Text("OK") } },
            title = { Text("Compress") }, text = { Text("Archive creation is being integrated.") })
    }

    @Composable
    fun ExtractDialog(req: DialogRequest.Extract, close: () -> Unit) {
        AlertDialog(onDismissRequest = close, confirmButton = { TextButton(close) { Text("OK") } },
            title = { Text("Extract") }, text = { Text("Archive extraction is being integrated.") })
    }
}
