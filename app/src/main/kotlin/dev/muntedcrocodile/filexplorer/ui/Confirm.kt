// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.ops.ChecksumJob
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings

/** What to ask before something is done that cannot be undone. [action] names the button that does it. */
internal data class Confirmation(val title: String, val text: String?, val action: String)

/** [size] is what the removal frees, as shown. */
internal fun removeLinuxQuestion(size: String) = Confirmation("Remove the Linux system?",
    "Files in your home folder stay, also your settings and the command history. Everything else in Linux is deleted, " +
        "including programs you added. This frees $size. The next Linux terminal sets up a new system.", "Remove")

/** Null when saving [settings] as [name] loses nothing. */
internal fun replacePresetQuestion(presets: Map<String, ViewSettings>, name: String, settings: ViewSettings): Confirmation? =
    if (presets[name].let { it == null || it == settings }) null
    else Confirmation("Replace preset \"${visibleName(name)}\"?", null, "Replace")

internal fun deletePresetQuestion(name: String) = Confirmation("Delete preset \"${visibleName(name)}\"?", null, "Delete")

internal fun revokeQuestion(folder: String) = Confirmation("Revoke access to \"${visibleName(folder)}\"?",
    "Tabs and bookmarks there stop working until you add it again.", "Revoke")

/** Null when no finished job has a checksum or a failure that the user may still want to read. */
internal fun clearFinishedQuestion(jobs: List<JobSnapshot>): Confirmation? = jobs.any {
    when (it.status) {
        JobStatus.FAILED, JobStatus.COMPLETED_WITH_ISSUES -> true
        JobStatus.COMPLETED, JobStatus.CANCELLED -> it.failedItems > 0 || (it.kind == ChecksumJob.kind && it.results.isNotEmpty())
        else -> false
    }
}.let { if (it) Confirmation("Clear finished jobs?", "Their results are deleted; files are not affected.", "Clear") else null }

/**
 * Asks [question]. An answer given before the user can have read it is ignored, also the second half of a double tap.
 * Questions are told apart by [asked].
 */
@Composable
internal fun QuestionDialog(
    question: Confirmation, onCancel: () -> Unit, onConfirm: () -> Unit, asked: Any = remember(question) { Any() },
    titleSize: TextUnit = 14.sp, color: Color = Color.Unspecified,
    body: (@Composable ColumnScope.() -> Unit)? = question.text?.let { { Text(it, fontSize = 12.sp) } },
) {
    val answers = remember { PromptGuard<Any>() }
    val cancel: () -> Unit = { answers.answer(asked, onCancel) }
    AppDialog(onDismissRequest = cancel, title = { ReadInFront(answers, asked); Text(question.title, fontSize = titleSize) },
        text = body?.let { { DialogBody(content = it) } },
        confirmButton = { TextButton({ answers.answer(asked, onConfirm) }) { Text(question.action, color = color) } },
        dismissButton = { TextButton(cancel) { Text("Cancel") } })
}

/** The dialogs of archives and servers. [content] scrolls, so that a fingerprint and the warning under it can be read in full at any font size. */
@Composable
internal fun PanelDialog(
    title: String, onDismiss: () -> Unit, confirm: @Composable () -> Unit, dismiss: @Composable () -> Unit,
    shape: Shape = AlertDialogDefaults.shape, properties: DialogProperties = DialogProperties(), content: @Composable ColumnScope.() -> Unit,
) = AppDialog(onDismiss, confirm, dismiss, title = { Text(title, style = MaterialTheme.typography.titleMedium) },
    text = { DialogBody { Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = content) } },
    shape = shape, containerColor = Fx.panel, properties = properties)

/** Asks before something is lost. [onClose] runs for both answers, before [onConfirm]. */
@Composable
internal fun ConfirmDialog(question: Confirmation, onClose: () -> Unit, onConfirm: () -> Unit) =
    QuestionDialog(question, onClose, { onClose(); onConfirm() }, color = Fx.dangerText)

/** Asks before the access the user gave to the document folder [tree] is revoked. */
@Composable
internal fun RevokeDialog(tree: Uri, onClose: () -> Unit) {
    val context = LocalContext.current
    ConfirmDialog(revokeQuestion(Uri.decode(tree.lastPathSegment ?: tree.toString())), onClose) { Permissions.revoke(context, tree) }
}
