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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ui.Fx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saved remote connections: open, add, edit, delete and test. Sign-in and trust questions appear
 * through [RemotePromptHost], which must be composed at the app root.
 */
@Composable
fun ConnectionsScreen(onOpen: (Location.Remote) -> Unit, onClose: () -> Unit) {
    val connections by Remote.store.connections.collectAsState()
    var editing by remember { mutableStateOf<Connection?>(null) }
    var deleting by remember { mutableStateOf<Connection?>(null) }
    var opening by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    editing?.let { c ->
        ConnectionEditor(c, isNew = Remote.store.get(c.id) == null, onDone = { editing = null })
        return
    }
    BackHandler(onBack = onClose)

    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        Row(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close", tint = Fx.fg) }
            Text("Connections", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                editing = Connection(id = Remote.store.newId(), protocol = Protocol.SFTP, label = "", host = "")
            }) {
                Icon(Icons.Filled.Add, null, Modifier.size(16.dp)); Spacer(Modifier.size(4.dp)); Text("Add")
            }
        }
        HorizontalDivider(color = Fx.border)
        error?.let {
            Text(it, color = Fx.danger, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth().background(Fx.panel2).clickable { error = null }.padding(12.dp))
        }
        if (connections.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text("No saved connections yet.\nUse Add to connect to an SSH/SFTP server, a Windows file share (SMB) or a WebDAV folder.",
                    color = Fx.muted, style = MaterialTheme.typography.bodyMedium)
            }
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(connections.sortedBy { it.label.lowercase() }, key = { it.id }) { c ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = opening == null) {
                        opening = c.id
                        error = null
                        scope.launch {
                            try {
                                val loc = withContext(Dispatchers.IO) { Remote.startLocation(c.id) }
                                onOpen(loc)
                            } catch (e: FsException) {
                                error = "${c.label}: ${e.userMessage}"
                            } catch (e: Exception) {
                                error = "${c.label}: ${e.message ?: e.javaClass.simpleName}"
                            } finally {
                                opening = null
                            }
                        }
                    }.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ProtocolTag(c.protocol)
                    Spacer(Modifier.size(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(c.label, style = MaterialTheme.typography.bodyLarge)
                        Text(c.address, style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                        val term = when {
                            !c.terminalCapable -> null
                            Remote.shellAvailability(c.id) == false -> "terminal not allowed by this server"
                            c.tmuxSession.isNotBlank() -> "terminal: tmux session ${c.tmuxSession}"
                            else -> null
                        }
                        term?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.muted) }
                    }
                    if (opening == c.id) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Fx.focus)
                    IconButton(onClick = { editing = c }) { Icon(Icons.Filled.Edit, "Edit ${c.label}", tint = Fx.muted) }
                    IconButton(onClick = { deleting = c }) { Icon(Icons.Filled.Delete, "Delete ${c.label}", tint = Fx.muted) }
                }
                HorizontalDivider(color = Fx.rowLine)
            }
        }
    }

    deleting?.let { c ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete \"${c.label}\"?", style = MaterialTheme.typography.titleMedium) },
            text = { Text("This removes the saved connection and any password or key saved for it on this device. Files on the server are not touched.",
                style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = { Remote.store.delete(c.id); deleting = null }) { Text("Delete", color = Fx.danger) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
            containerColor = Fx.panel,
        )
    }
}

@Composable
private fun ProtocolTag(p: Protocol) {
    val text = when (p) { Protocol.SFTP -> "SSH"; Protocol.SMB -> "SMB"; Protocol.WEBDAV -> "DAV" }
    Text(text, style = MaterialTheme.typography.labelMedium, color = Fx.focus,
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

@Composable
private fun Check(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Choice(options: List<Pair<String, Boolean>>, onSelect: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { i, (label, selected) ->
            Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) Fx.accentFg else Fx.fg,
                modifier = Modifier.background(if (selected) Fx.focus else Fx.panel2, MaterialTheme.shapes.small)
                    .clickable { onSelect(i) }.padding(horizontal = 10.dp, vertical = 6.dp))
        }
    }
}

@Composable
private fun ConnectionEditor(initial: Connection, isNew: Boolean, onDone: () -> Unit) {
    var c by remember(initial.id) { mutableStateOf(initial) }
    var portText by remember(initial.id) { mutableStateOf(if (isNew) "" else initial.port.toString()) }
    var password by remember(initial.id) { mutableStateOf("") }
    var privateKey by remember(initial.id) { mutableStateOf("") }
    var passphrase by remember(initial.id) { mutableStateOf("") }
    var problems by remember(initial.id) { mutableStateOf<List<String>>(emptyList()) }
    var testing by remember(initial.id) { mutableStateOf(false) }
    var report by remember(initial.id) { mutableStateOf<Remote.TestReport?>(null) }
    val known = remember(initial.id) { Remote.store.secrets(initial.id) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    BackHandler(onBack = onDone)

    fun readText(uri: Uri?): String? = uri?.let { u ->
        runCatching { context.contentResolver.openInputStream(u)?.use { it.readBytes().take(256 * 1024).toByteArray().toString(Charsets.UTF_8) } }.getOrNull()
    }
    val pickKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> readText(uri)?.let { privateKey = it } }
    val pickCa = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> readText(uri)?.let { c = c.copy(caCertificatePem = it) } }

    fun current(): Connection = c.copy(port = portText.trim().toIntOrNull() ?: c.protocol.defaultPort, label = c.label.ifBlank { c.host }.trim(), host = c.host.trim())
    fun typedSecrets() = Secrets(
        password = password.ifEmpty { null },
        privateKey = privateKey.ifBlank { null },
        passphrase = passphrase.ifEmpty { null },
    )

    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        Row(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Cancel", tint = Fx.fg) }
            Text(if (isNew) "New connection" else "Edit ${initial.label}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val conn = current()
                val errs = conn.validate()
                problems = errs
                if (errs.isEmpty()) {
                    runCatching { Remote.store.save(conn, known.merge(typedSecrets())) }
                        .onSuccess { onDone() }
                        .onFailure { problems = listOf(it.message ?: "Could not save") }
                }
            }) { Text("Save") }
        }
        HorizontalDivider(color = Fx.border)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (problems.isNotEmpty()) {
                Text(problems.joinToString("\n"), color = Fx.danger, style = MaterialTheme.typography.bodyMedium)
            }
            Text("Type", style = MaterialTheme.typography.labelLarge, color = Fx.muted)
            Choice(Protocol.entries.map { it.title to (it == c.protocol) }) { i ->
                val p = Protocol.entries[i]
                if (p != c.protocol) {
                    c = c.copy(protocol = p, hostKey = null)
                    if (portText.isBlank() || portText.toIntOrNull() in Protocol.entries.map { it.defaultPort }) portText = ""
                }
            }
            Field("Name", c.label, { c = c.copy(label = it) }, hint = "e.g. Home server")
            Field("Server address", c.host, { c = c.copy(host = it) }, hint = "host name or IP address")
            Field("Port", portText, { portText = it.filter(Char::isDigit).take(5) }, hint = c.protocol.defaultPort.toString(), number = true)
            Field("User name", c.username, { c = c.copy(username = it) })

            when (c.protocol) {
                Protocol.SFTP -> {
                    Text("Sign in with", style = MaterialTheme.typography.labelLarge, color = Fx.muted)
                    Choice(listOf("Password" to (c.sftpAuth == SftpAuth.PASSWORD), "Private key" to (c.sftpAuth == SftpAuth.KEY))) {
                        c = c.copy(sftpAuth = if (it == 0) SftpAuth.PASSWORD else SftpAuth.KEY)
                    }
                    if (c.sftpAuth == SftpAuth.PASSWORD) {
                        Field("Password", password, { password = it }, secret = true,
                            hint = if (known.password != null) "Leave empty to keep the current password" else "Leave empty to be asked when connecting")
                    } else {
                        Field("Private key", privateKey, { privateKey = it }, multiline = true,
                            hint = if (known.privateKey != null) "Leave empty to keep the current key" else "Paste an OpenSSH or PEM private key")
                        OutlinedButton(onClick = { pickKey.launch(arrayOf("*/*")) }) { Text("Load key from a file") }
                        Field("Key passphrase (if any)", passphrase, { passphrase = it }, secret = true,
                            hint = if (known.passphrase != null) "Leave empty to keep the current passphrase" else "Leave empty to be asked if needed")
                    }
                    val hk = c.hostKey
                    Text("Server identity", style = MaterialTheme.typography.labelLarge, color = Fx.muted)
                    if (hk == null) {
                        Text("Not yet trusted. You will be shown the server's key fingerprint to check when you first connect.",
                            style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                    } else {
                        Text("${hk.algorithm}\n${hk.fingerprint}", style = MaterialTheme.typography.bodySmall, color = Fx.focus)
                        OutlinedButton(onClick = { c = c.copy(hostKey = null) }) { Text("Forget this server key") }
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
                    Field("Share name", c.share, { c = c.copy(share = it.trim()) }, hint = "e.g. files")
                    Field("Domain or workgroup (optional)", c.domain, { c = c.copy(domain = it.trim()) })
                    Check("Require signed traffic (protects against tampering)", c.smbRequireSigning) { c = c.copy(smbRequireSigning = it) }
                    Check("Require encryption", c.smbRequireEncryption) { c = c.copy(smbRequireEncryption = it) }
                    Field("Start folder (optional)", c.startPath, { c = c.copy(startPath = it) }, hint = "folder inside the share, e.g. /photos")
                    Text("Windows file shares have no terminal and no Unix permissions or links.", style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                }
                Protocol.WEBDAV -> {
                    Field("Password", password, { password = it }, secret = true,
                        hint = if (known.password != null) "Leave empty to keep the current password" else "Leave empty to be asked when connecting")
                    Field("Folder on the server", c.basePath, { c = c.copy(basePath = it.trim()) }, hint = "e.g. /remote.php/dav/files/me")
                    Field("Start folder (optional)", c.startPath, { c = c.copy(startPath = it) }, hint = "inside the folder above")
                    Text("Always uses HTTPS. Certificates are checked against the device's trusted authorities.",
                        style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                    Field("Private certificate authority (optional)", c.caCertificatePem, { c = c.copy(caCertificatePem = it) }, multiline = true,
                        hint = "-----BEGIN CERTIFICATE----- … only if your server uses its own certificate authority")
                    OutlinedButton(onClick = { pickCa.launch(arrayOf("*/*")) }) { Text("Load certificate from a file") }
                    Text("WebDAV folders have no terminal.", style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                }
            }

            Check("Remember password and key on this device (encrypted)", c.saveSecrets) { c = c.copy(saveSecrets = it) }
            Text(
                if (c.saveSecrets) "Saved with a key that never leaves this device. Not included in backups."
                else "Asked once each time the app starts, and kept only in memory.",
                style = MaterialTheme.typography.bodySmall, color = Fx.muted,
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(enabled = !testing, onClick = {
                    val conn = current()
                    val errs = conn.validate()
                    problems = errs
                    if (errs.isNotEmpty()) return@OutlinedButton
                    testing = true
                    report = null
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { Remote.test(conn, known.merge(typedSecrets())) }
                        r.acceptedHostKey?.let { c = c.copy(hostKey = it) }
                        report = r
                        testing = false
                    }
                }) { Text("Test connection") }
                if (testing) {
                    Spacer(Modifier.size(10.dp))
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Fx.focus)
                }
            }
            report?.let { r ->
                val color: Color = if (r.ok) Fx.focus else Fx.danger
                Column(Modifier.fillMaxWidth().background(Fx.panel2).padding(10.dp)) {
                    Text(if (r.ok) "Connection works" else "Connection failed", color = color, style = MaterialTheme.typography.titleSmall)
                    r.lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (r.acceptedHostKey != null) Text("The server key you accepted will be saved with this connection.",
                        style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}
