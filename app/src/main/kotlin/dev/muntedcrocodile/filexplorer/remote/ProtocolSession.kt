// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.validateName
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

data class RemoteListing(val entries: List<RemoteStat>, val complete: Boolean = true)

/** Metadata as one protocol reported it. Null = not reported. */
data class RemoteStat(
    /** Connection-relative absolute path. */
    val path: String,
    val name: String,
    val type: EntryType,
    val size: Long? = null,
    val modified: Long? = null,
    val accessed: Long? = null,
    val changed: Long? = null,
    val mode: Int? = null,
    val uid: Int? = null,
    val gid: Int? = null,
    val links: Long? = null,
    val linkTarget: String? = null,
    val targetType: EntryType? = null,
    val etag: String? = null,
    val mimeType: String? = null,
    /** SMB file index, scoped to the connected volume. */
    val inode: Long? = null,
    /** Raw SMB FILETIME values (100 ns ticks). Epoch milliseconds lose version changes. */
    val smbWriteTime: Long? = null,
    val smbChangeTime: Long? = null,
)

/**
 * One live, authenticated connection speaking a single protocol. Paths are connection-relative
 * absolute paths ("/" = connection root). Methods block and throw [FsException].
 */
interface ProtocolSession : Closeable {
    fun listing(path: String): RemoteListing = RemoteListing(list(path))
    /** Interrupt blocking I/O without waiting for a graceful protocol shutdown. */
    fun abort() = close()
    val alive: Boolean
    fun list(path: String): List<RemoteStat>
    fun stat(path: String): RemoteStat
    fun openInput(path: String, offset: Long): InputStream
    /** [append] = continue an existing file at its current end (resume). */
    fun openOutput(path: String, append: Boolean): OutputStream
    /** Reopen an exclusively created empty stage without creating or truncating a replacement. */
    fun openStage(expected: RemoteStat): OutputStream =
        throw FsException(FsError.UNSUPPORTED, "Cannot verify a staging handle on this server")
    /** Exclusive staging only. WebDAV requires a fresh path and may leave a partial stage on failure. */
    fun writeWithReceipt(path: String, write: (OutputStream) -> Unit): String? {
        openOutput(path, append = false).use(write)
        return null
    }
    fun mkdir(path: String)
    /** Creates an empty file; fails with EXISTS when something is already there. */
    fun createFile(path: String)
    /** See [dev.muntedcrocodile.filexplorer.fs.FileSystem.checkNewFile]. */
    fun checkNewFile(path: String) {}
    /**
     * Requests deletion of a file, link or empty folder. Only [Capabilities.emptyOnlyDelete]
     * guarantees backend enforcement. WebDAV checks listings before and after isolation,
     * then sends recursive DELETE. Hidden or late members can be removed.
     */
    fun delete(path: String)
    /** Supply the journalled WebDAV isolation sibling. Other protocols ignore it. */
    fun delete(path: String, isolationName: String?) = delete(path)
    /** Renames/moves within this connection; refuses to replace an existing target. */
    fun rename(from: String, to: String)
    fun validateComponent(name: String) = validateName(name)
    /** A successful MOVE can reissue both the validator and the modification timestamp. */
    val moveChangesValidators: Boolean get() = false
    /** Check protocol requirements for both entries before moving either one. */
    fun checkPublish(type: EntryType, etag: String?) {}
    /** As [checkPublish], for the version of [expected] at [path]. WebDAV may wait for a fresh weak validator. */
    fun checkPublish(path: String, expected: Entry) = checkPublish(expected.type, expected.etag)
    /** As [checkPublish], naming the app's own file at [staged] that already exists by then. */
    fun checkPublish(path: String, expected: Entry, staged: String) = checkPublish(path, expected)
    /** A [stat] for publication. WebDAV briefly waits for a fresh weak validator to become strong. */
    fun statForPublication(path: String): RemoteStat = stat(path)
    /** Only used for an admitted sibling publish. Bind server validators where available. */
    fun publishNoReplace(from: String, to: String, etag: String?) {
        if (!capabilities().publishNoReplace) throw FsException(FsError.UNSUPPORTED, "Safe publication is unavailable here")
        rename(from, to)
    }
    /** As [publishNoReplace], bound to the full [expected] version where the protocol uses it. */
    fun publishNoReplace(from: String, to: String, expected: Entry) = publishNoReplace(from, to, expected.etag)
    /** Move the original to its private, random backup name. */
    fun setAside(from: String, to: String, expected: Entry) = publishNoReplace(from, to, expected)
    /** Whether the server itself guaranteed that the last published name was free. */
    val nameGuaranteed: Boolean get() = true
    /** Restore a confirmed backup without overwriting a competing entry. */
    fun restoreBackup(from: String, to: String, type: EntryType) = rename(from, to)
    /**
     * Before a backup is put back at [path] after a lost connection. A request from before the loss can
     * still arrive, so this throws unless the server was seen to refuse every rename to a taken name.
     */
    fun checkRestore(path: String) {}
    /** Delete a backup when only its validator is known. */
    fun deleteBackup(path: String, etag: String?) = delete(path)
    /**
     * [expected] is the version recorded immediately after moving the original to the backup.
     * Sessions that only check validators inherit their `(path, etag)` behaviour.
     */
    fun deleteBackup(path: String, expected: Entry) = deleteBackup(path, expected.etag)
    fun capabilities(): Capabilities

    fun setModified(path: String, millis: Long): Boolean = false
    fun setMode(path: String, mode: Int): Unit = throw FsException(FsError.UNSUPPORTED, "This kind of server has no Unix permissions")
    fun setOwner(path: String, uid: Int?, gid: Int?): Unit = throw FsException(FsError.UNSUPPORTED, "This kind of server has no Unix ownership")
    fun symlink(path: String, target: String): Unit = throw FsException(FsError.UNSUPPORTED, "This kind of server has no symbolic links")
    fun hardlink(existing: String, path: String): Unit = throw FsException(FsError.UNSUPPORTED, "This server cannot create hard links")
    /** Server-side copy without downloading; false when the protocol cannot. */
    fun copy(from: String, to: String): Boolean = false

    /** Replaces file contents; true when the replacement was atomic. */
    fun replaceContents(path: String, write: (OutputStream) -> Unit): Boolean {
        openOutput(path, append = false).use(write)
        return false
    }
}

internal fun RemoteStat.requireStage(expected: RemoteStat) {
    if (type != EntryType.FILE || size != 0L || (links != null && links != 1L) ||
        copy(accessed = null) != expected.copy(accessed = null)) {
        throw FsException(FsError.EXISTS, "Staging file changed before writing " + expected.path)
    }
}

internal fun exists(error: FsError, path: String): Nothing = throw FsException(error, when (error) {
    FsError.EXISTS -> "Something named \"${RemotePaths.name(path)}\" already exists here"
    else -> path
})
