// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import android.os.Build
import android.os.Environment
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import dev.muntedcrocodile.filexplorer.archive.ArchivePaths
import dev.muntedcrocodile.filexplorer.jobs.SignOfLife
import dev.muntedcrocodile.filexplorer.ops.externalPath
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** App-visible local filesystem through POSIX calls (lstat/readlink/rename/...). */
object LocalFileSystem : FileSystem {
    override fun handles(location: Location) = location is Location.Local

    private fun path(location: Location) = (location as Location.Local).path

    /** Shared storage is served through FUSE: no POSIX permission, ownership or link changes. */
    private fun isSharedStorage(path: String) =
        path == "/sdcard" || path.startsWith("/sdcard/") || path.startsWith("/storage/")

    override fun list(dir: Location): Listing {
        val p = path(dir)
        val st = lstatOrThrow(p)
        val isDir = OsConstants.S_ISDIR(st.st_mode) || (OsConstants.S_ISLNK(st.st_mode) && runCatching { OsConstants.S_ISDIR(Os.stat(p).st_mode) }.getOrDefault(false))
        if (!isDir) throw FsException(FsError.NOT_DIRECTORY, "Not a directory: $p")
        return listDirectory(p, { NativeDirectoryReader(p) }) { name -> entry(Location.Local(joinPath(p, name)), name) }
    }

    override fun stat(location: Location): Entry = entry(location, location.name)

    private fun entry(location: Location, name: String): Entry {
        val p = path(location)
        val st = lstatOrThrow(p)
        val type = typeOf(st.st_mode)
        var target: String? = null
        var targetType: EntryType? = null
        if (type == EntryType.SYMLINK) {
            target = runCatching { Os.readlink(p) }.getOrNull()
            targetType = runCatching { typeOf(Os.stat(p).st_mode) }.getOrNull()
        }
        return Entry(
            location = location, name = name, type = type,
            size = st.st_size, modified = st.st_mtime * 1000 + (st.st_mtim?.tv_nsec ?: 0L) / 1_000_000,
            mode = st.st_mode and 0xfff, links = st.st_nlink, uid = st.st_uid, gid = st.st_gid,
            owner = userName(st.st_uid), group = groupName(st.st_gid),
            linkTarget = target, targetType = targetType, blocks = st.st_blocks,
            inode = st.st_ino, device = st.st_dev,
            accessed = st.st_atime * 1000 + (st.st_atim?.tv_nsec ?: 0L) / 1_000_000,
            changed = st.st_ctime * 1000 + (st.st_ctim?.tv_nsec ?: 0L) / 1_000_000,
        )
    }

    override fun parent(location: Location): Location? = parentPath(path(location))?.let { Location.Local(it) }
    override fun child(dir: Location, name: String) = Location.Local(joinPath(path(dir), name))

    override fun volume(location: Location) = storageVolume(path(location))

    private enum class PublicationMode { RENAME_OR_LINK, COPY, UNSUPPORTED }
    private val publicationSupport = ConcurrentHashMap<Long, PublicationMode>()

    override fun capabilities(location: Location): Capabilities {
        val p = path(location)
        val writable = runCatching { Os.access(p, OsConstants.W_OK) }.getOrDefault(false)
        val mode = if (!writable) PublicationMode.UNSUPPORTED else runCatching {
            val dir = if (File(p).isDirectory) p else parentPath(p) ?: return@runCatching PublicationMode.UNSUPPORTED
            publicationSupport.computeIfAbsent(Os.stat(dir).st_dev) {
                try { probePublication(dir) } catch (failure: FsException) {
                    if (failure.error != FsError.UNSUPPORTED) throw failure
                    PublicationMode.UNSUPPORTED
                }
            }
        }.getOrDefault(PublicationMode.UNSUPPORTED)
        return localCapabilities(isSharedStorage(p), writable, mode != PublicationMode.UNSUPPORTED, mode == PublicationMode.COPY)
    }

    private fun probePublication(dir: String): PublicationMode {
        val from = joinPath(dir, ".fx-probe-${UUID.randomUUID()}")
        val to = "$from-moved"
        val created = localOps.reserve(from, false)
        var target = created
        try {
            val copied = localOps.installExclusive(localOps.stat(from), to) { entry ->
                target = Reservation(entry.device!!, entry.inode!!, false)
            }.copyReceipt
            if (copied == null) target = created
            if (!target.matches(localOps.stat(to))) return PublicationMode.UNSUPPORTED
            return if (copied != null) PublicationMode.COPY else PublicationMode.RENAME_OR_LINK
        } finally {
            for ((name, identity) in listOf(from to created, to to target)) {
                val current = runCatching { localOps.stat(name) }.getOrNull()
                if (current != null && identity.matches(current)) localOps.unlink(name, false)
            }
        }
    }

    internal fun localCapabilities(
        shared: Boolean, writable: Boolean, supported: Boolean = false, byCopy: Boolean = false,
    ): Capabilities {
        return Capabilities(
            write = writable, rename = writable, chmod = !shared, chown = false,
            symlink = !shared && writable, hardlink = !shared && writable, setModified = writable,
            atomicReplace = writable, nativeMove = writable, localShell = true, emptyOnlyDelete = true,
            publishNoReplace = writable && supported, recoverableReplace = writable && supported,
            publishByCopy = byCopy,
            note = when {
                byCopy -> "New files are visible while publication copies and verifies their contents."
                shared -> "Shared storage (FUSE): permissions, ownership and links cannot be changed"
                !writable -> "Read-only for this app"
                else -> "Changing ownership needs root, which FileXplorer does not use"
            },
        )
    }

    override fun openInput(location: Location, offset: Long): InputStream {
        val p = path(location)
        val f = File(p)
        if (f.isDirectory) throw FsException(FsError.IS_DIRECTORY, "Is a directory: $p")
        return try {
            FileInputStream(f).also { if (offset > 0) it.channel.position(offset) }
        } catch (e: java.io.FileNotFoundException) {
            throw openError(p, e, creating = false)
        }
    }

    override fun openOutput(location: Location): OutputStream = try {
        FileOutputStream(path(location))
    } catch (e: java.io.FileNotFoundException) {
        throw openError(path(location), e, creating = true)
    }

    override fun openAppend(location: Location): OutputStream = try {
        FileOutputStream(path(location), true)
    } catch (e: java.io.FileNotFoundException) {
        throw openError(path(location), e, creating = true)
    }

    override fun createDirectory(dir: Location, name: String): Location {
        validateName(name)
        val p = joinPath(path(dir), name)
        ReservedNames.check(p)
        errno(p, creating = true) { Os.mkdir(p, 0x1ff) } // 0777 & ~umask
        return Location.Local(p)
    }

    override fun createFile(dir: Location, name: String): Location {
        validateName(name)
        val p = joinPath(path(dir), name)
        ReservedNames.check(p)
        errno(p, creating = true) {
            val fd = Os.open(p, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_CLOEXEC, 0x1b6)
            Os.close(fd)
        }
        return Location.Local(p)
    }

    override fun delete(location: Location) {
        val p = path(location)
        localOps.unlink(p, OsConstants.S_ISDIR(lstatOrThrow(p).st_mode))
    }

    override fun rename(location: Location, newName: String): Location {
        validateName(newName)
        val p = path(location)
        val target = joinPath(parentPath(p) ?: "/", newName)
        localOps.renamePublic(p, target)
        return Location.Local(target)
    }

    override fun move(location: Location, newParent: Location, newName: String): Location? {
        if (newParent !is Location.Local) return null
        validateName(newName)
        val target = joinPath(newParent.path, newName)
        return try {
            localOps.movePublic(path(location), target)
            Location.Local(target)
        } catch (e: FsException) {
            if ((e.cause as? ErrnoException)?.errno == OsConstants.EXDEV) null else throw e
        }
    }

    private fun publisher(staged: Location, onCreated: ((Entry) -> Unit)? = null): SiblingPublisher {
        val dir = parent(staged) ?: throw FsException(FsError.INVALID, "Cannot publish a root")
        return localOps.publisher(capabilities(dir), path(dir), onCreated)
    }

    override fun publishNoReplace(staged: Location, newName: String) = publisher(staged).publish(staged, newName)

    override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit) =
        publisher(staged, onCreated).publish(staged, newName)

    override fun restoreBackupExclusive(backup: Entry, name: String) {
        validateName(name)
        val dir = parent(backup.location) ?: throw FsException(FsError.INVALID, "Cannot restore a root")
        localOps.installExclusive(backup, joinPath(path(dir), name), rollback = capabilities(dir))
    }

    override fun replaceRecoverably(
        staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
        verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
        beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
    ): Location {
        if (parent(expected.location) != parent(staged)) throw FsException(FsError.INVALID, "Replacement must be a sibling")
        return publisher(staged).replace(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback, onCommitted)
    }

    private val localOps = object : LocalMoveOps {
        override fun stat(name: String) = LocalFileSystem.stat(Location.Local(name))
        override fun noReplace(from: String, to: String) = LocalRename.noReplace(
            from.encodeToByteArray(throwOnInvalidSequence = true), to.encodeToByteArray(throwOnInvalidSequence = true))
        override fun link(from: String, to: String): Int = try {
            Os.link(from, to)
            0
        } catch (e: ErrnoException) { e.errno }

        override fun fail(path: String, code: Int): Nothing = throw map(path, ErrnoException("exclusive move", code), creating = true)

        override fun reserve(name: String, directory: Boolean): Reservation {
            if (!directory) return createExclusive(name) { identity, _ -> identity }
            errno(name, creating = true) { Os.mkdir(name, 0x1c0) }
            val st = try { Os.lstat(name) } catch (e: ErrnoException) { throw ambiguous(name, e) }
            return Reservation(st.st_dev, st.st_ino, true)
        }

        private fun <T> createExclusive(name: String, block: (Reservation, java.io.FileDescriptor) -> T): T {
            val fd = errno(name, creating = true) { Os.open(name, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or
                OsConstants.O_CLOEXEC or OsConstants.O_WRONLY, 0x180) }
            return try {
                try {
                    val st = Os.fstat(fd)
                    block(Reservation(st.st_dev, st.st_ino, false), fd)
                } finally {
                    if (fd.valid()) Os.close(fd)
                }
            } catch (failure: Exception) {
                throw ambiguous(name, failure)
            }
        }

        override fun writeExclusive(
            name: String, restore: RollbackMetadata?, write: (Reservation, OutputStream) -> Unit,
        ) {
            createExclusive(name) { identity, fd ->
                FileOutputStream(fd).use { out ->
                    write(identity, out)
                    out.flush()
                    if (restore != null) {
                        // Android exposes fchmod but no public futimens. Address the pinned
                        // descriptor so a swapped public name cannot redirect the timestamp.
                        android.os.ParcelFileDescriptor.dup(fd).use { pinned ->
                            if (!File("/proc/self/fd/${pinned.fd}").setLastModified(restore.modified)) {
                                throw FsException(FsError.IO, "Could not restore modification time for $name")
                            }
                        }
                        restore.mode?.let { Os.fchmod(fd, it) }
                    }
                    Os.fsync(fd)
                }
            }
        }

        override fun open(name: String, expected: Entry?): InputStream = errno(name) {
            val fd = Os.open(name, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC or
                OsConstants.O_NONBLOCK, 0)
            try {
                val st = Os.fstat(fd)
                requireBoundFile(name, expected, OsConstants.S_ISREG(st.st_mode), st.st_dev, st.st_ino, st.st_size)
                android.os.ParcelFileDescriptor.AutoCloseInputStream(android.os.ParcelFileDescriptor.dup(fd))
            } finally {
                Os.close(fd)
            }
        }

        override fun rename(from: String, to: String) = errno(to, creating = true) { Os.rename(from, to) }

        override fun names(dir: String): Set<String> = try {
            NativeDirectoryReader(dir).use { reader -> generateSequence { reader.next() }.toSet() }
        } catch (e: DirectoryReadException) {
            throw listingError(dir, e)
        }

        override fun ignoresCase(dir: String) = try {
            storageVolume(File(dir).canonicalPath) != null
        } catch (_: IOException) { false }

        override fun unlink(name: String, directory: Boolean) {
            val code = LocalRename.unlink(name.encodeToByteArray(throwOnInvalidSequence = true), directory)
            if (code != 0) throw map(name, ErrnoException("unlink", code))
        }
    }

    fun exists(p: String) = try { Os.lstat(p); true } catch (e: ErrnoException) { false }

    override fun setModified(location: Location, millis: Long) = File(path(location)).setLastModified(millis)

    override fun setMode(location: Location, mode: Int) {
        val p = path(location)
        errno(p) { Os.chmod(p, mode and 0xfff) }
    }

    override fun setOwner(location: Location, uid: Int?, gid: Int?) {
        val p = path(location)
        errno(p) { Os.lchown(p, uid ?: -1, gid ?: -1) }
    }

    override fun createSymlink(dir: Location, name: String, target: String): Location {
        validateName(name)
        val p = joinPath(path(dir), name)
        errno(p, creating = true) { Os.symlink(target, p) }
        return Location.Local(p)
    }

    override fun createHardLink(dir: Location, name: String, existing: Location): Location {
        validateName(name)
        val p = joinPath(path(dir), name)
        errno(p, creating = true) { Os.link(path(existing), p) }
        return Location.Local(p)
    }

    override fun replaceContents(location: Location, write: (OutputStream) -> Unit): Boolean {
        val p = path(location)
        val parent = parentPath(p) ?: "/"
        val tmp = joinPath(parent, ".${location.name}.fxsave-${System.nanoTime()}")
        val oldMode = runCatching { Os.stat(p).st_mode and 0xfff }.getOrNull()
        try {
            FileOutputStream(tmp).use { out ->
                write(out)
                out.flush()
                out.fd.sync()
            }
            if (oldMode != null && !isSharedStorage(p)) runCatching { Os.chmod(tmp, oldMode) }
            errno(p) { Os.rename(tmp, p) }
            return true
        } catch (e: Throwable) {
            runCatching { Os.remove(tmp) }
            throw asFsException(e, location.name)
        }
    }

    override fun localPath(location: Location) = path(location)

    // --- helpers -------------------------------------------------------------

    private fun lstatOrThrow(p: String): StructStat = try { Os.lstat(p) } catch (e: ErrnoException) { throw map(p, e) }

    private inline fun <T> errno(p: String, creating: Boolean = false, block: () -> T): T =
        try { block() } catch (e: ErrnoException) { throw map(p, e, creating) }

    /** [creating] when [p] is the new name: a missing entry is then the source or the parent, not [p]. */
    fun map(p: String, e: ErrnoException, creating: Boolean = false): FsException {
        val failure = errnoFailure(e.errno) ?: Failure.OTHER
        return FsException(if (creating && failure == Failure.GONE) Failure.PLACE_GONE else failure, Location.Local(p).name, e)
    }

    private fun openError(p: String, e: java.io.FileNotFoundException, creating: Boolean): FsException {
        val errno = generateSequence<Throwable>(e) { it.cause }.firstNotNullOfOrNull(::errnoOf)
        return FsException(openFailure(errno, exists(p), creating), Location.Local(p).name, e)
    }

    fun typeOf(mode: Int): EntryType = when {
        OsConstants.S_ISDIR(mode) -> EntryType.DIRECTORY
        OsConstants.S_ISREG(mode) -> EntryType.FILE
        OsConstants.S_ISLNK(mode) -> EntryType.SYMLINK
        OsConstants.S_ISFIFO(mode) -> EntryType.FIFO
        OsConstants.S_ISSOCK(mode) -> EntryType.SOCKET
        OsConstants.S_ISCHR(mode) -> EntryType.CHAR_DEVICE
        OsConstants.S_ISBLK(mode) -> EntryType.BLOCK_DEVICE
        else -> EntryType.OTHER
    }

    /** Owner name from Android's fixed id table (the same rules bionic's getpwuid uses); unresolved ids stay numeric. */
    fun userName(uid: Int): String? = androidIdName(uid)

    /** Android has no group database API; use the platform's fixed AID names and app-id formulas. */
    fun groupName(gid: Int): String? = androidIdName(gid)

    private val fixedIds = mapOf(
        0 to "root", 1000 to "system", 1001 to "radio", 1002 to "bluetooth", 1003 to "graphics",
        1004 to "input", 1005 to "audio", 1006 to "camera", 1007 to "log", 1008 to "compass",
        1009 to "mount", 1010 to "wifi", 1011 to "adb", 1012 to "install", 1013 to "media",
        1014 to "dhcp", 1015 to "sdcard_rw", 1016 to "vpn", 1017 to "keystore", 1018 to "usb",
        1019 to "drm", 1020 to "mdnsr", 1021 to "gps", 1023 to "media_rw", 1024 to "mtp",
        1026 to "drmrpc", 1027 to "nfc", 1028 to "sdcard_r", 1029 to "clat", 1032 to "package_info",
        1041 to "audioserver", 1047 to "cameraserver", 1077 to "external_storage", 1078 to "ext_data_rw",
        1079 to "ext_obb_rw", 2000 to "shell", 2001 to "cache", 2002 to "diag", 3003 to "inet",
        9997 to "everybody", 9998 to "misc", 9999 to "nobody",
    )

    fun androidIdName(id: Int): String? {
        fixedIds[id]?.let { return it }
        val user = id / 100_000
        val app = id % 100_000
        return when {
            app in 10_000..19_999 -> "u${user}_a${app - 10_000}"
            app in 20_000..29_999 -> "u${user}_a${app - 20_000}_cache"
            app in 50_000..59_999 -> "all_a${app - 50_000}"
            app in 90_000..99_999 -> "u${user}_i${app - 90_000}"
            user > 0 && fixedIds.containsKey(app) -> "u${user}_${fixedIds[app]}"
            else -> null
        }
    }
}

@androidx.annotation.Keep
internal object LocalRename {
    init { System.loadLibrary("filexplorer_pty") }

    /** Zero or errno. */
    @JvmStatic external fun noReplace(source: ByteArray, destination: ByteArray): Int
    @JvmStatic external fun unlink(name: ByteArray, directory: Boolean): Int
}

/**
 * link(2) installs a name exclusively. Never undo a link on error because either
 * name could have changed. Unlink by path can still race a writer after the last
 * check. Job stages use random private names and writers with directory access
 * could already remove them directly.
 */
private fun checkLinked(from: String, to: String, before: Entry, stat: (String) -> Entry) {
    for (name in listOf(to, from)) {
        val now = stat(name)
        if (before.device != now.device || before.inode != now.inode) {
            throw FsException(FsError.IO, "Entry changed while linking. Check $from and $to")
        }
    }
}

private val STORAGE_VOLUME = Regex("""(/storage/(?:emulated/[0-9]+|(?!(?:emulated|self)(?:/|$))[^/]+))(?:/.*)?""", RegexOption.DOT_MATCHES_ALL)

/** Links to the shared storage of the Android user that runs the app. The link itself is not on it. */
private val PRIMARY_STORAGE = Regex("""(?:/sdcard|/mnt/sdcard|/storage/self/primary)/.*""", RegexOption.DOT_MATCHES_ALL)

/**
 * Shared storage of one Android user, or a card or drive, whose folder is named after its ID.
 * All addresses of one volume give the same result.
 */
internal fun storageVolume(path: String): String? =
    if (PRIMARY_STORAGE.matches(path)) primaryStorage().path else STORAGE_VOLUME.matchEntire(path)?.groupValues?.get(1)

/** Tests on a computer have no Android to ask. */
internal fun primaryStorage(): File =
    if (Build.VERSION.SDK_INT == 0) File("/storage/emulated/0") else Environment.getExternalStorageDirectory()

internal data class Reservation(val device: Long, val inode: Long, val directory: Boolean) {
    fun matches(e: Entry) = e.device == device && e.inode == inode &&
        e.type == (if (directory) EntryType.DIRECTORY else EntryType.FILE) && (directory || e.size == 0L)
}

internal data class RollbackMetadata(val modified: Long, val mode: Int?)

/** Compare the open file description with the approved entry before reading a single byte. */
internal fun requireBoundFile(
    name: String, expected: Entry?, regular: Boolean, device: Long, inode: Long, size: Long,
) {
    if (!regular || (expected != null && (expected.type != EntryType.FILE || expected.device != device ||
            expected.inode != inode || expected.size != size))) {
        throw FsException(FsError.IO, "File changed during open: $name")
    }
}

internal interface LocalMoveOps {
    fun stat(name: String): Entry
    fun noReplace(from: String, to: String): Int
    fun fail(path: String, code: Int): Nothing
    fun link(from: String, to: String): Int
    fun reserve(name: String, directory: Boolean): Reservation
    fun writeExclusive(name: String, restore: RollbackMetadata?, write: (Reservation, OutputStream) -> Unit)
    fun open(name: String, expected: Entry? = null): InputStream
    fun rename(from: String, to: String)
    /** The names in [dir], spelled as the storage keeps them. */
    fun names(dir: String): Set<String>
    /** Whether [dir] is on shared storage, where upper and lower case are the same name. */
    fun ignoresCase(dir: String): Boolean
    fun unlink(name: String, directory: Boolean)
}

private fun ambiguous(name: String, cause: Throwable) =
    FsException(FsError.IO, "Ambiguous destination. Check $name", cause)

private fun LocalMoveOps.tryRename(from: String, to: String): Boolean = when (val code = noReplace(from, to)) {
    0 -> true
    Errno.ENOSYS, Errno.EINVAL -> false
    else -> fail(to, code)
}

/**
 * Names that a direct move of this process has reserved. Its last rename replaces whatever has the
 * name by then, and can still happen long after the job was cancelled. Until it has returned, nothing
 * else in the app may replace the reservation or fill the name.
 */
internal object ReservedNames {
    private val names = HashSet<String>()

    // Shared storage ignores case, in folders too, and one folder can have several paths.
    private fun key(path: String) = File(path).absoluteFile.let { file ->
        ArchivePaths.folded(joinPath(file.parentFile?.let { try { it.canonicalPath } catch (_: IOException) { it.path } } ?: "/", file.name))
    }

    private fun refuse(): Nothing = throw FsException(FsError.INVALID,
        "Another job is still moving an item to this name. Try again when that job has ended")

    fun check(path: String) {
        if (synchronized(names) { names.isEmpty() }) return
        val key = key(path)
        if (synchronized(names) { key in names }) refuse()
    }

    /** For [name] in [dir], which can also be a document folder on Android's own storage. */
    fun check(dir: Location, name: String) {
        val path = when (dir) {
            is Location.Local -> dir.path
            is Location.Document -> dir.externalPath()?.path
            else -> null
        } ?: return
        check(joinPath(path, name))
    }

    fun hold(path: String, move: () -> Unit) {
        if (!tryHold(path, move)) refuse()
    }

    /** False, without a call of [move], if something else in the app holds the name. */
    fun tryHold(path: String, move: () -> Unit): Boolean {
        val key = key(path)
        if (!synchronized(names) { names.add(key) }) return false
        try { move() } finally { synchronized(names) { names.remove(key) } }
        return true
    }
}

private fun LocalMoveOps.present(name: String): Entry? = try {
    stat(name)
} catch (e: FsException) {
    if (e.error == FsError.NOT_FOUND) null else throw e
}

/**
 * Only ordinary rename and native move can use this FUSE fallback. A writer replacing or
 * filling the reservation after the final check can be overwritten. An empty directory
 * substituted before the first lstat can also be replaced, but rename rejects a nonempty one.
 * FUSE offers no conditional rename and refusing it would disable shared-storage moves.
 * Other jobs of the app keep away from the name, see [ReservedNames].
 */
internal fun LocalMoveOps.movePublic(from: String, to: String) {
    if (!tryRename(from, to)) ReservedNames.hold(to) { moveReserved(from, to) }
}

// For a caller that holds the name [to] already.
private fun LocalMoveOps.moveExclusive(from: String, to: String) {
    if (!tryRename(from, to)) moveReserved(from, to)
}

private fun LocalMoveOps.moveReserved(from: String, to: String) {
    val directory = stat(from).type == EntryType.DIRECTORY
    var reserved: Reservation? = null
    try {
        reserved = reserve(to, directory)
        if (!reserved.matches(stat(to))) throw FsException(FsError.EXISTS, "Destination changed: $to")
        rename(from, to)
    } catch (failure: Throwable) {
        if (reserved == null && (failure !is FsException || failure.error == FsError.IO)) {
            // Creation may have succeeded before fstat or close failed. No verified identity to unlink.
            throw ambiguous(to, failure)
        }
        if (reserved != null) {
            try {
                val current = present(to)
                if (current != null && reserved.matches(current)) {
                    unlink(to, directory)
                    if (present(to) != null) throw FsException(FsError.IO, "Reservation still present")
                }
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
                throw ambiguous(to, failure)
            }
        }
        throw failure
    }
}

/**
 * As [movePublic], for a new name in the same folder. Where the storage ignores case, a name that
 * differs only in case is taken by the entry itself, and Android reports success for a direct rename
 * without doing it. So the entry goes through a visible name in between, see [respell].
 */
internal fun LocalMoveOps.renamePublic(from: String, to: String) {
    val onlyCase = from != to && ArchivePaths.folded(from) == ArchivePaths.folded(to)
    val refused = try {
        movePublic(from, to)
        if (!onlyCase || isRespelled(from, to)) return
        FsException(FsError.IO, "$NOT_RENAMED. ${checkBoth(from, to)}")
    } catch (e: FsException) {
        if (e.error != FsError.EXISTS || !onlyCase) throw e
        e
    }
    ReservedNames.hold(to) { respell(from, to, sameEntry(from, to) ?: throw refused) }
}

private const val NOT_RENAMED = "The storage did not rename the item"

private fun checkBoth(from: String, to: String) =
    "Check \"${from.substringAfterLast('/')}\" and \"${to.substringAfterLast('/')}\""

/** Whether a rename that reported success was done. Where case is ignored, only the list of the folder shows it. */
private fun LocalMoveOps.isRespelled(from: String, to: String): Boolean = try {
    present(from) == null || lists(to, without = from)
} catch (e: FsException) {
    throw FsException(FsError.IO, "${e.userMessage.trimEnd('.')}. ${checkBoth(from, to)}", e)
}

/** Whether the folder of [path] has its name in this spelling, and no longer the name of [without]. */
private fun LocalMoveOps.lists(path: String, without: String? = null): Boolean {
    val names = names(parentPath(path) ?: "/")
    return path.substringAfterLast('/') in names && (without == null || without.substringAfterLast('/') !in names)
}

/**
 * The entry if the folder lists only the old spelling and the new one reaches the same entry. Elsewhere
 * the two spellings can be two entries, or two hard links to one file, and the name stays refused.
 */
private fun LocalMoveOps.sameEntry(from: String, to: String): Entry? {
    val dir = parentPath(to) ?: "/"
    if (dir != (parentPath(from) ?: "/") || !ignoresCase(dir)) return null
    val names = names(dir)
    if (from.substringAfterLast('/') !in names || to.substringAfterLast('/') in names) return null
    val old = present(from) ?: return null
    return old.takeIf { present(to)?.isSame(it) == true }
}

private fun Entry.isSame(other: Entry) = device != null && inode != null &&
    device == other.device && inode == other.inode && type == other.type

/** Whether [entry] went from [from] to [to]. A hard link to it can have the name [to] while it is still at [from]. */
private fun LocalMoveOps.hasMoved(entry: Entry, from: String, to: String) =
    lists(to, without = from) && present(to)?.isSame(entry) == true

/**
 * As [moveExclusive], and fails if the storage reports success but the folder does not list the change.
 * The name that was reserved for it is then free again. [via] is the spelling of [from] to rename.
 */
private fun LocalMoveOps.moveListed(entry: Entry, from: String, to: String, via: String = from) {
    val storage = this
    var reserved: Reservation? = null
    val noting = object : LocalMoveOps by storage {
        override fun reserve(name: String, directory: Boolean) = storage.reserve(name, directory).also { reserved = it }
    }
    noting.moveExclusive(via, to)
    if (hasMoved(entry, from, to)) return
    val left = present(to)
    if (left != null && reserved?.matches(left) == true) unlink(to, entry.type == EntryType.DIRECTORY)
    throw FsException(FsError.IO, NOT_RENAMED)
}

/**
 * Two renames, each of which refuses a taken name. [entry] has a name at every moment, see [middleNames]. If
 * the app is stopped between them, that is the middle one. A failure says which name the entry has now.
 */
private fun LocalMoveOps.respell(from: String, to: String, entry: Entry) {
    val dir = parentPath(to) ?: "/"
    val old = from.substringAfterLast('/')
    val new = to.substringAfterLast('/')
    fun known(check: () -> Boolean) = try { check() } catch (_: FsException) { false }
    fun moved(from: String, to: String) = known { hasMoved(entry, from, to) }
    fun isAt(path: String) = known { lists(path) && present(path)?.isSame(entry) == true }
    fun failed(cause: Exception, state: String): FsException {
        val reason = ((cause as? FsException)?.userMessage ?: cause.message)?.trimEnd('.') ?: "Could not rename"
        return FsException((cause as? FsException)?.error ?: FsError.IO, "$reason. $state", cause)
    }

    // The kernel remembers each name that was looked up, here also [to]. Android corrects that for another spelling only
    // in the letters A to Z. Under any other, [to] would still count as taken after [from] was renamed. A rename of [to]
    // itself, which leads to the same entry, makes the kernel forget it.
    val via = if (differsOnlyInAscii(old, new)) from else to
    val middle = middleNames(new, entry.type == EntryType.DIRECTORY).map { joinPath(dir, it) }.firstOrNull { path ->
        var failure: FsException? = null
        // A name that another job of the app is moving to counts as taken.
        val free = ReservedNames.tryHold(path) {
            try { moveListed(entry, from, path, via) } catch (e: FsException) { failure = e }
        }
        val e = failure
        when {
            !free -> false
            e == null || moved(from, path) -> true // It can be moved although an error was reported.
            !isAt(from) -> throw failed(e, checkBoth(from, path))
            e.error == FsError.EXISTS -> false
            else -> throw failed(e, "The item is still named \"$old\"")
        }
    } ?: throw FsException(FsError.EXISTS, "Could not find a free name for the step in between. The item is still named \"$old\"")

    try {
        moveListed(entry, middle, to)
    } catch (e: Exception) {
        if (moved(middle, to)) return
        try {
            moveListed(entry, middle, from)
        } catch (back: Exception) {
            e.addSuppressed(back)
            val name = middle.substringAfterLast('/')
            if (!moved(middle, from)) throw failed(e, if (isAt(middle)) "The item is now named \"$name\"" else "Check \"$name\", \"$old\" and \"$new\"")
        }
        // Both spellings led to this item, so no other one has the name.
        val cause = if ((e as? FsException)?.error != FsError.EXISTS) e
            else FsException(FsError.EXISTS, "The storage takes \"$old\" and \"$new\" as the same name and refused the change", e)
        throw failed(cause, "The item has its old name \"$old\" again")
    }
}

private fun differsOnlyInAscii(a: String, b: String) =
    a.length == b.length && a.indices.all { a[it] == b[it] || a[it].code < 128 && b[it].code < 128 }

private const val NAME_BYTES = 255

/**
 * Names like "report (renaming).txt" that keep the ending of [name] and fit the limit for names. They are
 * hidden only if [name] is.
 */
internal fun middleNames(name: String, directory: Boolean): Sequence<String> {
    fun bytes(text: String) = text.encodeToByteArray().size
    val dot = if (directory) -1 else name.lastIndexOf('.')
    val hasStem = dot > 0 && name.substring(0, dot).trimStart('.').isNotBlank()
    // A very long "ending", or a dot alone, is part of the name.
    val ending = if (hasStem) name.substring(dot).takeIf { bytes(it) in 2..64 }.orEmpty() else ""
    return (1..100).asSequence().map { n ->
        val rest = (if (n == 1) " (renaming)" else " (renaming $n)") + ending
        var stem = name.removeSuffix(ending).trimEnd()
        while (bytes(stem) + bytes(rest) > NAME_BYTES) stem = stem.substring(0, stem.offsetByCodePoints(stem.length, -1))
        stem.trimEnd() + rest
    }
}

internal fun LocalMoveOps.publisher(
    caps: Capabilities, dir: String, onCreated: ((Entry) -> Unit)? = null,
): SiblingPublisher {
    fun path(location: Location) = (location as Location.Local).path
    return SiblingPublisher(caps, stat = { stat(path(it)) }, openExpected = { open(path(it.location), it) },
        move = { original, name ->
            val from = path(original.location)
            val backup = joinPath(dir, name)
            if (!tryRename(from, backup)) {
                if (original.type != EntryType.FILE) {
                    throw FsException(FsError.UNSUPPORTED, "Cannot restore a link without exclusive rename")
                }
                // Only the journalled, random private backup is eligible for plain rename.
                if (present(backup) != null) throw FsException(FsError.EXISTS, "Already exists: $backup")
                rename(from, backup)
            }
            Location.Local(backup)
        },
        install = { stage, name -> installExclusive(stage, joinPath(dir, name), onCreated = onCreated) },
        remove = { unlink(path(it.location), false) },
        preflight = { ReservedNames.check(path(it.location)) },
        restore = { backup, name, _ -> installExclusive(stat(path(backup)), joinPath(dir, name), rollback = caps) })
}

/** The final name and any rollback target must be acquired exclusively at commit time. */
internal fun LocalMoveOps.installExclusive(
    stage: Entry, to: String, rollback: Capabilities? = null, onCreated: ((Entry) -> Unit)? = null,
): SiblingPublisher.Installed {
    val from = (stage.location as Location.Local).path
    val target = Location.Local(to)
    if (stage.type != EntryType.FILE && stage.type != EntryType.SYMLINK) {
        throw FsException(FsError.UNSUPPORTED, "Only files and links can be published")
    }
    ReservedNames.check(to)
    if (!tryRename(from, to)) {
        if (stage.type != EntryType.FILE) throw FsException(FsError.UNSUPPORTED, "Cannot publish a link here")
        when (val code = link(from, to)) {
            0 -> {
                checkLinked(from, to, stage, ::stat)
                unlink(from, false)
            }
            Errno.EPERM, Errno.ENOSYS, Errno.EXDEV, Errno.EOPNOTSUPP -> {
                val restore = rollback?.let {
                    val modified = stage.modified ?: throw FsException(FsError.IO, "Missing backup modification time")
                    val mode = if (it.chmod) stage.mode ?: throw FsException(FsError.IO, "Missing backup mode") else null
                    RollbackMetadata(modified, mode)
                }
                return SiblingPublisher.Installed(target, copyExclusive(stage, from, to, restore, onCreated))
            }
            else -> fail(to, code)
        }
    }
    if (onCreated != null) {
        // Both rename and link preserve identity. A path lookup after either can
        // already observe a replacement belonging to another writer.
        val receipt = try {
            stat(to).also {
                if (stage.device == null || stage.inode == null || stage.device != it.device ||
                    stage.inode != it.inode || stage.type != it.type) {
                    throw FsException(FsError.IO, "Published entry changed: $to")
                }
            }
        } catch (failure: Exception) {
            throw FsException(FsError.IO, "Ambiguous publication. Check $to and stage $from", failure)
        }
        onCreated(receipt)
    }
    return SiblingPublisher.Installed(target)
}

private fun LocalMoveOps.copyExclusive(
    stage: Entry, from: String, to: String, restore: RollbackMetadata?, onCreated: ((Entry) -> Unit)?,
): Entry {
    val digest = MessageDigest.getInstance("SHA-256")
    lateinit var created: Entry
    writeExclusive(to, restore) { identity, out ->
        created = stat(to)
        if (!identity.matches(created)) throw FsException(FsError.IO, "Destination changed: $to")
        onCreated?.invoke(created)
        val count = DigestInputStream(SignOfLife.reading(open(from, stage)), digest).use { it.copyTo(out) }
        if (count != stage.size) throw FsException(FsError.IO, "Stage length changed: $from")
    }
    // Keep both names on any failure. Never delete an unverified public file.
    val written = stat(to)
    if (created.device != written.device || created.inode != written.inode ||
        written.type != EntryType.FILE || written.size != stage.size) {
        throw FsException(FsError.IO, "Destination changed: $to")
    }
    if (restore != null && (written.modified != restore.modified ||
            (restore.mode != null && written.mode != restore.mode))) {
        throw FsException(FsError.IO, "Restored metadata could not be verified: $to")
    }
    val expected = digest.digest()
    SignOfLife.reading(open(to, written)).use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    fun unchanged(name: String, prior: Entry) = stat(name).copy(accessed = prior.accessed) == prior
    if (!expected.contentEquals(digest.digest()) || !unchanged(to, written) || !unchanged(from, stage)) {
        throw FsException(FsError.IO, "Could not verify $to. Check stage $from")
    }
    unlink(from, false)
    return written
}
