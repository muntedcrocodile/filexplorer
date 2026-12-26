// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.ops.ChecksumJob
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings

/** What to ask before something is removed or replaced for good. [action] names the button that does it. */
internal data class Confirmation(val title: String, val text: String?, val action: String)

/** [size] is what the removal frees, as shown. */
internal fun removeLinuxQuestion(size: String) = Confirmation("Remove the Linux system?",
    "This deletes the system of the Linux terminal and every program you installed in it, and frees $size. " +
        "Your home folder with your settings and the command history stays. The next Linux terminal sets up a new system.", "Remove")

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

/** Asks [question]. [onClose] runs for both answers, before [onConfirm]. The second half of a double tap answers nothing. */
@Composable
internal fun ConfirmDialog(question: Confirmation, onClose: () -> Unit, onConfirm: () -> Unit) {
    val asked = remember(question) { Any() }
    val answers = remember { PromptGuard<Any>() }
    val cancel: () -> Unit = { answers.answer(asked, onClose) }
    AppDialog(onDismissRequest = cancel, title = { ReadInFront(answers, asked); Text(question.title, fontSize = 14.sp) },
        text = question.text?.let { { DialogBody { Text(it, fontSize = 12.sp) } } },
        confirmButton = { TextButton({ answers.answer(asked) { onClose(); onConfirm() } }) { Text(question.action, color = Fx.dangerText) } },
        dismissButton = { TextButton(cancel) { Text("Cancel") } })
}

/** Asks before the access the user gave to the document folder [tree] is revoked. */
@Composable
internal fun RevokeDialog(tree: Uri, onClose: () -> Unit) {
    val context = LocalContext.current
    ConfirmDialog(revokeQuestion(Uri.decode(tree.lastPathSegment ?: tree.toString())), onClose) { Permissions.revoke(context, tree) }
}
