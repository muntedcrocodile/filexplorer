// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.muntedcrocodile.filexplorer.ui.AppDialog
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.ui.CheckRow
import dev.muntedcrocodile.filexplorer.ui.DialogBody
import dev.muntedcrocodile.filexplorer.ui.Fx
import dev.muntedcrocodile.filexplorer.ui.Overlay
import dev.muntedcrocodile.filexplorer.ui.PromptGuard
import dev.muntedcrocodile.filexplorer.ui.ReadInFront
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs one attempt at a time for the screen; use from the main thread. Cancelling closes the attempt's
 * sockets through [withRemoteCancellation]. A name lookup cannot be interrupted, so the attempt may still
 * end later: its result is dropped, and the closed sockets keep it from connecting.
 */
internal class LatestAttempt(private val scope: CoroutineScope) {
    private var current: Job? = null

    /** Replaces an attempt that is still running. [finished] is only called for the newest, uncancelled one. */
    fun <T> start(work: suspend () -> T, finished: (Result<T>) -> Unit) {
        cancel()
        val next = scope.launch(start = CoroutineStart.LAZY) {
            val result = runCatching { work() }
            if (current !== coroutineContext.job || !isActive) return@launch
            current = null
            finished(result)
        }
        current = next
        next.start()
    }

    fun cancel() {
        val running = current ?: return
        current = null
        running.cancel()
    }
}

/** A failure to show above the list. [retryId] is the connection that Retry opens again. */
internal data class ConnectionProblem(val text: String, val retryId: String? = null)

/** What to say when [c] did not open, or null after the user's own cancel. */
internal fun openProblem(c: Connection, error: Throwable): ConnectionProblem? = when {
    isSignInCancelled(error) -> null
    error is FsException -> ConnectionProblem("${c.label}: ${error.userMessage}", c.id)
    error is CancellationException -> ConnectionProblem("${c.label}: The connection was interrupted. Try again.", c.id)
    else -> ConnectionProblem("${c.label}: Could not connect. Check the connection's settings and try again.", c.id)
}

/** Our own checks and errors explain themselves. Anything else gets [fallback], not a system message. */
internal fun formProblem(error: Throwable, fallback: String): String = when (error) {
    is CancellationException -> fallback
    is FsException -> error.userMessage
    is IllegalArgumentException, is IllegalStateException -> error.message ?: fallback
    else -> fallback
}

/** Only the settings outlive the activity. Typed credentials and unchecked text stay in ConnectionEditor. */
internal class ConnectionForm(val initial: Connection, val isNew: Boolean, val direct: Boolean = false) {
    val settings = mutableStateOf(initial)
    val port = mutableStateOf(if (isNew) "" else initial.port.toString())
}

/** The certificate field of an editor. [settings] gets its text only once it is a certificate, or empty. */
internal class CertificateField(private val settings: MutableState<Connection>) {
    var text by mutableStateOf(settings.value.caCertificatePem)
        private set
    /** Whether [settings] holds what the field shows. */
    var checked by mutableStateOf(true)
        private set

    fun change(new: String) {
        text = new
        val pem = runCatching { normalizeCa(new) }.getOrNull()
        checked = pem != null
        if (pem != null) settings.value = settings.value.copy(caCertificatePem = pem)
    }
}

/** The connection that Save would store for the form's fields. */
internal fun formConnection(c: Connection, port: String): Connection = c.copy(
    port = port.trim().toIntOrNull() ?: c.protocol.defaultPort,
    label = c.label.ifBlank { c.host }.trim(), host = c.host.trim(),
)

/** Whether leaving the editor would lose something: a setting, an accepted server key or a typed secret. */
internal fun connectionFormChanged(initial: Connection, edited: Connection, typed: Secrets): Boolean =
    edited != initial || !typed.isEmpty

/** What the editor shows under "Test connection". */
internal sealed interface TestState {
    data object Idle : TestState
    data object Running : TestState
    /** Not a failure: the test was stopped or no longer applies. */
    data class Note(val text: String) : TestState
    data class Problem(val text: String) : TestState
    data class Done(val report: Remote.TestReport) : TestState
}

/** A result for settings that have changed since proves nothing, and a server key accepted for them is not kept. */
internal fun testFinished(result: Result<Remote.TestReport>, sameSettings: Boolean): TestState =
    if (!sameSettings) TestState.Note("The settings changed during the test, so its result does not apply. Test again.")
    else result.fold({ TestState.Done(it) }, {
        TestState.Problem((it as? FsException)?.userMessage ?: "Could not test the connection. Try again.")
    })

/** The settings and secrets of one test. Its result says nothing about any others. */
internal data class TestedForm(val settings: Connection, val typed: Secrets) {
    /** The form after a server key accepted in the test was put into it. */
    fun after(result: TestState): TestedForm =
        (result as? TestState.Done)?.report?.acceptedHostKey?.let { copy(settings = settings.copy(hostKey = it)) } ?: this
}

/** What to show for the form [now]: the result of a test of other settings is hidden. */
internal fun testShown(state: TestState, tested: TestedForm?, now: TestedForm): TestState = when (state) {
    is TestState.Done, is TestState.Problem -> if (tested == now) state else TestState.Idle
    else -> state
}

/** A new address or account stops a running test and clears an old result. */
internal fun testAfterEndpointChange(state: TestState): TestState = when (state) {
    TestState.Running -> TestState.Note("The test was stopped because the settings changed. Test again.")
    is TestState.Note -> state
    else -> TestState.Idle
}

/**
 * Whether two states of the form lead to the same server. What was typed to sign in stays then, also with
 * another account, share or folder. It must not reach another server.
 */
internal fun sameServer(from: Connection, fromPort: String, to: Connection, toPort: String): Boolean {
    // Compared as Save and Test use them: without spaces around the address, and with the usual port for none.
    val old = formConnection(from, fromPort)
    val new = formConnection(to, toPort)
    return old.protocol == new.protocol && old.host == new.host && old.port == new.port
}

internal fun protocolTag(p: Protocol): String = when (p) { Protocol.SFTP -> "SFTP"; Protocol.SMB -> "SMB"; Protocol.WEBDAV -> "WebDAV" }

/** [shell] is [Remote.shellAvailability]: false after the server refused a terminal. */
internal fun terminalNote(c: Connection, shell: Boolean?): String? = when {
    !c.terminalCapable -> null
    shell == false -> "Terminal not allowed by this server"
    c.tmuxSession.isNotBlank() -> "Terminal: tmux session ${c.tmuxSession}"
    else -> null
}

/** Always composed, because TalkBack may not read a live region that appears together with its text. */
@Composable
private fun Announced(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().heightIn(min = 1.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        content = content)

/**
 * Saved remote connections: open, add, edit, delete and test. Sign-in and trust questions appear
 * through [RemotePromptHost], which must be composed at the app root. With [Overlay.Connections.edit] it starts with the
 * settings of that connection, and leaving them closes the screen; if it is gone, the list shows.
 */
@Composable
fun ConnectionsScreen(screen: Overlay.Connections, onOpen: (Location.Remote) -> Unit, onClose: () -> Unit) {
    val storageProblem by Remote.store.problem.collectAsState()
    val connections by Remote.store.connections.collectAsState()
    var editing by screen.editing
    var deleting by remember { mutableStateOf<Connection?>(null) }
    var opening by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<ConnectionProblem?>(null) }
    val scope = rememberCoroutineScope()
    val attempt = remember(scope) { LatestAttempt(scope) }

    fun stopOpening() {
        attempt.cancel()
        opening = null
    }
    fun open(c: Connection) {
        problem = null
        opening = c.id
        attempt.start({ withContext(Dispatchers.IO) { withRemoteCancellation { Remote.startLocation(c.id) } } }) { result ->
            opening = null
            result.onSuccess { onOpen(it) }.onFailure { problem = openProblem(c, it) }
        }
    }
    // A connection that opened behind the editor would close it and lose what was typed.
    fun edit(c: Connection, isNew: Boolean = false) {
        stopOpening()
        problem = null
        editing = ConnectionForm(c, isNew)
    }

    editing?.let { form ->
        ConnectionEditor(form, onDone = { if (form.direct) onClose() else editing = null })
        return
    }
    BackHandler(onBack = onClose)

    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        Row(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close", tint = Fx.fg) }
            Text("Connections", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f).semantics { heading() })
            TextButton(onClick = {
                edit(Connection(id = Remote.store.newId(), protocol = Protocol.SFTP, label = "", host = ""), isNew = true)
            }) {
                Icon(Icons.Filled.Add, null, Modifier.size(16.dp)); Spacer(Modifier.size(4.dp)); Text("Add")
            }
        }
        HorizontalDivider(color = Fx.border)
        storageProblem?.let {
            Text(it, color = Fx.danger, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth().background(Fx.panel2).semantics { liveRegion = LiveRegionMode.Polite }.padding(12.dp))
        }
        Announced {
            problem?.let {
                Text(visibleText(it.text), color = Fx.danger, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth().background(Fx.panel2).padding(12.dp))
            }
        }
        problem?.let { shown ->
            Row(Modifier.fillMaxWidth().background(Fx.panel2), horizontalArrangement = Arrangement.End) {
                connections.firstOrNull { it.id == shown.retryId }?.let { c -> TextButton(onClick = { open(c) }) { Text("Retry") } }
                TextButton(onClick = { problem = null }) { Text("Dismiss") }
            }
        }
        if (connections.isEmpty()) {
            // An unreadable list is not an empty one. The storage message above says what happened.
            if (storageProblem == null) Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text("No saved connections yet.\nUse Add to connect to an SSH/SFTP server, a Windows file share (SMB) or a WebDAV folder.",
                    color = Fx.muted, style = MaterialTheme.typography.bodyMedium)
            }
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(connections.sortedBy { it.label.lowercase() }, key = { it.id }) { c ->
                val connecting = opening == c.id
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !connecting, onClickLabel = "Connect") { open(c) }
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ProtocolTag(c.protocol)
                    Spacer(Modifier.size(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(c.label, style = MaterialTheme.typography.bodyLarge)
                        Text(visibleName(c.address), style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                        terminalNote(c, Remote.shellAvailability(c.id))?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                        }
                        if (connecting) Text("Connecting…", style = MaterialTheme.typography.bodySmall, color = Fx.focus)
                    }
                    if (connecting) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Fx.focus)
                        TextButton(onClick = { stopOpening() }) { Text("Cancel") }
                    } else {
                        IconButton(onClick = { edit(c) }) { Icon(Icons.Filled.Edit, "Edit ${c.label}", tint = Fx.muted) }
                        IconButton(onClick = { deleting = c }) { Icon(Icons.Filled.Delete, "Delete ${c.label}", tint = Fx.muted) }
                    }
                }
                HorizontalDivider(color = Fx.rowLine)
            }
        }
    }

    deleting?.let { c ->
        val answers = remember { PromptGuard<Connection>() }
        AppDialog(
            onDismissRequest = { deleting = null },
            title = { ReadInFront(answers, c); Text("Delete \"${c.label}\"?", style = MaterialTheme.typography.titleMedium) },
            text = { DialogBody { Text("This removes the saved connection and any password or key saved for it on this device. Files on the server are not touched.",
                style = MaterialTheme.typography.bodyMedium) } },
            confirmButton = { TextButton(onClick = { answers.answer(c) {
                deleting = null
                if (problem?.retryId == c.id) problem = null
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { Remote.store.delete(c.id) } }
                        .onFailure { problem = ConnectionProblem("Could not delete the saved connection. Check device storage.") }
                }
            } }) { Text("Delete", color = Fx.danger) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
            containerColor = Fx.panel,
        )
    }
}

@Composable
private fun ProtocolTag(p: Protocol) {
    Text(protocolTag(p), style = MaterialTheme.typography.labelMedium, color = Fx.focus,
        modifier = Modifier.border(1.dp, Fx.border, MaterialTheme.shapes.extraSmall).padding(horizontal = 6.dp, vertical = 2.dp))
}

@Composable
private fun Field(
    label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier,
    hint: String? = null, secret: Boolean = false, multiline: Boolean = false, number: Boolean = false,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) },
        placeholder = hint?.let { { Text(it, color = Fx.muted) } },
        singleLine = !multiline,
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = when { secret -> KeyboardType.Password; number -> KeyboardType.Number; else -> KeyboardType.Ascii },
            autoCorrectEnabled = false,
        ),
        textStyle = MaterialTheme.typography.bodyMedium,
        modifier = modifier.fillMaxWidth().then(if (multiline) Modifier.heightIn(min = 100.dp) else Modifier),
    )
}

/** A label over a group of fields. */
@Composable
private fun Section(text: String) =
    Text(text, style = MaterialTheme.typography.labelLarge, color = Fx.muted, modifier = Modifier.semantics { heading() })

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choice(options: List<Pair<String, Boolean>>, onSelect: (Int) -> Unit) {
    // Wraps, because three types do not fit beside each other with a large font.
    FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { i, (label, selected) ->
            Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) Fx.accentFg else Fx.fg,
                modifier = Modifier.background(if (selected) Fx.focus else Fx.panel2, MaterialTheme.shapes.small)
                    .selectable(selected, role = Role.RadioButton) { onSelect(i) }.padding(horizontal = 10.dp, vertical = 6.dp))
        }
    }
}

@Composable
private fun ConnectionEditor(editor: ConnectionForm, onDone: () -> Unit) {
    val initial = editor.initial
    val isNew = editor.isNew
    var c by editor.settings
    var portText by editor.port
    val certificate = remember(initial.id) { CertificateField(editor.settings) }
    var password by remember(initial.id) { mutableStateOf("") }
    var privateKey by remember(initial.id) { mutableStateOf("") }
    var passphrase by remember(initial.id) { mutableStateOf("") }
    var problems by remember(initial.id) { mutableStateOf<List<String>>(emptyList()) }
    var fileProblem by remember(initial.id) { mutableStateOf<String?>(null) }
    var test by remember(initial.id) { mutableStateOf<TestState>(TestState.Idle) }
    var tested by remember(initial.id) { mutableStateOf<TestedForm?>(null) }
    val testing = test == TestState.Running
    var discarding by remember(initial.id) { mutableStateOf(false) }
    /** Another server was entered after a password, key or certificate, which was removed for that. */
    var removed by remember(initial.id) { mutableStateOf(false) }
    var stored by remember(initial.id) { mutableStateOf(Secrets()) }
    var revision by remember(initial.id) { mutableStateOf(0L) }
    var saveJob by remember(initial.id) { mutableStateOf<Job?>(null) }
    val saving = saveJob != null
    LaunchedEffect(initial.id) {
        if (!isNew) runCatching { withContext(Dispatchers.IO) { Remote.store.secrets(initial) } }
            .onSuccess { stored = it }
            .onFailure { problems = listOf(formProblem(it, "Could not read the saved password or key. Enter it again.")) }
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val tests = remember(scope) { LatestAttempt(scope) }
    val scroll = rememberScrollState()

    fun current(): Connection = formConnection(c, portText)
    fun typedSecrets() = Secrets(
        password = password.ifEmpty { null },
        privateKey = privateKey.ifBlank { null },
        passphrase = passphrase.ifEmpty { null },
    )
    fun form() = TestedForm(current(), typedSecrets())
    fun leave() {
        saveJob?.cancel()
        tests.cancel()
        onDone()
    }
    fun close() {
        if (!certificate.checked || connectionFormChanged(initial, current(), typedSecrets())) discarding = true else leave()
    }
    BackHandler(onBack = ::close)

    // Recomposition only compares. A certificate is parsed when its field changes.
    val known = if (certificate.checked && current().fingerprint == initial.fingerprint && c.caCertificatePem == initial.caCertificatePem)
        stored else Secrets()
    fun changeCa(pem: String) {
        if (pem == certificate.text) return
        revision++
        tests.cancel()
        test = testAfterEndpointChange(test)
        // What was typed stays: the server is the same. A saved password is not used with another certificate.
        fileProblem = null
        certificate.change(pem)
    }
    fun changeEndpoint(next: Connection, port: String = portText) {
        revision++
        tests.cancel()
        test = testAfterEndpointChange(test)
        val stays = sameServer(c, portText, next, port)
        c = next.copy(hostKey = null)
        if (!stays) {
            if (!typedSecrets().isEmpty || certificate.text.isNotEmpty()) removed = true
            password = ""
            privateKey = ""
            passphrase = ""
            certificate.change("")
        }
        portText = port
    }

    fun load(uri: Uri?, certificate: Boolean) {
        if (uri == null) return
        val start = revision
        fileProblem = null
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val text = checkNotNull(context.contentResolver.openInputStream(uri)).use(::readCredential)
                    if (certificate) normalizeCa(text).also { require(it.isNotEmpty()) } else text
                }
            }
            if (start != revision) return@launch
            result.onSuccess {
                if (certificate) changeCa(it) else privateKey = it
            }.onFailure {
                fileProblem = if (certificate) "Cannot read this certificate. Select only PEM certificates up to 256 KiB."
                    else "Cannot read this private key. Select a UTF-8 file up to 256 KiB."
            }
        }
    }
    val pickKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { load(it, false) }
    val pickCa = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { load(it, true) }

    // The result sits below the button, so it can start outside the screen.
    fun showTestResult() {
        scope.launch {
            repeat(2) { withFrameNanos { } } // the result has been laid out by the second frame
            scroll.animateScrollTo(scroll.maxValue)
        }
    }
    fun startTest() {
        val started = form()
        if (!certificate.checked) {
            tested = started
            test = TestState.Problem(CERTIFICATE_PROBLEM)
            return showTestResult()
        }
        val (conn, input) = started
        problems = emptyList()
        test = TestState.Running
        tests.start({
            withContext(Dispatchers.IO) {
                withRemoteCancellation {
                    val errors = conn.validate()
                    if (errors.isNotEmpty()) throw FsException(FsError.INVALID, errors.joinToString(". "))
                    Remote.test(conn, Remote.store.secretsForTest(initial.takeUnless { isNew }, conn, input))
                }
            }
        }) { result ->
            val ended = testFinished(result, sameSettings = form() == started)
            (ended as? TestState.Done)?.report?.acceptedHostKey?.let { c = c.copy(hostKey = it) }
            tested = started.after(ended)
            test = ended
            if (ended !is TestState.Note) showTestResult()
        }
    }
    fun cancelTest() {
        tests.cancel()
        test = TestState.Note("Test cancelled.")
        showTestResult()
    }

    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        Row(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close", tint = Fx.fg) }
            Text(if (isNew) "New connection" else "Edit ${initial.label}", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f).semantics { heading() })
            TextButton(enabled = !saving && !testing, onClick = {
                if (!certificate.checked) {
                    problems = listOf(CERTIFICATE_PROBLEM)
                    return@TextButton
                }
                val conn = current()
                val input = typedSecrets()
                problems = emptyList()
                saveJob = scope.launch {
                    try {
                        Remote.store.saveFromEditor(initial.takeUnless { isNew }, conn, input)
                        onDone()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problems = listOf(formProblem(e, "Could not save the connection. Check device storage and try again."))
                        scope.launch { scroll.animateScrollTo(0) } // the reason is at the top of the form
                    } finally {
                        saveJob = null
                    }
                }
            }) { Text("Save") }
        }
        HorizontalDivider(color = Fx.border)
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Announced {
                if (problems.isNotEmpty()) Text(problems.joinToString("\n"), color = Fx.danger, style = MaterialTheme.typography.bodyMedium)
            }
            Section("Type")
            Choice(Protocol.entries.map { it.title to (it == c.protocol) }) { i ->
                val p = Protocol.entries[i]
                if (p != c.protocol) {
                    fileProblem = null
                    changeEndpoint(c.copy(protocol = p))
                    if (portText.isBlank() || portText.toIntOrNull() in Protocol.entries.map { it.defaultPort }) portText = ""
                }
            }
            Field("Name", c.label, { c = c.copy(label = it) }, hint = "e.g. Home server")
            Field("Server address", c.host, { changeEndpoint(c.copy(host = it)) }, hint = "host name or IP address")
            Field("Port", portText, { changeEndpoint(c, it.filter(Char::isDigit).take(5)) }, hint = c.protocol.defaultPort.toString(), number = true)
            Field("User name", c.username, { changeEndpoint(c.copy(username = it)) })
            if (removed && typedSecrets().isEmpty && certificate.text.isEmpty()) {
                Text("The server changed, so the password, key or certificate entered here was removed. Enter it again.",
                    style = MaterialTheme.typography.bodySmall, color = Fx.muted,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }

            when (c.protocol) {
                Protocol.SFTP -> {
                    Section("Sign in with")
                    Choice(listOf("Password" to (c.sftpAuth == SftpAuth.PASSWORD), "Private key" to (c.sftpAuth == SftpAuth.KEY))) {
                        c = c.copy(sftpAuth = if (it == 0) SftpAuth.PASSWORD else SftpAuth.KEY)
                    }
                    if (c.sftpAuth == SftpAuth.PASSWORD) {
                        Field("Password", password, { password = it }, secret = true,
                            hint = if (known.password != null) "Leave empty to keep the current password" else "Leave empty to be asked when connecting")
                    } else {
                        Field("Private key", privateKey, { privateKey = it; fileProblem = null }, multiline = true,
                            hint = if (known.privateKey != null) "Leave empty to keep the current key" else "Paste an OpenSSH or PEM private key")
                        OutlinedButton(onClick = { pickKey.launch(arrayOf("*/*")) }) { Text("Load key from a file") }
                        FileProblem(fileProblem)
                        Field("Key passphrase (if any)", passphrase, { passphrase = it }, secret = true,
                            hint = if (known.passphrase != null) "Leave empty to keep the current passphrase" else "Leave empty to be asked if needed")
                    }
                    val hk = c.hostKey
                    Section("Server identity")
                    if (hk == null) {
                        Text("Not yet trusted. You will be shown the server's key fingerprint to check when you first connect.",
                            style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                    } else {
                        Text("${hk.algorithm}\n${hk.fingerprint}", style = MaterialTheme.typography.bodySmall, color = Fx.focus)
                        OutlinedButton(onClick = { c = c.copy(hostKey = null) }) { Text(Ssh.FORGET_SERVER_KEY) }
                        Text("Only do this if you know the server was reinstalled or its key was changed on purpose.",
                            style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                    }
                    Field("Start folder (optional)", c.startPath, { c = c.copy(startPath = it) }, hint = "e.g. /srv/data — empty opens your home folder")
                    Field("tmux session for the terminal (optional)", c.tmuxSession, { c = c.copy(tmuxSession = it.trim()) },
                        hint = "e.g. main — reconnects to the same session; tmux must be installed on the server")
                }
                Protocol.SMB -> {
                    Field("Password", password, { password = it }, secret = true,
                        hint = if (known.password != null) "Leave empty to keep the current password" else "Leave empty to be asked when connecting")
                    Field("Share name", c.share, { changeEndpoint(c.copy(share = it.trim())) }, hint = "e.g. files")
                    Field("Domain or workgroup (optional)", c.domain, { changeEndpoint(c.copy(domain = it.trim())) })
                    CheckRow("Require signed traffic (protects against tampering)", c.smbRequireSigning, Modifier.fillMaxWidth()) { c = c.copy(smbRequireSigning = it) }
                    CheckRow("Require encryption", c.smbRequireEncryption, Modifier.fillMaxWidth()) { c = c.copy(smbRequireEncryption = it) }
                    Field("Start folder (optional)", c.startPath, { c = c.copy(startPath = it) }, hint = "folder inside the share, e.g. /photos")
                    Text("Windows file shares have no terminal and no Unix permissions or links.", style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                }
                Protocol.WEBDAV -> {
                    Field("Password", password, { password = it }, secret = true,
                        hint = if (known.password != null) "Leave empty to keep the current password" else "Leave empty to be asked when connecting")
                    Field("Folder on the server", c.basePath, { changeEndpoint(c.copy(basePath = it.trim())) }, hint = "e.g. /remote.php/dav/files/me")
                    Field("Start folder (optional)", c.startPath, { c = c.copy(startPath = it) }, hint = "inside the folder above")
                    Text("Always uses HTTPS. Certificates are checked against the device's trusted authorities.",
                        style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                    Field("Private certificate authority (optional)", certificate.text, ::changeCa, multiline = true,
                        hint = "-----BEGIN CERTIFICATE----- … only if your server uses its own certificate authority")
                    OutlinedButton(onClick = { pickCa.launch(arrayOf("*/*")) }) { Text("Load certificate from a file") }
                    FileProblem(fileProblem)
                    Text("WebDAV folders have no terminal.", style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                }
            }

            CheckRow("Remember password and key on this device (encrypted)", c.saveSecrets, Modifier.fillMaxWidth()) { c = c.copy(saveSecrets = it) }
            Text(
                if (c.saveSecrets) "Saved with a key that never leaves this device. Not included in backups."
                else "FileXplorer asks when it needs to sign in. It keeps the password or key in memory until the app stops.",
                style = MaterialTheme.typography.bodySmall, color = Fx.muted,
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(enabled = !saving, onClick = { if (testing) cancelTest() else startTest() }) {
                    Text(if (testing) "Cancel test" else "Test connection")
                }
                if (testing) {
                    Spacer(Modifier.size(10.dp))
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Fx.focus)
                }
            }
            Announced {
                when (val shown = testShown(test, tested, form())) {
                    TestState.Idle -> {}
                    TestState.Running -> Text("Testing…", style = MaterialTheme.typography.bodyMedium, color = Fx.muted)
                    is TestState.Note -> Text(shown.text, style = MaterialTheme.typography.bodyMedium, color = Fx.muted)
                    is TestState.Problem -> Text(shown.text, style = MaterialTheme.typography.bodyMedium, color = Fx.danger)
                    is TestState.Done -> TestResult(shown.report)
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }

    if (discarding) {
        // A sign-in prompt of a running test can close above this question.
        val question = remember { Any() }
        val answers = remember { PromptGuard<Any>() }
        AppDialog(
            onDismissRequest = { discarding = false },
            title = { ReadInFront(answers, question); Text("Discard changes?", style = MaterialTheme.typography.titleMedium) },
            text = {
                DialogBody {
                    Text(if (isNew) "This connection has not been saved." else "Your changes to this connection have not been saved.",
                        style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = { TextButton(onClick = { answers.answer(question) { leave() } }) { Text("Discard", color = Fx.danger) } },
            dismissButton = { TextButton(onClick = { discarding = false }) { Text("Keep editing") } },
            containerColor = Fx.panel,
        )
    }
}

@Composable
private fun FileProblem(text: String?) {
    if (text != null) Text(text, color = Fx.danger, style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun TestResult(r: Remote.TestReport) {
    val color: Color = if (r.ok) Fx.focus else Fx.danger
    Column(Modifier.fillMaxWidth().background(Fx.panel2).padding(10.dp)) {
        Text(if (r.ok) "Connection works" else "Connection failed", color = color, style = MaterialTheme.typography.titleSmall)
        r.lines.forEach { Text(visibleText(it), style = MaterialTheme.typography.bodySmall) }
        if (r.acceptedHostKey != null) Text("The server key you accepted will be saved with this connection.",
            style = MaterialTheme.typography.bodySmall, color = Fx.muted)
    }
}
