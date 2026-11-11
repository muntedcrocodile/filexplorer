package dev.muntedcrocodile.filexplorer.storage

import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.system.ErrnoException
import android.system.OsConstants.*
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resumeWithException

internal class StorageFailure(val failure: Failure) : IOException(failure.message)
internal fun fail(code: FailureCode, message: String): Nothing = throw StorageFailure(Failure(code, message))
internal fun unsupported(message: String): Nothing = fail(FailureCode.UNSUPPORTED, message)
internal fun rawComponent(name: String) {
    if (name.isEmpty() || name == "." || name == ".." || name.any { it == '/' || it == '\u0000' })
        fail(FailureCode.INVALID_INPUT, "A raw single name component is required")
}
internal fun bounds(buffer: ByteArray, offset: Int, length: Int) {
    require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
}
internal suspend fun <T> guarded(location: Location? = null, mutation: Boolean = false, block: suspend () -> T): Outcome<T> {
    return try {
        currentCoroutineContext().ensureActive()
        Outcome.Success(block())
    } catch (e: CancellationException) { throw e
    } catch (e: StorageFailure) { Outcome.Failed(e.failure.copy(location = location))
    } catch (e: SecurityException) { Outcome.Failed(Failure(FailureCode.DENIED, "Access denied by storage", location))
    } catch (e: FileNotFoundException) { Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Storage object not found", location))
    } catch (e: ErrnoException) {
        val code = when (e.errno) {
            EACCES, EPERM -> FailureCode.DENIED
            ENOENT -> FailureCode.NOT_FOUND
            EEXIST, ENOTEMPTY -> FailureCode.CONFLICT
            ELOOP -> FailureCode.UNSUPPORTED
            else -> if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.IO
        }
        Outcome.Failed(Failure(code, "Storage syscall failed (errno ${e.errno})", location))
    } catch (e: OperationCanceledException) {
        currentCoroutineContext().ensureActive()
        Outcome.Failed(Failure(FailureCode.CANCELLED, "Provider cancelled operation", location))
    } catch (e: UnsupportedOperationException) {
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Operation unsupported by storage", location))
    } catch (e: android.os.RemoteException) {
        Outcome.Failed(Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.DISCONNECTED, "Document provider disconnected", location))
    } catch (e: IllegalArgumentException) {
        Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid storage argument or provider URI", location))
    } catch (e: java.nio.file.AccessDeniedException) {
        Outcome.Failed(Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.DENIED,
            "Storage directory access denied", location))
    } catch (e: java.nio.file.NoSuchFileException) {
        Outcome.Failed(Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.NOT_FOUND,
            "Storage object not found", location))
    } catch (e: IOException) {
        Outcome.Failed(Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.IO, "Storage IO failed", location))
    }
}
/** withContext can discard a successful result when cancellation wins dispatch back. */
internal suspend fun <T : AutoCloseable> resourceIo(block: suspend () -> Outcome<T>): Outcome<T> {
    var opened: T? = null
    try {
        return withContext(Dispatchers.IO) { block().also { if (it is Outcome.Success) opened = it.value } }
    } catch (e: CancellationException) {
        opened?.let { runCatching { it.close() } }
        throw e
    }
}
internal fun <T> Outcome<T>.get(): T = when (this) {
    is Outcome.Success -> value
    is Outcome.Failed -> throw StorageFailure(failure)
}
/** A cancellation closes the active descriptor or signals the provider immediately. A provider
 * may still complete a mutation: workers must reconcile journaled intent, not assume rollback.
 * Resource results are closed if cancellation wins delivery. Do not return nested resources.
 */
internal suspend fun <T> cancellableIo(cancel: () -> Unit = {}, block: () -> T): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { runCatching(cancel) }
        Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable {
            if (!continuation.isActive) return@Runnable
            try {
                val value = block()
                continuation.resume(value) { _, lost, _ -> (lost as? AutoCloseable)?.let { runCatching { it.close() } } }
            } catch (e: Exception) { continuation.resumeWithException(e) }
        })
    }
internal suspend fun <T> providerIo(block: (CancellationSignal) -> T): T {
    val signal = CancellationSignal()
    return cancellableIo({ signal.cancel() }) { block(signal) }
}
internal fun validateEvidence(actual: ObjectEvidence, expected: ObjectEvidence, requireRevision: Boolean = true) {
    if (expected.objectToken == null || actual.objectToken == null)
        unsupported("Backend cannot positively identify this object")
    if (actual.objectToken != expected.objectToken) fail(FailureCode.CHANGED, "Object identity changed")
    if (requireRevision && (actual.revisionToken == null || expected.revisionToken == null))
        unsupported("Backend cannot validate an observed revision")
    if (expected.revisionToken != null && actual.revisionToken != expected.revisionToken)
        fail(FailureCode.CHANGED, "Object revision changed")
}
