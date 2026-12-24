// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * Runs blocking decode work on [dispatcher]. Coroutine cancellation interrupts the worker thread
 * (bounded reads check it) and calls [onCancel] (e.g. `CancellationSignal.cancel()` for
 * provider calls) so the platform call can stop early. [onCancel] is not called when the work
 * finishes normally.
 */
internal suspend fun <T> blockingCancellable(
    dispatcher: CoroutineDispatcher,
    onCancel: () -> Unit = {},
    block: () -> T,
): T = coroutineScope {
    val done = AtomicBoolean(false)
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!done.get()) onCancel()
        }
    }
    try {
        runInterruptible(dispatcher) { block() }
    } finally {
        // Work ended (normally or by failure); only a cancellation before this point signals.
        if (!watcher.isCancelled) done.set(true)
        watcher.cancel()
    }
}
