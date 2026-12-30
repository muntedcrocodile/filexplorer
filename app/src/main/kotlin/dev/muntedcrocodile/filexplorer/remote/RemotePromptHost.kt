// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.muntedcrocodile.filexplorer.ui.AppDialog
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.ui.CheckRow
import dev.muntedcrocodile.filexplorer.ui.DialogBody
import dev.muntedcrocodile.filexplorer.ui.Fx
import dev.muntedcrocodile.filexplorer.ui.PromptGuard
import dev.muntedcrocodile.filexplorer.ui.ReadInFront

/** Passes on answers to remote prompts, but not to one the user cannot have read yet. */
internal class RemoteAnswers : PromptGuard<RemotePrompt>() {
    /** False if the answer was ignored. */
    fun answer(prompt: RemotePrompt, given: PromptAnswer): Boolean =
        answer(prompt) { RemotePrompts.answer(prompt.id, given) }
}

/** Shows whatever remote sign-in or trust question is pending. Place once at the app root. */
@Composable
fun RemotePromptHost() {
    val pending by RemotePrompts.pending.collectAsState()
    val prompt = pending.firstOrNull() ?: return
    when (prompt) {
        is RemotePrompt.TrustHostKey -> TrustDialog(prompt)
        is RemotePrompt.Password -> SecretDialog(
            prompt,
            title = "Password for ${prompt.connectionName}",
            body = (if (prompt.retry) "The server did not accept that password. Try again.\n" else "") +
                "Sign in to ${visibleName(prompt.address)} as ${prompt.username}.",
            label = "Password", multiline = false,
        )
        is RemotePrompt.KeyPassphrase -> SecretDialog(
            prompt,
            title = "Key passphrase for ${prompt.connectionName}",
            body = (if (prompt.retry) "That passphrase did not unlock the key. Try again.\n" else "") +
                "Your private key is protected by a passphrase.",
            label = "Passphrase", multiline = false,
        )
        is RemotePrompt.PrivateKey -> SecretDialog(
            prompt,
            title = "Private key for ${prompt.connectionName}",
            body = (if (prompt.retry) "That key could not be used. Paste an OpenSSH or PEM private key.\n" else "") +
                "Paste the private key used to sign in to ${visibleName(prompt.address)}.",
            label = "Private key", multiline = true,
        )
    }
}

/** Scrolls, so that a fingerprint and the warning under it can be read in full at any font size. */
@Composable
private fun PromptBody(content: @Composable ColumnScope.() -> Unit) = DialogBody {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
private fun SecretDialog(prompt: RemotePrompt, title: String, body: String, label: String, multiline: Boolean) {
    var value by remember(prompt.id) { mutableStateOf("") }
    var save by remember(prompt.id) { mutableStateOf(false) }
    val canSave = when (prompt) {
        is RemotePrompt.Password -> prompt.canSave
        is RemotePrompt.KeyPassphrase -> prompt.canSave
        is RemotePrompt.PrivateKey -> prompt.canSave
        else -> false
    }
    val answers = remember { RemoteAnswers() }
    AppDialog(
        onDismissRequest = { answers.answer(prompt, PromptAnswer.Cancel) },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { ReadInFront(answers, prompt); Text(title, style = MaterialTheme.typography.titleMedium) },
        text = {
            PromptBody {
                // After a refused answer the body says why the question is back.
                Text(body, style = MaterialTheme.typography.bodyMedium, color = Fx.muted,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                OutlinedTextField(
                    value = value, onValueChange = { value = it }, label = { Text(label) },
                    singleLine = !multiline,
                    visualTransformation = if (multiline) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = if (multiline) KeyboardType.Ascii else KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth().then(if (multiline) Modifier.heightIn(min = 120.dp) else Modifier),
                    textStyle = MaterialTheme.typography.bodyMedium,
                )
                if (canSave) {
                    CheckRow("Remember on this device (encrypted)", save, Modifier.fillMaxWidth()) { if (answers.readable(prompt)) save = it }
                    if (!save) Text("Otherwise it is kept only until the app closes.", style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = value.isNotEmpty(), onClick = { answers.answer(prompt, PromptAnswer.Text(value, save)) }) { Text("Sign in") }
        },
        dismissButton = { TextButton(onClick = { answers.answer(prompt, PromptAnswer.Cancel) }) { Text("Cancel") } },
        containerColor = Fx.panel,
    )
}

@Composable
private fun TrustDialog(prompt: RemotePrompt.TrustHostKey) {
    val answers = remember { RemoteAnswers() }
    AppDialog(
        onDismissRequest = { answers.answer(prompt, PromptAnswer.Cancel) },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { ReadInFront(answers, prompt); Text("New server: ${prompt.connectionName}", style = MaterialTheme.typography.titleMedium) },
        text = {
            PromptBody {
                Text(
                    "This is the first connection to ${visibleName(prompt.address)}. Check that the server's key fingerprint below " +
                        "matches the one the server's administrator gave you.",
                    style = MaterialTheme.typography.bodyMedium, color = Fx.muted,
                )
                Text("Key type: ${prompt.algorithm}", style = MaterialTheme.typography.bodyMedium)
                Text(prompt.fingerprint, style = MaterialTheme.typography.bodyMedium, color = Fx.focus)
                Text("If you trust it, FileXplorer remembers this key and will refuse to connect if it ever changes.",
                    style = MaterialTheme.typography.bodySmall, color = Fx.muted)
            }
        },
        confirmButton = { TextButton(onClick = { answers.answer(prompt, PromptAnswer.Accept) }) { Text("Trust and connect") } },
        dismissButton = { TextButton(onClick = { answers.answer(prompt, PromptAnswer.Cancel) }) { Text("Don't connect") } },
        containerColor = Fx.panel,
    )
}
