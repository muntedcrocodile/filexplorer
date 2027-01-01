// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Readers exist only during the callback, on the session performing the moves. */
typealias PublicationVerifier = (location: Location, open: () -> InputStream) -> Unit

enum class EntryType(val glyph: Char) {
    DIRECTORY('d'), FILE('-'), SYMLINK('l'), FIFO('p'), SOCKET('s'), CHAR_DEVICE('c'), BLOCK_DEVICE('b'), OTHER('?')
}

/**
 * One directory entry with the metadata the backend actually reported.
 * Null means "not reported"; [synthetic] names fields a backend derived rather than read
 * (for example a mode synthesized from provider flags). Unknown is never zero.
 */
data class Entry(
    val location: Location,
    val name: String,
    val type: EntryType,
    val size: Long? = null,
    /** Modification time, epoch milliseconds. */
    val modified: Long? = null,
    /** Permission bits (07777), without the file-type bits. */
    val mode: Int? = null,
    val links: Long? = null,
    val uid: Int? = null,
    val gid: Int? = null,
    val owner: String? = null,
    val group: String? = null,
    val linkTarget: String? = null,
    /** Type of the final symlink target when the link resolves. */
    val targetType: EntryType? = null,
    /** 512-byte blocks allocated. */
    val blocks: Long? = null,
    val inode: Long? = null,
    val device: Long? = null,
    val accessed: Long? = null,
    val changed: Long? = null,
    val mimeType: String? = null,
    val synthetic: Set<String> = emptySet(),
    /** Opaque server validator, including quotes and any weak prefix. */
    val etag: String? = null,
    /** Raw SMB FILETIME values (100 ns ticks). Epoch milliseconds lose version changes. */
    val smbWriteTime: Long? = null,
    val smbChangeTime: Long? = null,
) {
    val isDirectory get() = type == EntryType.DIRECTORY || (type == EntryType.SYMLINK && targetType == EntryType.DIRECTORY)
    val isHidden get() = name.startsWith(".")
}

data class Listing(
    val entries: List<Entry>,
    /** Sum of [Entry.blocks] when the backend reports blocks. */
    val totalBlocks: Long? = entries.takeIf { list -> list.isNotEmpty() && list.all { it.blocks != null } }?.sumOf { it.blocks!! },
    /** False when enumeration was partial (some entries could not be read). */
    val complete: Boolean = true,
    /** Backend note shown above the listing, e.g. Storage Scopes visibility limits. */
    val note: String? = null,
)

data class Capabilities(
    val write: Boolean = false,
    val rename: Boolean = false,
    val chmod: Boolean = false,
    val chown: Boolean = false,
    val symlink: Boolean = false,
    val hardlink: Boolean = false,
    val setModified: Boolean = false,
    /** Replacement through a staged sibling + rename. */
    val atomicReplace: Boolean = false,
    /** Same-backend move without copying. */
    val nativeMove: Boolean = false,
    /** A real local shell can start in this directory. */
    val localShell: Boolean = false,
    /** Why a capability is limited, shown to the user. */
    val note: String? = null,
    /** Why the location could not be reached. The other values are then only cautious defaults. */
    val unreachable: String? = null,
    /** Can publish a staged regular file without overwriting another entry. */
    val publishNoReplace: Boolean = false,
    /** Can retain a recoverable backup during replacement. Does not imply atomicity. */
    val recoverableReplace: Boolean = false,
    /** A new destination may be visible before all staged bytes have been copied. */
    val publishByCopy: Boolean = false,
    /** The backend itself refuses to delete a directory containing any children. */
    val emptyOnlyDelete: Boolean = false,
    /**
     * For a file just published: the backend did not guarantee that its name was free. The file
     * may have replaced one that nobody saw, so a move must keep its source.
     */
    val mayOverwrite: Boolean = false,
    /** A finished write may exist only in the server's or provider's memory (ADR-0013). */
    val unflushedWrites: Boolean = false,
)

enum class FsError { NOT_FOUND, ACCESS_DENIED, EXISTS, NOT_EMPTY, NOT_DIRECTORY, IS_DIRECTORY, UNSUPPORTED, INVALID, DISCONNECTED, CANCELLED, AUTH, IO }

/**
 * The message is shown to the user, so never build it from another exception's message. Pass that
 * exception as the cause and take the wording from a [Failure], [asFsException] or [errorText].
 */
class FsException private constructor(
    val error: FsError, message: String, cause: Throwable?,
    /** Set when the message is shared wording rather than text for one particular situation. */
    internal val failure: Failure?,
) : Exception(message, cause) {
    constructor(error: FsError, message: String, cause: Throwable? = null) : this(error, message, cause, null)
    constructor(failure: Failure, name: String, cause: Throwable? = null, host: String? = null) :
        this(failure.error, failure.text(name, host), cause, failure)

    /** User-facing description. */
    val userMessage: String get() = message ?: Failure.OTHER.text("")
}

/**
 * A storage backend. Every method may block; call from Dispatchers.IO.
 * Implementations throw [FsException] with an accurate [FsError].
 */
interface FileSystem {
    fun handles(location: Location): Boolean

    fun list(dir: Location): Listing
    fun stat(location: Location): Entry
    /** Parent location, or null when [location] is a root/grant/connection/archive boundary. */
    fun parent(location: Location): Location?
    fun child(dir: Location, name: String): Location
    /** The path that stays the same for the volume of [location] whenever Android mounts it, or null if there is none. */
    fun volume(location: Location): String? = null
    fun capabilities(location: Location): Capabilities

    fun openInput(location: Location, offset: Long = 0): InputStream
    /** Creates or truncates the file and returns a stream writing it. */
    fun openOutput(location: Location): OutputStream
    /**
     * Writes only to an exclusive, job-owned staging name. Never pass a final destination.
     * WebDAV requires an unused address and creates it conditionally. For other backends
     * supply the stage already created with [createFile]. A failed writer can leave partial
     * staging data. Verify the stage before [publishNoReplace] or [replaceRecoverably].
     * Returns the successful write response ETag when available.
     */
    fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? {
        openOutput(location).use(write)
        return null
    }
    /** Opens an existing file for appending (resume support); default unsupported. */
    fun openAppend(location: Location): OutputStream = throw FsException(FsError.UNSUPPORTED, "Append not supported")

    fun createDirectory(dir: Location, name: String): Location
    fun createFile(dir: Location, name: String): Location
    /**
     * Call before staging a file that will be published as [target]. Fails before anything is
     * written if the server could replace an existing file, or if that cannot be found out.
     */
    fun checkNewFile(target: Location) {}
    /**
     * Requests deletion of a file, link or empty directory. When [Capabilities.emptyOnlyDelete]
     * is false, SAF and WebDAV rely on listings. A recursive delete removes members
     * hidden from those listings. SAF can also delete a child created after the last
     * listing. Keep source folders during copy-move on these backends.
     */
    fun delete(location: Location)

    /** Delete only the version observed by the caller. Backends issuing validators must
     * bind them to the mutation instead of substituting a newer value from stat(). */
    fun deleteObserved(expected: Entry) {
        if (expected.etag != null || (expected.location !is Location.Document &&
                (expected.device == null || expected.inode == null))) {
            throw FsException(FsError.UNSUPPORTED, "Cannot guard deletion of ${expected.name}")
        }
        val current = stat(expected.location)
        if (current.copy(accessed = expected.accessed) != expected)
            throw FsException(FsError.INVALID, "Changed before deletion: ${expected.name}")
        delete(expected.location)
    }

    /** WebDAV callers can journal the exact sibling name before isolating a collection. */
    fun delete(location: Location, isolationName: String?) = delete(location)
    /** Jobs must also bind the isolation MOVE to the validator from [expected]. */
    fun delete(location: Location, isolationName: String, expected: Entry) {
        throw FsException(FsError.UNSUPPORTED, "Cannot condition collection deletion")
    }
    /**
     * Ordinary local rename and native move on FUSE may reserve a destination before
     * renaming. A writer replacing the reservation after the last check is overwritten.
     * Use [publishNoReplace] to install a stage.
     */
    fun rename(location: Location, newName: String): Location
    /** Same-backend move; returns null when this backend cannot move directly (caller copies). */
    fun move(location: Location, newParent: Location, newName: String): Location? = null

    /**
     * Publishes a closed, verified, caller-owned sibling under [newName], consuming [staged]
     * on success. Never replaces an occupied name. Check [Capabilities.publishNoReplace]
     * on the parent first. A provider may have to copy into a newly created document, so
     * publication need not be atomic. Journal the final name before calling, especially when
     * [Capabilities.publishByCopy] is true. On ambiguous failure reconcile both names before retry.
     */
    fun publishNoReplace(staged: Location, newName: String): Location =
        throw FsException(FsError.UNSUPPORTED, "Exclusive publication unavailable")

    /** Recover a checked backup exclusively, preserving metadata on copy rollback. */
    fun restoreBackupExclusive(backup: Entry, name: String) {
        throw FsException(FsError.UNSUPPORTED, "Exclusive restoration unavailable")
    }

    /** For a visible copy, record the new identity before writing. Other modes report the completed entry. */
    fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit): Location =
        publishNoReplace(staged, newName).also { onCreated(stat(it)) }

    /**
     * Publishes a verified sibling in place of the exact [expected] entry approved for
     * replacement. Persist a unique [backupName] before calling for crash recovery. The
     * original moves there first and is restored without overwrite if publication fails.
     * A failure can leave the backup or a committed destination. Reconcile all three names,
     * never blindly retry, delete or truncate. This is neither atomic nor proof of durability.
     *
     * [verifyOriginal] runs against the moved backup before publication. Throwing
     * rejects the replacement and attempts the same no-overwrite rollback.
     * Pass [expectedStage] from verification to reject drift before either move.
     * [verifyPublished] and [onCommitted] must succeed before backup cleanup.
     * Use only the supplied openers for verification. Do not retain them.
     *
     * [beforeRollback] lets a job persist rollback intent before any restore operation. If it fails, the restore still runs.
     * On remote backends this checks all reported metadata at the chosen address
     * (ADR 0012). Use unique random, job-owned staging and backup names. Path-based
     * cleanup can race another writer to those names. This is not a privilege
     * boundary because that writer could already remove entries in this directory.
     */
    fun replaceRecoverably(
        staged: Location,
        expected: Entry,
        backupName: String = ".fx-backup-${UUID.randomUUID()}",
        expectedStage: Entry? = null,
        verifyOriginal: PublicationVerifier? = null,
        verifyPublished: PublicationVerifier? = null,
        beforeRollback: (() -> Unit)? = null,
        onCommitted: ((Entry) -> Unit)? = null,
    ): Location = throw FsException(FsError.UNSUPPORTED, "Recoverable replacement unavailable")

    fun setModified(location: Location, millis: Long): Boolean = false
    fun setMode(location: Location, mode: Int): Unit = throw FsException(FsError.UNSUPPORTED, "chmod is not supported here")
    fun setOwner(location: Location, uid: Int?, gid: Int?): Unit = throw FsException(FsError.UNSUPPORTED, "chown is not supported here")
    fun createSymlink(dir: Location, name: String, target: String): Location = throw FsException(FsError.UNSUPPORTED, "Symbolic links are not supported here")
    fun createHardLink(dir: Location, name: String, existing: Location): Location = throw FsException(FsError.UNSUPPORTED, "Hard links are not supported here")

    /**
     * Replaces the contents of an existing (or new) file. Backends with [Capabilities.atomicReplace]
     * write a staged sibling and rename it over the target; others truncate and write in place.
     * Returns true when the replacement was atomic.
     */
    fun replaceContents(location: Location, write: (OutputStream) -> Unit): Boolean {
        openOutput(location).use(write)
        return false
    }

    /** Real filesystem path usable by a local shell or other processes, if any. */
    fun localPath(location: Location): String? = null

    /** Ancestors for the path bar, root first, ending with [location]. */
    fun breadcrumbs(location: Location): List<Location> {
        val chain = ArrayList<Location>()
        var current: Location? = location
        while (current != null && chain.size < 256) { chain.add(current); current = parent(current) }
        return chain.reversed()
    }
}

/** Registry of backends; feature packages register theirs at app start. */
object FileSystems {
    private val backends = CopyOnWriteArrayList<FileSystem>()

    fun register(fs: FileSystem) { backends.add(0, fs) }

    fun of(location: Location): FileSystem = backends.firstOrNull { it.handles(location) }
        ?: throw FsException(FsError.UNSUPPORTED, "No backend for ${location.display}")
}

/** All moves, including restoration, must use a backend no-overwrite operation. */
internal class SiblingPublisher(
    private val caps: Capabilities,
    private val stat: (Location) -> Entry,
    private val move: (Entry, String) -> Location,
    private val remove: (Entry) -> Unit,
    private val preflight: (Entry) -> Unit = {},
    private val validateComponent: (String) -> Unit = ::validateName,
    private val moveChangesValidators: Boolean = false,
    private val install: ((Entry, String) -> Installed)? = null,
    open: (Location) -> InputStream = { error("No verification reader") },
    private val openExpected: (Entry) -> InputStream = { open(it.location) },
    private val restore: (Location, String, EntryType) -> Unit = { backup, name, _ -> move(stat(backup), name) },
    /** Throws once the user cancelled the job. Called only where stopping leaves or restores the original. */
    private val checkCancelled: () -> Unit = { RemoteCancellation.current?.checkStopRequested() },
) {
    /** A verified exclusive copy has a new identity. A rename preserves the stage identity. */
    data class Installed(val location: Location, val copyReceipt: Entry? = null)

    private fun installStage(stage: Entry, name: String) =
        install?.invoke(stage, name) ?: Installed(move(stage, name))

    private fun supported(e: Entry) {
        validateComponent(e.name)
        if (e.type != EntryType.FILE && !(e.type == EntryType.SYMLINK && caps.symlink)) {
            throw FsException(FsError.UNSUPPORTED, "Cannot publish this type of entry here")
        }
        preflight(e)
    }

    private fun requireVersion(expected: Entry, actual: Entry, moved: Boolean = false) {
        // Rename can change ctime and the name. Reads can change atime.
        val checkValidators = !moved || !moveChangesValidators
        if ((!moved && (expected.location != actual.location || expected.name != actual.name ||
                expected.changed != actual.changed || expected.smbChangeTime != actual.smbChangeTime)) ||
            expected.type != actual.type || expected.device != actual.device || expected.inode != actual.inode ||
            expected.size != actual.size || expected.smbWriteTime != actual.smbWriteTime ||
            (checkValidators && (expected.modified != actual.modified || !sameValidator(expected, actual))) ||
            expected.mode != actual.mode || expected.uid != actual.uid || expected.gid != actual.gid ||
            (expected.links != null && expected.links != actual.links) || expected.linkTarget != actual.linkTarget) {
            throw FsException(FsError.EXISTS, "Entry changed: ${expected.name}")
        }
    }

    fun publish(staged: Location, name: String, expected: Entry? = null, onCreated: ((Entry) -> Unit)? = null): Location {
        validateComponent(name)
        validateComponent(staged.name)
        if (!caps.publishNoReplace) throw FsException(FsError.UNSUPPORTED, "Safe publication is unavailable here")
        val incoming = stat(staged)
        if (expected != null) requireVersion(expected, incoming)
        supported(incoming)
        if (incoming.name == name) throw FsException(FsError.EXISTS, "Already exists: $name")
        val installed = installStage(incoming, name)
        if (onCreated != null) {
            try {
                val receipt = stat(installed.location)
                if (receipt.location != installed.location || receipt.name != name) {
                    throw FsException(FsError.IO, "Unexpected receipt for $name")
                }
                if (installed.copyReceipt != null) requireVersion(installed.copyReceipt, receipt)
                else requireVersion(incoming, receipt, moved = true)
                onCreated(receipt)
            } catch (failure: Exception) {
                throw FsException(FsError.IO, "Ambiguous publication. Check $name and stage ${incoming.name}", failure)
            }
        }
        return installed.location
    }

    fun replace(
        staged: Location, expected: Entry, backupName: String, expectedStage: Entry? = null,
        verifyOriginal: PublicationVerifier? = null, verifyPublished: PublicationVerifier? = null,
        beforeRollback: (() -> Unit)? = null,
        onCommitted: ((Entry) -> Unit)? = null,
    ): Location {
        validateComponent(staged.name)
        validateComponent(backupName)
        if (!caps.publishNoReplace || !caps.recoverableReplace) {
            throw FsException(FsError.UNSUPPORTED, "Cannot preserve the original here")
        }
        supported(expected)
        val incoming = stat(staged)
        expectedStage?.let { requireVersion(it, incoming) }
        supported(incoming)
        if (moveChangesValidators && (incoming.size == null || expected.size == null)) {
            throw FsException(FsError.UNSUPPORTED, "Cannot verify moved files without their sizes")
        }
        if (incoming.location == expected.location || setOf(incoming.name, expected.name, backupName).size != 3) {
            throw FsException(FsError.INVALID, "Staging, destination and backup must be distinct")
        }
        val approved = stat(expected.location)
        requireVersion(expected, approved)
        checkCancelled()
        val backup = try {
            move(approved, backupName)
        } catch (failure: FsException) {
            throw FsException(failure.error, "Backup not confirmed. Check ${expected.name} and $backupName", failure)
        }
        val original: Entry
        val installed: Installed
        try {
            original = stat(backup)
            requireVersion(approved, original, moved = true)
            supported(original)
            // It may look up the source on another server. That must end with Cancel, not hold up the
            // rollback. A check of the published file has no rollback waiting for it.
            if (verifyOriginal != null) RemoteCancellation.interruptible { verifyOriginal(backup) { openExpected(original) } }
            requireVersion(expectedStage ?: incoming, stat(staged))
            checkCancelled()
            installed = installStage(incoming, expected.name)
        } catch (failure: Throwable) {
            // The original has only its backup name now. Put it back even if that can't be recorded.
            try { beforeRollback?.invoke() } catch (unrecorded: Throwable) { failure.addSuppressed(unrecorded) }
            try {
                // The successful exclusive move is the namespace receipt. In particular,
                // never demand the pre-MOVE validator again to put a WebDAV backup back.
                restore(backup, expected.name, approved.type)
            } catch (restore: Throwable) {
                failure.addSuppressed(restore)
                throw FsException(FsError.IO, "Restoration incomplete. Check ${expected.name} and backup $backupName", failure)
            }
            throw failure
        }
        val result = installed.location
        val published: Entry
        try {
            published = stat(result)
            if (installed.copyReceipt != null) requireVersion(installed.copyReceipt, published)
            else requireVersion(incoming, published, moved = true)
            verifyPublished?.invoke(result) { openExpected(published) }
            if (verifyPublished != null) requireVersion(published, stat(result))
        } catch (failure: Throwable) {
            throw FsException(FsError.IO, "Could not verify ${expected.name}. Check backup $backupName", failure)
        }
        try {
            onCommitted?.invoke(published)
        } catch (failure: Throwable) {
            throw FsException(FsError.IO, "Verified ${expected.name}, but completion could not be recorded. Check backup $backupName", failure)
        }
        try {
            requireVersion(published, stat(result))
        } catch (failure: Throwable) {
            throw FsException(FsError.IO, "Ambiguous replacement. Check ${expected.name} and backup $backupName", failure)
        }
        try {
            requireVersion(original, stat(backup))
            remove(original)
        } catch (failure: Throwable) {
            throw FsException(FsError.IO, "Verified ${expected.name}, but cleanup failed. Check backup $backupName", failure)
        }
        return result
    }
}
