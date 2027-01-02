// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.muntedcrocodile.filexplorer.remote.Ssh
import dev.muntedcrocodile.filexplorer.ui.PanelDialog
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.ui.CheckRow
import dev.muntedcrocodile.filexplorer.ui.ChoiceRow
import dev.muntedcrocodile.filexplorer.ui.Fx
import dev.muntedcrocodile.filexplorer.ui.PromptGuard
import dev.muntedcrocodile.filexplorer.ui.ReadInFront
import dev.muntedcrocodile.filexplorer.ui.ShieldTapsBehind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// --- shared bits ---------------------------------------------------------------

@Composable
private fun ArchiveDialog(
    title: String, onDismiss: () -> Unit, confirm: @Composable () -> Unit, dismiss: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit,
) = PanelDialog(title, onDismiss, confirm, dismiss, RoundedCornerShape(6.dp), content = content)

@Composable
private fun Line(text: String, color: Color = Fx.fg) = Text(text, style = MaterialTheme.typography.bodyMedium, color = color)

@Composable
private fun Muted(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = Fx.muted)

@Composable
private fun Error(text: String) = Text(visibleText(text), style = MaterialTheme.typography.bodyMedium, color = Fx.danger)

@Composable
private fun Action(label: String, enabled: Boolean = true, onClick: () -> Unit) =
    TextButton(onClick = onClick, enabled = enabled) { Text(label, color = if (enabled) Fx.focus else Fx.muted) }

@Composable
private fun Field(
    value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier.fillMaxWidth(),
    password: Boolean = false, number: Boolean = false,
) = OutlinedTextField(
    value = value, onValueChange = onChange, singleLine = true, modifier = modifier,
    label = { Text(label, style = MaterialTheme.typography.labelMedium) },
    textStyle = MaterialTheme.typography.bodyMedium,
    visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
    keyboardOptions = KeyboardOptions(keyboardType = when { password -> KeyboardType.Password; number -> KeyboardType.Number; else -> KeyboardType.Text }),
)

@Composable
private fun Choice(selected: Boolean, label: String, onClick: () -> Unit) {
    ChoiceRow(selected, onClick, Modifier.fillMaxWidth()) { Text(label, style = MaterialTheme.typography.bodyMedium, color = Fx.fg) }
}

@Composable
private fun Toggle(checked: Boolean, label: String, onChange: (Boolean) -> Unit) {
    CheckRow(checked, onChange, Modifier.fillMaxWidth()) { Text(label, style = MaterialTheme.typography.bodyMedium, color = Fx.fg) }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        label, style = MaterialTheme.typography.labelLarge, color = if (selected) Fx.focus else Fx.fg,
        modifier = Modifier
            .background(if (selected) Fx.selection else Color.Transparent, RoundedCornerShape(4.dp))
            .border(1.dp, if (selected) Fx.focus else Fx.border, RoundedCornerShape(4.dp))
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/** Reads an archive for a dialog with what the tab [id] may use. */
private suspend fun <T> inTab(id: String?, block: suspend () -> T): T = withContext(Dispatchers.IO) {
    if (id != null) ArchivePasswords.withTab(id, block)
    else withContext(Stopping.with(currentCoroutineContext()[Job])) { block() }
}

private fun messageOf(e: Throwable): String = (e as? FsException)?.userMessage ?: Ssh.lostText(e) ?: e.message ?: e.javaClass.simpleName

// --- password ------------------------------------------------------------------

/**
 * Asks for the password of [container] (from [PasswordNeeded.container]) and keeps it in memory for
 * browsing. Call [onSubmitted] to retry the failed listing or open. When [canSubmit] is false at
 * submission (the tab closed or moved on), nothing is stored and the dialog is dismissed.
 */
@Composable
fun ArchivePasswordDialog(
    container: Location, wrongPassword: Boolean, onDismiss: () -> Unit,
    tabId: String? = dev.muntedcrocodile.filexplorer.workspace.Workspace.state.value.active,
    canSubmit: () -> Boolean = { true }, onSubmitted: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    ArchiveDialog(
        title = "Password for ${visibleName(container.name)}",
        onDismiss = onDismiss,
        confirm = {
            Action("Open", enabled = password.isNotEmpty()) {
                if (!canSubmit()) {
                    password = ""
                    onDismiss()
                    return@Action
                }
                password.toCharArray().usePassword { ArchivePasswords.set(container, it!!, tabId) }
                password = ""
                onSubmitted()
            }
        },
        dismiss = { Action("Cancel", onClick = onDismiss) },
    ) {
        ShieldTapsBehind()
        if (wrongPassword) Error("That password is wrong. Try again.")
        Field(password, { password = it }, "Password", password = true)
        Muted("Kept in memory for up to five minutes.")
    }
}

/** Mount once alongside existing dialogs. Answers resume only the waiting
 * job identified by the prompt. No secret enters saved UI state.
 */
@Composable
fun ArchiveJobPasswordHost() {
    val waiting by ArchivePasswords.prompts.collectAsState()
    val prompt = waiting.firstOrNull() ?: return
    var password by remember(prompt) { mutableStateOf("") }
    val answers = remember { PromptGuard<ArchivePasswords.Prompt>() }
    fun cancel() {
        answers.answer(prompt) {
            password = ""
            prompt.cancel()
        }
    }
    ArchiveDialog(
        title = "Password for " + visibleName(prompt.container.name),
        onDismiss = ::cancel,
        confirm = {
            Action("Resume", enabled = password.isNotEmpty()) {
                answers.answer(prompt) {
                    prompt.submit(password.toCharArray())
                    password = ""
                }
            }
        },
        dismiss = { Action("Cancel job", onClick = ::cancel) },
    ) {
        ReadInFront(answers, prompt)
        Muted("An unfinished job needs this password to continue.")
        if (prompt.wrong) Error("That password is wrong. Try again.")
        Field(password, { password = it }, "Password", password = true)
    }
}

// --- staging consent -------------------------------------------------------------

/**
 * Discloses and, once the user agrees, performs the local copy described by [request]
 * (from [ArchiveStaging.needed] or [ArchiveErrors.stagingNeeded]). When nested archives need
 * further copies, each is asked for in turn. When the archive around it needs a password first, it is asked
 * for too, and stored if [canSubmit] is still true. [onReady] is called when the archive can be opened.
 */
@Composable
fun StagingConsentDialog(
    request: ArchiveStaging.Request, onReady: () -> Unit, onDismiss: () -> Unit, canSubmit: () -> Boolean = { true },
) {
    var current by remember { mutableStateOf(request) }
    var copied by remember { mutableStateOf(0L) }
    val submission = rememberSubmission()
    val copying = submission.busy
    // The names in a ZIP can be listed without its password, so this can be the first read that needs it.
    var locked by remember { mutableStateOf<PasswordNeeded?>(null) }
    val tab = request.owner?.takeIf { it.startsWith("tab:") }?.removePrefix("tab:")
    // Cancel takes the place of the copy button while copying, and the next copy's button takes it back.
    val asked = remember(current, copying) { Any() }
    val answers = remember { PromptGuard<Any>() }
    fun cancel() { answers.answer(asked) {
        submission.cancel { ArchiveStaging.doneCopying(tab, submission.work); onDismiss() }
    } }
    /** Null until it is known. */
    val decrypted by produceState<Boolean?>(null, current) {
        value = null
        value = inTab(tab) { runCatching { ArchiveStaging.decrypted(current.container) }.getOrNull() }
    }

    fun start() {
        copied = 0
        submission.launch {
            try {
                val next = inTab(tab) {
                    ArchiveStaging.stage(current) { c, _ -> copied = c }
                    // An inner archive may need its own copy next.
                    ArchiveStaging.needed(Location.Archive(request.container, ""))?.takeIf { it.container != current.container }
                }
                submission.stop()
                if (next == null) onReady() else current = next
            } catch (e: FsException) {
                locked = ArchiveErrors.passwordNeeded(e)?.takeIf { tab != null } ?: throw e
                submission.stop()
            }
        }
    }

    locked?.let { needed ->
        ArchivePasswordDialog(needed.container, needed.wrongPassword, { locked = null }, tab, canSubmit) {
            locked = null
            start()
        }
        return
    }
    ArchiveDialog(
        title = "Copy ${visibleName(current.name)} to open it?",
        onDismiss = ::cancel,
        confirm = { if (!copying) Action(if (submission.error != null) "Try again" else "Copy and open") { answers.answer(asked) { start() } } },
        dismiss = { Action("Cancel", onClick = ::cancel) },
    ) {
        ReadInFront(answers, asked)
        Line("This archive can't be read where it is. FileXplorer needs to copy it into its own storage first.")
        Line("Size: ${current.sizeBytes?.let { formatBytes(it) } ?: "unknown"}")
        Muted("From: ${visibleName(current.source)}")
        copyNote(current, decrypted)?.let { Muted(it) }
        if (copying) {
            val total = current.sizeBytes
            if (total != null && total > 0) {
                LinearProgressIndicator(progress = { (copied.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(), color = Fx.focus, trackColor = Fx.border)
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Fx.focus, trackColor = Fx.border)
            }
            Muted("Copied ${formatBytes(copied)}")
        }
        submission.error?.let { Error(it) }
    }
}

/** How long the copy is kept. [decrypted] is null while that isn't known. */
internal fun copyNote(request: ArchiveStaging.Request, decrypted: Boolean?): String? = when {
    request.ticket != null -> "This storage cannot confirm changes. A new request will require a fresh copy."
    decrypted == null -> null
    decrypted -> "The copy is removed when you leave this archive."
    else -> "The copy is cached while the original is unchanged."
}

// --- submitting ----------------------------------------------------------------

/**
 * The work behind a dialog's confirm button. Cancel stops it until the job goes to the queue,
 * which may accept a job even when its submitter is cancelled. From then on the dialog stays
 * until the job is saved or refused, so nothing starts after a Cancel. Main thread only.
 */
internal class Submission(private val scope: CoroutineScope) {
    var work: Job? = null
        private set
    var committing by mutableStateOf(false)
        private set
    /** From [launch] on. It ends with a failure, a cancelled work or [stop], but not with success, so that no job is started twice. */
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun launch(block: suspend () -> Unit) {
        error = null
        busy = true
        work = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                stop()                  // also when the work was cancelled below, and the dialog is still open
                throw e
            } catch (e: Throwable) {
                stop(messageOf(e))
            }
        }
    }

    /** Lets the user confirm again, and shows [problem]. */
    fun stop(problem: String? = null) {
        error = problem
        busy = false
    }

    fun cancel(onDismiss: () -> Unit) {
        if (committing) return
        work?.cancel()
        onDismiss()
    }

    /** Reports the job through [onStarted] even if the dialog goes away meanwhile. */
    suspend fun commit(onStarted: (jobId: String) -> Unit, submit: suspend () -> String) {
        currentCoroutineContext().ensureActive()
        committing = true
        try {
            withContext(NonCancellable) { onStarted(submit()) }
        } finally {
            committing = false
        }
    }
}

@Composable
private fun rememberSubmission(): Submission {
    val scope = rememberCoroutineScope()
    return remember { Submission(scope) }
}

private fun nameProblem(name: String): String? = try { validateName(name); null } catch (e: FsException) { e.userMessage }

/** The same words as the job itself uses, before it starts. */
internal fun overLimit(total: Long, maxBytes: Long): String? = if (total <= maxBytes) null else
    "This archive expands to ${formatBytes(total)}, more than the limit of ${formatBytes(maxBytes)}. Raise the limit to extract it."

// --- extract -------------------------------------------------------------------

/**
 * Starts an extraction job. [archive] is the archive root (or the container file); [members] are
 * archive paths to extract (null = everything); [defaultDestination] is the directory holding the
 * archive (or where the user is). Offers a new directory named after the archive, or extracting
 * directly into the destination. When a containing archive must be copied first (a nested archive
 * on storage that cannot confirm changes), each copy is approved and made in turn in [tabId]'s
 * scope, and the job receives every approval.
 */
@Composable
fun ExtractDialog(
    archive: Location, members: List<String>?, defaultDestination: Location,
    onDismiss: () -> Unit, tabId: String? = null, onStarted: (jobId: String) -> Unit,
) {
    val container = containerOf(archive)
    var info by remember { mutableStateOf<ArchiveInfo?>(null) }
    var staging by remember { mutableStateOf<ArchiveStaging.Request?>(null) }
    var approved by remember { mutableStateOf(emptyList<ArchiveStaging.Request>()) }
    var copied by remember { mutableStateOf<Long?>(null) }
    var needsPassword by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var newDir by remember { mutableStateOf(true) }
    var dirName by remember { mutableStateOf(ArchiveFormat.baseName(container.name)) }
    var password by remember { mutableStateOf("") }
    var maxGiB by remember { mutableStateOf((ExtractJob.DEFAULT_MAX_BYTES shr 30).toString()) }
    var maxItems by remember { mutableStateOf(ExtractJob.DEFAULT_MAX_ENTRIES.toString()) }
    val submission = rememberSubmission()

    suspend fun probe() {
        val outcome = inTab(tabId) {
            runCatching {
                val copy = ArchiveStaging.needed(archive)
                copy to (if (copy == null) ArchiveFileSystem.info(archive) else null)
            }
        }
        outcome.onSuccess { (copy, summary) -> staging = copy; info = summary }.onFailure { e ->
            if (ArchiveErrors.passwordNeeded(e) != null) needsPassword = true
            else ArchiveErrors.stagingNeeded(e)?.let { staging = it } ?: run { loadError = messageOf(e) }
        }
        loading = false
    }
    LaunchedEffect(archive) { probe() }
    val showPassword = needsPassword || info?.encrypted == true || staging != null
    // A containing archive is copied here, after its own approval; only then can the next copy be named.
    val outerCopy = staging?.takeIf { it.container != container }
    // The same button approves each copy in turn, then starts the extraction.
    val asked = remember(staging) { Any() }
    val answers = remember { PromptGuard<Any>() }

    fun copyOuter(request: ArchiveStaging.Request) {
        copied = 0
        submission.launch {
            try {
                inTab(tabId) { ArchiveStaging.stage(request) { c, _ -> copied = c } }
                approved = approved + request
                loading = true
                probe()
                submission.stop(if (staging?.container == request.container) "Could not prepare " + request.name else null)
            } finally {
                copied = null
            }
        }
    }

    fun start() {
        val gib = maxGiB.trim().toLongOrNull()
        val items = maxItems.trim().toIntOrNull()
        if (gib == null || gib !in 1..(Long.MAX_VALUE shr 30) || items == null || items <= 0) return submission.stop("Limits must be positive whole numbers")
        if (members == null) info?.let { overLimit(it.totalSize, gib shl 30) }?.let { return submission.stop(it) }
        if (newDir) nameProblem(dirName.trim())?.let { return submission.stop(it) }
        outerCopy?.let { return copyOuter(it) }
        if ((needsPassword || info?.encrypted == true) && password.isEmpty()) return submission.stop("Enter the archive password")
        submission.launch {
            val ref = password.takeIf { it.isNotEmpty() }?.toCharArray().usePassword { pw ->
                if (pw != null && staging == null && !inTab(tabId) { ArchiveFileSystem.checkPassword(archive, pw) }) {
                    return@launch submission.stop("That password is wrong")
                }
                pw?.let { ArchivePasswords.remember(it) }
            }
            password = ""
            val spec = ExtractJob.spec(
                archive = archive, members = members, destination = defaultDestination,
                newDirectory = if (newDir) dirName.trim() else null, passwordRef = ref,
                maxBytes = gib shl 30, maxEntries = items, copyRequest = staging, copyRequests = approved,
            )
            submission.commit(onStarted) {
                ExtractJob.submit(archive, spec, tabId).also { ArchiveStaging.doneCopying(tabId) } // the job has them now
            }
        }
    }

    ArchiveDialog(
        title = "Extract ${visibleName(container.name)}",
        onDismiss = { submission.cancel { ArchiveStaging.doneCopying(tabId, submission.work); onDismiss() } },
        confirm = {
            Action(when { outerCopy != null -> "Copy " + visibleName(outerCopy.name); staging != null -> "Copy and extract"; else -> "Extract" },
                enabled = !loading && !submission.busy && loadError == null) { answers.answer(asked) { start() } }
        },
        dismiss = { Action("Cancel", enabled = !submission.committing) { submission.cancel(onDismiss) } },
    ) {
        ReadInFront(answers, asked)
        when {
            loading -> Muted("Reading archive…")
            loadError != null -> Error(loadError!!)
            else -> {
                val what = when {
                    members != null -> "${members.size} selected item${if (members.size == 1) "" else "s"}"
                    info != null -> "All ${info!!.memberCount} items (${formatBytes(info!!.totalSize)})"
                    else -> "All items"
                }
                Line("${info?.format?.label ?: ""} $what".trim())
                info?.unsafeMembers?.takeIf { it > 0 }?.let { Muted("$it item(s) with unsafe names will be left out.") }
                copied?.let { Muted("Copied " + formatBytes(it)) }
                staging?.let {
                    Line("${visibleName(it.source)} will first be copied into app storage (${it.sizeBytes?.let(::formatBytes) ?: "size unknown"}).", Fx.warn)
                }
            }
        }
        Muted("Destination: ${visibleName(defaultDestination.display)}")
        Choice(newDir, "Into a new directory") { newDir = true }
        if (newDir) Field(dirName, { dirName = it }, "Directory name")
        Choice(!newDir, "Directly here") { newDir = false }
        if (showPassword) {
            Field(password, { password = it }, if (staging != null && !needsPassword) "Password (if it has one)" else "Password", password = true)
        }
        Muted("Stop if the contents are larger than, or have more items than:")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(maxGiB, { maxGiB = it }, "GiB", Modifier.width(96.dp), number = true)
            Field(maxItems, { maxItems = it }, "Items", Modifier.width(140.dp), number = true)
        }
        submission.error?.let { Error(it) }
    }
}

// --- create --------------------------------------------------------------------

/** Starts a job creating an archive of [sources], chosen in the tab [tabId], in [destinationDir]. */
@Composable
fun CreateArchiveDialog(
    sources: List<Location>, destinationDir: Location, onDismiss: () -> Unit,
    tabId: String? = null, onStarted: (String) -> Unit,
) {
    val defaultBase = if (sources.size == 1) sources[0].name else destinationDir.name.takeIf { it != "/" && it.isNotEmpty() } ?: "archive"
    var format by remember { mutableStateOf(ArchiveFormat.ZIP) }
    var name by remember { mutableStateOf(defaultBase + ArchiveFormat.ZIP.extension) }
    var encrypt by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val submission = rememberSubmission()

    fun choose(f: ArchiveFormat) {
        val base = if (ArchiveFormat.byName(name) != null) ArchiveFormat.baseName(name) else name
        name = base + f.extension
        format = f
        if (f != ArchiveFormat.ZIP) encrypt = false
    }

    fun start() {
        val finalName = name.trim()
        nameProblem(finalName)?.let { return submission.stop(it) }
        if (encrypt && password.isEmpty()) return submission.stop("Enter a password")
        if (encrypt && password != confirm) return submission.stop("The passwords do not match")
        submission.launch {
            val ref = if (encrypt) password.toCharArray().usePassword { ArchivePasswords.remember(it!!) } else null
            password = ""
            confirm = ""
            val spec = CreateJob.spec(sources, destinationDir, finalName, format, ref)
            submission.commit(onStarted) { CreateJob.submit(spec, tabId) }
        }
    }

    ArchiveDialog(
        title = "Create archive",
        onDismiss = { submission.cancel(onDismiss) },
        confirm = { Action("Create", enabled = !submission.busy) { start() } },
        dismiss = { Action("Cancel", enabled = !submission.committing) { submission.cancel(onDismiss) } },
    ) {
        Line(if (sources.size == 1) visibleName(sources[0].name) else "${sources.size} items")
        Muted("In: ${visibleName(destinationDir.display)}")
        Field(name, { name = it }, "File name")
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ArchiveFormat.creatable.forEach { f -> Chip(f.label, f == format) { choose(f) } }
        }
        if (format == ArchiveFormat.ZIP) {
            Toggle(encrypt, "Protect with a password (AES-256)") { encrypt = it }
            if (encrypt) {
                Field(password, { password = it }, "Password", password = true)
                Field(confirm, { confirm = it }, "Repeat password", password = true)
                Muted("File names stay visible; file contents are encrypted. The password is not saved.")
            }
        }
        Muted("Links are stored as links. Devices, FIFOs and sockets are left out.")
        submission.error?.let { Error(it) }
    }
}
