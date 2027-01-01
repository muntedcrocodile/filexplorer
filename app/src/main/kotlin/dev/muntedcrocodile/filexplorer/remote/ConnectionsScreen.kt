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
import dev.muntedcrocodile.filexplorer.ui.PanelDialog
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.ui.CheckRow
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

/** Only the settings outlive the activity. Typed credentials and unchecked text stay in [ConnectionFields]. */
internal class ConnectionForm(val initial: Connection, val isNew: Boolean, val direct: Boolean = false) {
    val settings = mutableStateOf(initial)
    val port = mutableStateOf(if (isNew) "" else initial.port.toString())
}

/** What the editor shows under "Test connection". */
internal sealed interface TestState {
    data object Idle : TestState
    data object Running : TestState
    /** Not a failure: the test was stopped or no longer applies. */
    data class Note(val text: String) : TestState
    data class Problem(val text: String) : TestState
    data class Done(val report: Remote.TestReport) : TestState
}

/** The connection and secrets that Save would store, or that one test is about. */
internal data class FormContent(val connection: Connection, val typed: Secrets)

/** One editor on [form], with what was typed into it and its test. [tests] runs the test. */
internal class ConnectionFields(private val form: ConnectionForm, private val tests: LatestAttempt) {
    var c by form.settings
    var port by form.port
        private set
    var password by mutableStateOf("")
    var privateKey by mutableStateOf("")
    var passphrase by mutableStateOf("")
    /** The text of the field. [c] gets it only once it is a certificate, or empty. */
    var certificate by mutableStateOf(c.caCertificatePem)
        private set
    var certificateChecked by mutableStateOf(true)
        private set
    var problems by mutableStateOf<List<String>>(emptyList())
    var fileProblem by mutableStateOf<String?>(null)
    /** Another one means that the server, account or certificate is no longer the same. */
    var revision = 0
        private set
    var test by mutableStateOf<TestState>(TestState.Idle)
        private set
    private var tested by mutableStateOf<FormContent?>(null)
    private var removed by mutableStateOf(false)

    /** Another server was entered after a password, key or certificate, which was removed for that. */
    val typedRemoved get() = removed && content().typed.isEmpty && certificate.isEmpty()

    /** A result says nothing about other settings or secrets, so it is hidden for them. */
    val testShown: TestState
        get() = if ((test is TestState.Done || test is TestState.Problem) && tested != content()) TestState.Idle else test

    fun content() = FormContent(
        c.copy(port = port.trim().toIntOrNull() ?: c.protocol.defaultPort, label = c.label.ifBlank { c.host }.trim(), host = c.host.trim()),
        Secrets(password.ifEmpty { null }, privateKey.ifBlank { null }, passphrase.ifEmpty { null }),
    )

    /** Whether leaving would lose something: a setting, an accepted server key, a typed secret or a certificate. */
    val changed get() = !certificateChecked || content() != FormContent(form.initial, Secrets())

    fun changeProtocol(protocol: Protocol) {
        fileProblem = null
        val ownPort = port.isNotBlank() && port.toIntOrNull() !in Protocol.entries.map { it.defaultPort }
        changeEndpoint(c.copy(protocol = protocol), if (ownPort) port else "")
    }

    fun changeEndpoint(next: Connection, port: String = this.port) {
        stopTest()
        val old = content()
        c = next.copy(hostKey = null)
        this.port = port
        val new = content().connection
        // What was typed to sign in stays with another account, share or folder. It must not reach another server.
        if (new.protocol == old.connection.protocol && new.host == old.connection.host && new.port == old.connection.port) return
        if (!old.typed.isEmpty || certificate.isNotEmpty()) removed = true
        password = ""
        privateKey = ""
        passphrase = ""
        showCertificate("")
    }

    /** What was typed stays: the server is the same. A saved password is not used with another certificate. */
    fun changeCertificate(text: String) {
        if (text == certificate) return
        stopTest()
        fileProblem = null
        showCertificate(text)
    }

    // A certificate is parsed when its field changes. Recomposition only compares.
    private fun showCertificate(text: String) {
        certificate = text
        val pem = runCatching { normalizeCa(text) }.getOrNull()
        certificateChecked = pem != null
        if (pem != null) c = c.copy(caCertificatePem = pem)
    }

    private fun stopTest() {
        revision++
        tests.cancel()
        test = when (test) {
            TestState.Running -> TestState.Note("The test was stopped because the settings changed. Test again.")
            is TestState.Note -> test
            else -> TestState.Idle
        }
    }

    fun cancelTest() {
        tests.cancel()
        test = TestState.Note("Test cancelled.")
    }

    /** [ended] is called when there is a result to look at. */
    fun startTest(run: suspend (FormContent) -> Remote.TestReport, ended: () -> Unit) {
        val started = content()
        if (!certificateChecked) {
            tested = started
            test = TestState.Problem(CERTIFICATE_PROBLEM)
            return ended()
        }
        problems = emptyList()
        test = TestState.Running
        tests.start({ run(started) }) { result ->
            if (content() != started) {
                // A server key accepted for other settings is not kept.
                test = TestState.Note("The settings changed during the test, so its result does not apply. Test again.")
                return@start
            }
            test = result.fold({ TestState.Done(it) }, {
                TestState.Problem((it as? FsException)?.userMessage ?: "Could not test the connection. Try again.")
            })
            result.getOrNull()?.acceptedHostKey?.let { c = c.copy(hostKey = it) }
            tested = content()
            ended()
        }
    }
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
                        Remark(visibleName(c.address))
                        terminalNote(c, Remote.shellAvailability(c.id))?.let {
                            Remark(it)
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
        PanelDialog("Delete \"${c.label}\"?", onDismiss = { deleting = null },
            confirm = { TextButton(onClick = { answers.answer(c) {
                deleting = null
                if (problem?.retryId == c.id) problem = null
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { Remote.store.delete(c.id) } }
                        .onFailure { problem = ConnectionProblem("Could not delete the saved connection. Check device storage.") }
                }
            } }) { Text("Delete", color = Fx.danger) } },
            dismiss = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        ) {
            ReadInFront(answers, c)
            Text("This removes the saved connection and any password or key saved for it on this device. Files on the server are not touched.")
        }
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

@Composable
private fun Remark(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = Fx.muted)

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
    val scope = rememberCoroutineScope()
    val tests = remember(scope) { LatestAttempt(scope) }
    val fields = remember(initial.id, tests) { ConnectionFields(editor, tests) }
    var c by editor.settings
    val testing = fields.test == TestState.Running
    var discarding by remember(initial.id) { mutableStateOf(false) }
    var stored by remember(initial.id) { mutableStateOf(Secrets()) }
    var saveJob by remember(initial.id) { mutableStateOf<Job?>(null) }
    val saving = saveJob != null
    LaunchedEffect(initial.id) {
        if (!isNew) runCatching { withContext(Dispatchers.IO) { Remote.store.secrets(initial) } }
            .onSuccess { stored = it }
            .onFailure { fields.problems = listOf(formProblem(it, "Could not read the saved password or key. Enter it again.")) }
    }
    val context = LocalContext.current
    val scroll = rememberScrollState()

    fun leave() {
        saveJob?.cancel()
        tests.cancel()
        onDone()
    }
    fun close() {
        if (fields.changed) discarding = true else leave()
    }
    BackHandler(onBack = ::close)

    val sameServer = fields.certificateChecked && fields.content().connection.fingerprint == initial.fingerprint &&
        c.caCertificatePem == initial.caCertificatePem
    val known = if (sameServer) stored else Secrets()

    fun load(uri: Uri?, certificate: Boolean) {
        if (uri == null) return
        val start = fields.revision
        fields.fileProblem = null
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val text = checkNotNull(context.contentResolver.openInputStream(uri)).use(::readCredential)
                    if (certificate) normalizeCa(text).also { require(it.isNotEmpty()) } else text
                }
            }
            if (start != fields.revision) return@launch
            result.onSuccess {
                if (certificate) fields.changeCertificate(it) else fields.privateKey = it
            }.onFailure {
                fields.fileProblem = if (certificate) "Cannot read this certificate. Select only PEM certificates up to 256 KiB."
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
    fun startTest() = fields.startTest({ (conn, typed) ->
        withContext(Dispatchers.IO) {
            withRemoteCancellation {
                val errors = conn.validate()
                if (errors.isNotEmpty()) throw FsException(FsError.INVALID, errors.joinToString(". "))
                Remote.test(conn, Remote.store.secretsForTest(initial.takeUnless { isNew }, conn, typed))
            }
        }
    }, ::showTestResult)

    @Composable
    fun PasswordField() = Field("Password", fields.password, { fields.password = it }, secret = true,
        hint = if (known.password != null) "Leave empty to keep the current password" else "Leave empty to be asked when connecting")

    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        Row(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close", tint = Fx.fg) }
            Text(if (isNew) "New connection" else "Edit ${initial.label}", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f).semantics { heading() })
            TextButton(enabled = !saving && !testing, onClick = {
                if (!fields.certificateChecked) {
                    fields.problems = listOf(CERTIFICATE_PROBLEM)
                    return@TextButton
                }
                val (conn, typed) = fields.content()
                fields.problems = emptyList()
                saveJob = scope.launch {
                    try {
                        Remote.store.saveFromEditor(initial.takeUnless { isNew }, conn, typed)
                        onDone()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        fields.problems = listOf(formProblem(e, "Could not save the connection. Check device storage and try again."))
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
                if (fields.problems.isNotEmpty()) Text(fields.problems.joinToString("\n"), color = Fx.danger, style = MaterialTheme.typography.bodyMedium)
            }
            Section("Type")
            Choice(Protocol.entries.map { it.title to (it == c.protocol) }) { i ->
                if (Protocol.entries[i] != c.protocol) fields.changeProtocol(Protocol.entries[i])
            }
            Field("Name", c.label, { c = c.copy(label = it) }, hint = "e.g. Home server")
            Field("Server address", c.host, { fields.changeEndpoint(c.copy(host = it)) }, hint = "host name or IP address")
            Field("Port", fields.port, { fields.changeEndpoint(c, it.filter(Char::isDigit).take(5)) }, hint = c.protocol.defaultPort.toString(), number = true)
            Field("User name", c.username, { fields.changeEndpoint(c.copy(username = it)) })
            if (fields.typedRemoved) {
                Remark("The server changed, so the password, key or certificate entered here was removed. Enter it again.",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }

            when (c.protocol) {
                Protocol.SFTP -> {
                    Section("Sign in with")
                    Choice(listOf("Password" to (c.sftpAuth == SftpAuth.PASSWORD), "Private key" to (c.sftpAuth == SftpAuth.KEY))) {
                        c = c.copy(sftpAuth = if (it == 0) SftpAuth.PASSWORD else SftpAuth.KEY)
                    }
                    if (c.sftpAuth == SftpAuth.PASSWORD) {
                        PasswordField()
                    } else {
                        Field("Private key", fields.privateKey, { fields.privateKey = it; fields.fileProblem = null }, multiline = true,
                            hint = if (known.privateKey != null) "Leave empty to keep the current key" else "Paste an OpenSSH or PEM private key")
                        OutlinedButton(onClick = { pickKey.launch(arrayOf("*/*")) }) { Text("Load key from a file") }
                        FileProblem(fields.fileProblem)
                        Field("Key passphrase (if any)", fields.passphrase, { fields.passphrase = it }, secret = true,
                            hint = if (known.passphrase != null) "Leave empty to keep the current passphrase" else "Leave empty to be asked if needed")
                    }
                    val hk = c.hostKey
                    Section("Server identity")
                    if (hk == null) {
                        Remark("Not yet trusted. You will be shown the server's key fingerprint to check when you first connect.")
                    } else {
                        Text("${hk.algorithm}\n${hk.fingerprint}", style = MaterialTheme.typography.bodySmall, color = Fx.focus)
                        OutlinedButton(onClick = { c = c.copy(hostKey = null) }) { Text(Ssh.FORGET_SERVER_KEY) }
                        Remark("Only do this if you know the server was reinstalled or its key was changed on purpose.")
                    }
                    Field("Start folder (optional)", c.startPath, { c = c.copy(startPath = it) }, hint = "e.g. /srv/data — empty opens your home folder")
                    Field("tmux session for the terminal (optional)", c.tmuxSession, { c = c.copy(tmuxSession = it.trim()) },
                        hint = "e.g. main — reconnects to the same session; tmux must be installed on the server")
                }
                Protocol.SMB -> {
                    PasswordField()
                    Field("Share name", c.share, { fields.changeEndpoint(c.copy(share = it.trim())) }, hint = "e.g. files")
                    Field("Domain or workgroup (optional)", c.domain, { fields.changeEndpoint(c.copy(domain = it.trim())) })
                    CheckRow("Require signed traffic (protects against tampering)", c.smbRequireSigning, Modifier.fillMaxWidth()) { c = c.copy(smbRequireSigning = it) }
                    CheckRow("Require encryption", c.smbRequireEncryption, Modifier.fillMaxWidth()) { c = c.copy(smbRequireEncryption = it) }
                    Field("Start folder (optional)", c.startPath, { c = c.copy(startPath = it) }, hint = "folder inside the share, e.g. /photos")
                    Remark("Windows file shares have no terminal and no Unix permissions or links.")
                }
                Protocol.WEBDAV -> {
                    PasswordField()
                    Field("Folder on the server", c.basePath, { fields.changeEndpoint(c.copy(basePath = it.trim())) }, hint = "e.g. /remote.php/dav/files/me")
                    Field("Start folder (optional)", c.startPath, { c = c.copy(startPath = it) }, hint = "inside the folder above")
                    Remark("Always uses HTTPS. Certificates are checked against the device's trusted authorities.")
                    Field("Private certificate authority (optional)", fields.certificate, fields::changeCertificate, multiline = true,
                        hint = "-----BEGIN CERTIFICATE----- … only if your server uses its own certificate authority")
                    OutlinedButton(onClick = { pickCa.launch(arrayOf("*/*")) }) { Text("Load certificate from a file") }
                    FileProblem(fields.fileProblem)
                    Remark("WebDAV folders have no terminal.")
                }
            }

            CheckRow("Remember password and key on this device (encrypted)", c.saveSecrets, Modifier.fillMaxWidth()) { c = c.copy(saveSecrets = it) }
            Remark(if (c.saveSecrets) "Saved with a key that never leaves this device. Not included in backups."
                else "FileXplorer asks when it needs to sign in. It keeps the password or key in memory until the app stops.")

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(enabled = !saving, onClick = { if (testing) { fields.cancelTest(); showTestResult() } else startTest() }) {
                    Text(if (testing) "Cancel test" else "Test connection")
                }
                if (testing) {
                    Spacer(Modifier.size(10.dp))
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Fx.focus)
                }
            }
            Announced {
                when (val shown = fields.testShown) {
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
        PanelDialog("Discard changes?", onDismiss = { discarding = false },
            confirm = { TextButton(onClick = { answers.answer(question) { leave() } }) { Text("Discard", color = Fx.danger) } },
            dismiss = { TextButton(onClick = { discarding = false }) { Text("Keep editing") } },
        ) {
            ReadInFront(answers, question)
            Text(if (isNew) "This connection has not been saved." else "Your changes to this connection have not been saved.")
        }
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
        if (r.acceptedHostKey != null) Remark("The server key you accepted will be saved with this connection.")
    }
}
