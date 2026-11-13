package dev.muntedcrocodile.filexplorer.archives

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Retain the owner outside the prompt-cancellable return dispatch. Assignment inside IO
 * does not transfer ownership: only a successfully delivered withContext result does. */
internal suspend fun <T : AutoCloseable> ownedArchiveIo(acquire: suspend () -> T): T {
    var opened: T? = null
    try {
        return withContext(Dispatchers.IO) { acquire().also { opened = it } }
    } catch (failure: Throwable) {
        withContext(NonCancellable + Dispatchers.IO) {
            cleanupAfterFailure(failure) { opened?.close() }
        }
        throw failure
    }
}

/** Cleanup never replaces the primary failure/cancellation or exposes filesystem diagnostics.
 * Failed removal retains its quota reservation, as on an explicit owner.close() failure. */
internal fun cleanupAfterFailure(failure: Throwable, cleanup: () -> Unit) {
    try {
        cleanup()
    } catch (_: Throwable) {
        failure.addSuppressed(ArchiveException(ArchiveCode.UNSUPPORTED))
    }
}

internal fun ownedPassword(password: CharArray?): CharArray? {
    if (password != null && password.size > 128) reject(ArchiveCode.LIMIT)
    return password?.copyOf()
}

internal fun archiveFailure(failure:Throwable):Nothing = when(failure) {
 is kotlinx.coroutines.CancellationException,is ArchiveException,is java.io.InterruptedIOException -> throw failure
 is dev.muntedcrocodile.filexplorer.core.ContentCloseException -> reject(when(failure.failure.code){
  dev.muntedcrocodile.filexplorer.core.FailureCode.AMBIGUOUS_OUTCOME->ArchiveCode.ATTENTION
  dev.muntedcrocodile.filexplorer.core.FailureCode.UNSUPPORTED->ArchiveCode.UNSUPPORTED
  else->ArchiveCode.SOURCE_FAILED
 })
 is org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.LimitException -> reject(ArchiveCode.LIMIT)
 is org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.UnsupportedException -> reject(ArchiveCode.UNSUPPORTED)
 else -> reject(ArchiveCode.CORRUPT_OR_PASSWORD)
}
