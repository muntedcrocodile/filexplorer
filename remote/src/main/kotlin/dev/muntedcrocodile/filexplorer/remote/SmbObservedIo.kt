package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.CancellationException

/** Observed read/writer call sites ONLY. Translate inside the actual connection mapper,
 * preserving the exact helper Failure and cancellation. No legacy/security/IO policy change.
 * Direct rename/delete must retain their separate post-effect ambiguity behavior.
 */
internal suspend fun <T> smbObservedIo(connection: SmbConnection, mutation: Boolean = false, action: () -> T): T =
    connection.io(mutation) {
        try { action() }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: SftpIoException) { throw SmbIoException(error.failure) }
    }
