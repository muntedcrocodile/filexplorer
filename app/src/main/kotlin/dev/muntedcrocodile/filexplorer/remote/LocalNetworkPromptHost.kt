// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.ui.DialogBody
import dev.muntedcrocodile.filexplorer.ui.Fx
import dev.muntedcrocodile.filexplorer.ui.PromptGuard
import dev.muntedcrocodile.filexplorer.ui.ReadInFront

/** Asks for access to the local network while a connection waits. Place once at the app root. */
@Composable
fun LocalNetworkPromptHost() {
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val question by LocalNetwork.question.collectAsState()
    // The question for which Android showed nothing, so only its settings can help.
    var silent by remember { mutableStateOf<LocalNetwork.Question?>(null) }
    // The question that Android is asking about now.
    var launched by remember { mutableStateOf<LocalNetwork.Question?>(null) }
    var couldAsk by remember { mutableStateOf(false) }
    fun canAsk() = activity?.shouldShowRequestPermissionRationale(LocalNetwork.PERMISSION) == true

    DisposableEffect(lifecycle) {
        LocalNetwork.hosts.incrementAndGet()
        // Back from Android's settings.
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !LocalNetwork.missing()) LocalNetwork.question.value?.answer?.complete(true)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            LocalNetwork.hosts.decrementAndGet()
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val asked = launched
        launched = null
        when (LocalNetwork.reply(result, couldAsk, canAsk())) {
            // Good for every connection, also one that began to wait meanwhile.
            LocalNetwork.Reply.ALLOWED -> { asked?.answer?.complete(true); LocalNetwork.question.value?.answer?.complete(true) }
            LocalNetwork.Reply.REFUSED -> asked?.answer?.complete(false)
            LocalNetwork.Reply.SILENT -> silent = asked
            LocalNetwork.Reply.INTERRUPTED -> Unit // The dialog is still there to try again.
        }
    }

    val current = question ?: return
    val settings = silent === current
    val answers = remember { PromptGuard<Any>() }
    val asked = remember(current, settings) { Any() }
    val refuse: () -> Unit = { answers.answer(asked) { current.answer.complete(false) } }
    AlertDialog(
        onDismissRequest = refuse,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = {
            ReadInFront(answers, asked)
            Text(if (settings) "Allow it in Android's settings" else "Allow access to your local network?",
                style = MaterialTheme.typography.titleMedium)
        },
        text = {
            DialogBody { Text(
                if (settings) "Android did not ask. In its settings for FileXplorer, choose Permissions, then Nearby devices, " +
                    "and allow it. When you come back, FileXplorer connects to ${visibleName(current.server)}."
                else "${visibleName(current.server)} looks like a server on your local network. Android needs your permission before " +
                    "FileXplorer can connect to it. Android may call this \"nearby devices\". " +
                    "If you don't allow it, everything else in FileXplorer still works.",
                style = MaterialTheme.typography.bodyMedium, color = Fx.muted,
            ) }
        },
        confirmButton = {
            TextButton(onClick = { answers.answer(asked) {
                if (settings) {
                    runCatching {
                        val owner = checkNotNull(activity)
                        owner.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", owner.packageName, null)))
                    }.onFailure { current.answer.complete(false) }
                } else if (launched == null) {
                    launched = current
                    couldAsk = canAsk()
                    runCatching { launcher.launch(arrayOf(LocalNetwork.PERMISSION)) }.onFailure { launched = null; silent = current }
                }
            } }) { Text(if (settings) "Open settings" else "Continue") }
        },
        dismissButton = { TextButton(onClick = refuse) { Text("Not now") } },
        containerColor = Fx.panel,
    )
}
