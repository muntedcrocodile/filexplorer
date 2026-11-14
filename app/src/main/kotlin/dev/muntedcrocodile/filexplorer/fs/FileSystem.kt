// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList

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
)

enum class FsError { NOT_FOUND, ACCESS_DENIED, EXISTS, NOT_EMPTY, NOT_DIRECTORY, IS_DIRECTORY, UNSUPPORTED, INVALID, DISCONNECTED, CANCELLED, AUTH, IO }

class FsException(val error: FsError, message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** Short user-facing description. */
    val userMessage: String get() = message ?: error.name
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
    fun capabilities(location: Location): Capabilities

    fun openInput(location: Location, offset: Long = 0): InputStream
    /** Creates or truncates the file and returns a stream writing it. */
    fun openOutput(location: Location): OutputStream
    /** Opens an existing file for appending (resume support); default unsupported. */
    fun openAppend(location: Location): OutputStream = throw FsException(FsError.UNSUPPORTED, "Append not supported")

    fun createDirectory(dir: Location, name: String): Location
    fun createFile(dir: Location, name: String): Location
    /** Deletes a file, link, or EMPTY directory. Never recursive. */
    fun delete(location: Location)
    fun rename(location: Location, newName: String): Location
    /** Same-backend move; returns null when this backend cannot move directly (caller copies). */
    fun move(location: Location, newParent: Location, newName: String): Location? = null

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
