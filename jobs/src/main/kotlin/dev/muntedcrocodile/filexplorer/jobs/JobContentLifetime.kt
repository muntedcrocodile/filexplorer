package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*

/** External job consumer only: the actual read call has returned before finally.
 * Legacy resources keep legacy close; this never supplies STRICT/admission/disposal
 * authority. Genuine async issuers retain any failed close independently. */
internal suspend inline fun <R> ContentReader.useJobInput(block: (ContentReader) -> R): R =
    useContent({ actual -> withContext(NonCancellable) { withContext(Dispatchers.IO) { actual.closeContent() } } }, block)
