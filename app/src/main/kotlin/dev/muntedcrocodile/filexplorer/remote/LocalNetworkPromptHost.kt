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

/**
 * Which question an answer from Android belongs to. An answer does not say so itself, and one can
 * come late, after its question was cancelled and the next one was put to Android.
 */
internal class AndroidRequests {
    private var launched: LocalNetwork.Question? = null
    private var late = false

    /** False while Android is already asking for [question]. */
    fun launch(question: LocalNetwork.Question): Boolean {
        if (launched === question) return false
        if (launched != null) late = true
        launched = question
        return true
    }

    fun failed() { launched = null }

    /** Null when [reply] may be meant for an earlier question. The dialog then stays, to try again. */
    fun answered(reply: LocalNetwork.Reply): LocalNetwork.Question? {
        val asked = launched
        launched = null
        // Android interrupts a second request at once while the first one is still open.
        if (reply == LocalNetwork.Reply.INTERRUPTED || !late) return asked
        late = false
        return null
    }
}

/** Asks for access to the local network while a connection waits. Place once at the app root. */
@Composable
fun LocalNetworkPromptHost() {
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val question by LocalNetwork.question.collectAsState()
    // The question for which Android showed nothing, so only its settings can help.
    var silent by remember { mutableStateOf<LocalNetwork.Question?>(null) }
    val requests = remember { AndroidRequests() }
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
        val reply = LocalNetwork.reply(result, couldAsk, canAsk())
        val asked = requests.answered(reply)
        when (reply) {
            // Good for every connection, also one that began to wait meanwhile.
            LocalNetwork.Reply.ALLOWED -> { asked?.answer?.complete(true); LocalNetwork.question.value?.answer?.complete(true) }
            LocalNetwork.Reply.REFUSED -> asked?.answer?.complete(false)
            LocalNetwork.Reply.SILENT -> if (asked != null) silent = asked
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
                } else if (requests.launch(current)) {
                    couldAsk = canAsk()
                    runCatching { launcher.launch(arrayOf(LocalNetwork.PERMISSION)) }.onFailure { requests.failed(); silent = current }
                }
            } }) { Text(if (settings) "Open settings" else "Continue") }
        },
        dismissButton = { TextButton(onClick = refuse) { Text("Not now") } },
        containerColor = Fx.panel,
    )
}
