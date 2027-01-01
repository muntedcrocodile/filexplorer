// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.validateName
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** A place on the session's own connection. [on] puts in the location that the caller used. */
internal fun here(path: String) = Location.Remote("", path)
internal val Entry.path: String get() = (location as Location.Remote).path
internal fun Entry.on(base: Location.Remote) =
    copy(location = base.copy(path = path), name = if (path == "/") base.name else name)

/**
 * One live, authenticated connection speaking a single protocol. Paths are connection-relative
 * absolute paths ("/" = connection root), and entries are [here]. Methods block and throw [FsException].
 */
interface ProtocolSession : Closeable {
    fun listing(path: String): Listing = Listing(list(path))
    /** Interrupt blocking I/O without waiting for a graceful protocol shutdown. */
    fun abort() = close()
    val alive: Boolean
    fun list(path: String): List<Entry>
    fun stat(path: String): Entry
    fun openInput(path: String, offset: Long): InputStream
    /** WebDAV has none: only [writeWithReceipt] can send a file there. */
    fun openOutput(path: String): OutputStream = throw FsException(FsError.UNSUPPORTED, "Cannot open a file for writing here")
    /** Reopen an exclusively created empty stage without creating or truncating a replacement. */
    fun openStage(expected: Entry): OutputStream =
        throw FsException(FsError.UNSUPPORTED, "Cannot verify a staging handle on this server")
    /** Exclusive staging only. WebDAV requires a fresh path and may leave a partial stage on failure. */
    fun writeWithReceipt(path: String, write: (OutputStream) -> Unit): String? {
        openOutput(path).use(write)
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
    /** Deletes only the version in [expected]. WebDAV needs an [isolationName] for a folder. */
    fun deleteObserved(path: String, expected: Entry, isolationName: String? = null) {
        if (!stat(path).isVersion(expected) || expected.etag != null ||
            (expected.type == EntryType.FILE && (expected.size == null || expected.modified == null))) {
            throw FsException(FsError.INVALID, "Cannot confirm the version of ${expected.name}")
        }
        delete(path)
    }
    /** Renames/moves within this connection; refuses to replace an existing target. */
    fun rename(from: String, to: String)
    fun validateComponent(name: String) = validateName(name)
    /** A successful MOVE can reissue both the validator and the modification timestamp. */
    val moveChangesValidators: Boolean get() = false
    /**
     * Checks the protocol's requirements for [expected] at [path] before anything moves. The app's own
     * file at [staged] already exists by then. WebDAV may wait for a fresh weak validator.
     */
    fun checkPublish(path: String, expected: Entry, staged: String) {}
    /** A [stat] for publication. WebDAV briefly waits for a fresh weak validator to become strong. */
    fun statForPublication(path: String): Entry = stat(path)
    /** Only used for an admitted sibling publish. Bound to the [expected] version where the server can check it. */
    fun publishNoReplace(from: String, to: String, expected: Entry) {
        if (!capabilities().publishNoReplace) throw FsException(FsError.UNSUPPORTED, "Safe publication is unavailable here")
        rename(from, to)
    }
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
    /** [expected] is the version recorded immediately after moving the original to the backup. */
    fun deleteBackup(path: String, expected: Entry) = delete(path)
    fun capabilities(): Capabilities

    fun setModified(path: String, millis: Long): Boolean = false
    fun setMode(path: String, mode: Int): Unit = throw FsException(FsError.UNSUPPORTED, "This kind of server has no Unix permissions")
    fun setOwner(path: String, uid: Int?, gid: Int?): Unit = throw FsException(FsError.UNSUPPORTED, "This kind of server has no Unix ownership")
    fun symlink(path: String, target: String): Unit = throw FsException(FsError.UNSUPPORTED, "This kind of server has no symbolic links")
    fun hardlink(existing: String, path: String): Unit = throw FsException(FsError.UNSUPPORTED, "This server cannot create hard links")
}

/** Whether two looks at one path saw the same version in every field. Reading a file can change its access time. */
internal fun Entry.isVersion(expected: Entry) = copy(location = expected.location, accessed = expected.accessed) == expected

internal fun Entry.requireStage(expected: Entry) {
    if (type != EntryType.FILE || size != 0L || (links != null && links != 1L) || !isVersion(expected))
        throw FsException(FsError.EXISTS, "Staging file changed before writing " + expected.path)
}

internal fun exists(path: String): Nothing =
    throw FsException(FsError.EXISTS, "Something named \"${RemotePaths.name(path)}\" already exists here")
