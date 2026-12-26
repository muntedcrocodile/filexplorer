// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import android.system.ErrnoException
import android.util.Log
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import javax.net.ssl.SSLException

/**
 * What to show for [e]: what happened and what to do next, never a raw exception message, class
 * name, errno name or protocol code. [name] is the item as the user knows it. [host] is the server
 * involved, or null on this device.
 *
 * Text the app wrote ([FsException], [ExplainedException]) is returned as it is, because it can name
 * kept copies, stages and backups. The result never says that something is unchanged: only the caller
 * can know that and add it. The cause is logged here, without its message.
 */
fun errorText(e: Throwable, name: String, host: String? = null): String {
    logCause(e)
    return describe(e, name, host)
}

/**
 * [errorText] for places with one line of space: a few words without a full stop. Text the app wrote
 * for one particular situation is not shortened, since it can name files the user has to check.
 */
fun shortErrorText(e: Throwable): String {
    logCause(e)
    for (t in chain(e)) {
        (t as? FsException)?.failure?.let { return it.short }
        ownText(t)?.let { return it }
    }
    return (failureOf(e) ?: Failure.OTHER).short
}

/** [e] as an [FsException] with [errorText]'s wording. Use this instead of building one from `e.message`. */
fun asFsException(e: Throwable, name: String, host: String? = null): FsException {
    if (e is FsException) return e
    val explained = chain(e).firstOrNull { ownText(it) != null }
        ?: return FsException(failureOf(e) ?: Failure.OTHER, name, e, host)
    return FsException((explained as? FsException)?.error ?: FsError.IO, describe(e, name, host), e)
}

/** An [IOException] whose message the app wrote for the user, for code whose callers catch [IOException]. */
open class ExplainedException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The host to pass when a server is involved but its name is not at hand. */
const val THE_SERVER = "the server"

private const val THIS_ITEM = "this item"

/** The failures with shared wording. [error] is what callers branch on. */
enum class Failure(val error: FsError, internal val short: String) {
    DENIED(FsError.ACCESS_DENIED, "Not allowed"),
    READ_ONLY(FsError.ACCESS_DENIED, "Read-only location"),
    GONE(FsError.NOT_FOUND, "No longer exists"),
    /** Creating or moving to a name: the source or the place it goes to is missing. */
    PLACE_GONE(FsError.NOT_FOUND, "No longer exists"),
    BROKEN_LINK(FsError.IO, "Link target is missing"),
    LINK_LOOP(FsError.IO, "Link cannot be followed"),
    EXISTS(FsError.EXISTS, "Already exists"),
    NOT_EMPTY(FsError.NOT_EMPTY, "Not empty"),
    NOT_DIRECTORY(FsError.NOT_DIRECTORY, "Not a folder"),
    IS_DIRECTORY(FsError.IS_DIRECTORY, "Is a folder"),
    FULL(FsError.IO, "Not enough free space"),
    TOO_LARGE(FsError.IO, "Too large for this location"),
    NOT_ACCEPTED(FsError.INVALID, "Not accepted here"),
    NAME_TOO_LONG(FsError.INVALID, "Name too long"),
    UNSUPPORTED(FsError.UNSUPPORTED, "Not supported here"),
    SPECIAL_FILE(FsError.UNSUPPORTED, "Not a regular file"),
    IN_USE(FsError.IO, "In use"),
    STORAGE(FsError.IO, "Storage error"),
    STORAGE_GONE(FsError.IO, "Storage not available"),
    PROVIDER(FsError.IO, "Refused by the provider"),
    UNKNOWN_HOST(FsError.DISCONNECTED, "Server not found"),
    UNREACHABLE(FsError.DISCONNECTED, "Server not reachable"),
    TIMEOUT(FsError.DISCONNECTED, "No answer in time"),
    LOST(FsError.DISCONNECTED, "Connection lost"),
    TLS(FsError.DISCONNECTED, "No secure connection"),
    SIGN_IN(FsError.AUTH, "Sign-in not accepted"),
    /** HTTP 409. */
    CONFLICT(FsError.IO, "Changed on the server"),
    /** HTTP 5xx. */
    SERVER_FAULT(FsError.IO, "Server problem"),
    /** A status with no better meaning. */
    REFUSED(FsError.IO, "Refused by the server"),
    ARCHIVE_UNSUPPORTED(FsError.UNSUPPORTED, "Unsupported archive"),
    ARCHIVE_DAMAGED(FsError.IO, "Damaged or incomplete"),
    OTHER(FsError.IO, "Something went wrong");

    fun text(name: String, host: String? = null): String {
        val item = if (name.isBlank()) THIS_ITEM else "\"${visibleName(name)}\""
        val server = host ?: THE_SERVER
        return when (this) {
            DENIED -> if (host == null) "FileXplorer is not allowed to use $item. Check Storage access in Settings."
                else "Your account on $server is not allowed to do this with $item."
            READ_ONLY -> "This location is read-only. Choose another one."
            GONE -> "${start(item)} no longer exists. Refresh to update the list."
            PLACE_GONE -> "${start(item)}, or the place it goes to, no longer exists. Refresh to update the list."
            BROKEN_LINK -> "${start(item)} is a link, and what it points to no longer exists."
            LINK_LOOP -> "${start(item)} is a link that cannot be followed."
            EXISTS -> "${start(item)} already exists here. Choose another name."
            NOT_EMPTY -> "${start(item)} is not empty. Check what is inside, then try again."
            NOT_DIRECTORY -> "${start(item)} is not a folder. Refresh to update the list."
            IS_DIRECTORY -> "${start(item)} is a folder, not a file. Refresh to update the list."
            FULL -> if (host == null) "There is not enough free space for $item. Free up space and try again."
                else "${start(server)} is out of space. Free up space there and try again."
            TOO_LARGE -> "${start(item)} is too large for this location. Choose another one."
            NOT_ACCEPTED -> "This location does not accept this for $item. Check the name and try again."
            NAME_TOO_LONG -> "The name of $item is too long for this location. Choose a shorter one."
            UNSUPPORTED -> "${if (host == null) "This location" else start(server)} does not support this for $item."
            SPECIAL_FILE -> "${start(item)} is not a regular file, so it cannot be opened."
            IN_USE -> "${start(item)} is in use${if (host == null) ". Close it" else " on $server. Close it there"} and try again."
            STORAGE -> "The storage reported an error while using $item. Check the storage and try again."
            STORAGE_GONE -> "The storage that holds $item is not available. Check that it is connected and try again."
            PROVIDER -> "The provider of $item could not do this. Refresh and try again."
            UNKNOWN_HOST -> "Cannot find $server. Check the address and your network."
            UNREACHABLE -> "Cannot reach $server. It may be off or blocked."
            TIMEOUT -> "${start(server)} did not answer in time. Retry, or check that the server is running."
            LOST -> "The connection to $server was lost. Check your network and retry."
            TLS -> "A secure connection to $server could not be set up. Check the address and the server's certificate."
            SIGN_IN -> "${start(server)} did not accept the user name or password. Check them in the connection settings."
            CONFLICT -> "The server could not do this because $item or the place that holds it changed. Refresh and try again."
            SERVER_FAULT -> "${start(server)} had a problem of its own. Try again later."
            REFUSED -> "${start(server)} refused to do this with $item. Refresh and try again."
            ARCHIVE_UNSUPPORTED -> "FileXplorer cannot open this kind of archive. It opens ZIP, 7z, TAR, TAR.GZ, TAR.XZ and TAR.BZ2."
            ARCHIVE_DAMAGED -> "${start(item)} is damaged or incomplete. Copy or download it again."
            OTHER -> "Could not finish this with $item. Try again."
        }
    }

    // Only these two begin with a word of ours. A host or file name keeps its own case.
    private fun start(s: String) = if (s == THIS_ITEM || s == THE_SERVER) s.replaceFirstChar { it.uppercaseChar() } else s
}

/** For a caller with its own limit, for example the editor. [limit] is already formatted. */
fun tooLargeText(name: String, limit: String): String =
    "\"${visibleName(name)}\" is too large to open here (limit $limit)."

/** [errorText] without the log, for wording that goes into another exception. */
internal fun describe(e: Throwable, name: String, host: String? = null, errno: (Throwable) -> Int? = ::errnoOf): String =
    chain(e).firstNotNullOfOrNull(::ownText) ?: (failureOf(e, errno) ?: Failure.OTHER).text(name, host)

private fun chain(e: Throwable) = generateSequence(e) { it.cause }.take(16)

private fun ownText(e: Throwable): String? =
    if (e is FsException || e is ExplainedException) e.message?.takeIf { it.isNotBlank() } else null

/** The known failure behind [e], outermost first: a socket error also has an errno, which says less. */
internal fun failureOf(e: Throwable, errno: (Throwable) -> Int? = ::errnoOf): Failure? = chain(e).firstNotNullOfOrNull { t ->
    when (t) {
        is FsException -> t.failure
        is SSLException -> Failure.TLS
        is UnknownHostException -> Failure.UNKNOWN_HOST
        is SocketTimeoutException -> Failure.TIMEOUT
        is ConnectException, is NoRouteToHostException -> Failure.UNREACHABLE
        is SocketException -> Failure.LOST
        is SecurityException -> Failure.DENIED
        is NoSuchFileException -> Failure.GONE
        is AccessDeniedException -> Failure.DENIED
        is FileAlreadyExistsException -> Failure.EXISTS
        is DirectoryNotEmptyException -> Failure.NOT_EMPTY
        else -> errno(t)?.let(::errnoFailure)
    }
}

/** Linux errno values. Android's OsConstants are zero in host unit tests. */
internal object Errno {
    const val EPERM = 1
    const val ENOENT = 2
    const val EIO = 5
    const val ENXIO = 6
    const val EACCES = 13
    const val EBUSY = 16
    const val EEXIST = 17
    const val EXDEV = 18
    const val ENODEV = 19
    const val ENOTDIR = 20
    const val EISDIR = 21
    const val EINVAL = 22
    const val ETXTBSY = 26
    const val EFBIG = 27
    const val ENOSPC = 28
    const val EROFS = 30
    const val ENAMETOOLONG = 36
    const val ENOSYS = 38
    const val ENOTEMPTY = 39
    const val ELOOP = 40
    const val EOPNOTSUPP = 95
    const val ENOTCONN = 107
    const val EDQUOT = 122
}

internal fun errnoFailure(errno: Int): Failure? = when (errno) {
    Errno.EACCES, Errno.EPERM -> Failure.DENIED
    Errno.EROFS -> Failure.READ_ONLY
    Errno.ENOENT -> Failure.GONE
    Errno.EEXIST -> Failure.EXISTS
    Errno.ENOTEMPTY -> Failure.NOT_EMPTY
    Errno.ENOTDIR -> Failure.NOT_DIRECTORY
    Errno.EISDIR -> Failure.IS_DIRECTORY
    Errno.ENOSPC, Errno.EDQUOT -> Failure.FULL
    Errno.EFBIG -> Failure.TOO_LARGE
    Errno.EINVAL -> Failure.NOT_ACCEPTED
    Errno.ENAMETOOLONG -> Failure.NAME_TOO_LONG
    Errno.ENOSYS, Errno.EOPNOTSUPP, Errno.EXDEV -> Failure.UNSUPPORTED
    Errno.ENXIO -> Failure.SPECIAL_FILE
    Errno.ELOOP -> Failure.LINK_LOOP
    Errno.EBUSY, Errno.ETXTBSY -> Failure.IN_USE
    Errno.EIO -> Failure.STORAGE
    Errno.ENODEV, Errno.ENOTCONN -> Failure.STORAGE_GONE
    else -> null
}

/** Why opening a path failed. [exists] is a lookup that does not follow links. */
internal fun openFailure(errno: Int?, exists: Boolean, creating: Boolean = false): Failure = when {
    errno == Errno.ENOENT && exists -> Failure.BROKEN_LINK
    errno == Errno.ENOENT && creating -> Failure.PLACE_GONE
    errno != null -> errnoFailure(errno) ?: Failure.OTHER
    exists -> Failure.OTHER
    else -> if (creating) Failure.PLACE_GONE else Failure.GONE
}

// Another process (a document provider) can pass on only the message: "open failed: ENOSPC (No space left on device)".
private val failedWith = Regex("""failed: (E[A-Z0-9]+) \(""")
private val errnoNames = mapOf(
    "EPERM" to Errno.EPERM, "ENOENT" to Errno.ENOENT, "EIO" to Errno.EIO, "ENXIO" to Errno.ENXIO,
    "EACCES" to Errno.EACCES, "EBUSY" to Errno.EBUSY, "EEXIST" to Errno.EEXIST, "EXDEV" to Errno.EXDEV,
    "ENODEV" to Errno.ENODEV, "ENOTDIR" to Errno.ENOTDIR, "EISDIR" to Errno.EISDIR, "EINVAL" to Errno.EINVAL,
    "ETXTBSY" to Errno.ETXTBSY, "EFBIG" to Errno.EFBIG, "ENOSPC" to Errno.ENOSPC, "EROFS" to Errno.EROFS,
    "ENAMETOOLONG" to Errno.ENAMETOOLONG, "ENOSYS" to Errno.ENOSYS, "ENOTEMPTY" to Errno.ENOTEMPTY,
    "ELOOP" to Errno.ELOOP, "EOPNOTSUPP" to Errno.EOPNOTSUPP, "ENOTCONN" to Errno.ENOTCONN, "EDQUOT" to Errno.EDQUOT,
)

// File channels and java.nio.file report only the system's sentence.
private val errnoSentences = mapOf(
    "No space left on device" to Errno.ENOSPC,
    "Disk quota exceeded" to Errno.EDQUOT,
    "Quota exceeded" to Errno.EDQUOT,
    "File too large" to Errno.EFBIG,
    "Read-only file system" to Errno.EROFS,
    "I/O error" to Errno.EIO,
    "Input/output error" to Errno.EIO,
    "Permission denied" to Errno.EACCES,
    "Operation not permitted" to Errno.EPERM,
)

internal fun errnoOf(e: Throwable): Int? {
    if (e is ErrnoException && e.errno != 0) return e.errno
    val text = (if (e is FileSystemException) e.reason else e.message) ?: return null
    return failedWith.find(text)?.let { errnoNames[it.groupValues[1]] } ?: errnoSentences[text]
}

private val protocolStatus = Regex("""\bSTATUS_[A-Z_]+|\bHTTP \d{3}\b""")

/**
 * The cause chain for the log: types, errno numbers and protocol statuses. Messages are left out
 * because they carry paths, addresses and server text. Null when the app wrote everything.
 */
internal fun causeSummary(e: Throwable, errno: (Throwable) -> Int? = ::errnoOf): String? {
    val causes = chain(e).toList()
    if (causes.all { it is FsException || it is ExplainedException }) return null
    return causes.joinToString(" < ") { t ->
        val detail = when (t) {
            is FsException -> t.error.name
            else -> errno(t)?.let { "errno $it" } ?: t.message?.let { protocolStatus.find(it)?.value }
        }
        t.javaClass.name.substringAfterLast('.') + if (detail == null) "" else " ($detail)"
    }
}

@Volatile private var logged = WeakReference<Throwable>(null)

/** Once per failure, since a screen can ask for the same text on every redraw. */
private fun logCause(e: Throwable) {
    if (logged.get() === e) return
    logged = WeakReference(e)
    causeSummary(e)?.let { Log.w("FXError", it) }
}
