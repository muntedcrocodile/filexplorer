// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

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
        val names = File(p).list()
            ?: throw if (runCatching { Os.access(p, OsConstants.R_OK) }.getOrDefault(false))
                FsException(FsError.IO, "Cannot read directory $p")
                else FsException(FsError.ACCESS_DENIED, "Android does not allow this app to list $p")
        var failures = 0
        val entries = names.mapNotNull { name ->
            try { entry(Location.Local(joinPath(p, name)), name) } catch (e: FsException) { failures++; null }
        }
        return Listing(entries, complete = failures == 0,
            note = if (failures > 0) "$failures entr${if (failures == 1) "y" else "ies"} could not be read" else null)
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

    override fun capabilities(location: Location): Capabilities {
        val p = path(location)
        return localCapabilities(isSharedStorage(p), runCatching { Os.access(p, OsConstants.W_OK) }.getOrDefault(false))
    }

    internal fun localCapabilities(shared: Boolean, writable: Boolean): Capabilities {
        return Capabilities(
            write = writable, rename = writable, chmod = !shared, chown = false,
            symlink = !shared && writable, hardlink = !shared && writable, setModified = writable,
            atomicReplace = writable, nativeMove = writable, localShell = true,
            publishNoReplace = writable, recoverableReplace = writable,
            note = when {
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
            throw errorFor(p, e)
        }
    }

    override fun openOutput(location: Location): OutputStream = try {
        FileOutputStream(path(location))
    } catch (e: java.io.FileNotFoundException) {
        throw errorFor(path(location), e)
    }

    override fun openAppend(location: Location): OutputStream = try {
        FileOutputStream(path(location), true)
    } catch (e: java.io.FileNotFoundException) {
        throw errorFor(path(location), e)
    }

    override fun createDirectory(dir: Location, name: String): Location {
        validateName(name)
        val p = joinPath(path(dir), name)
        errno(p) { Os.mkdir(p, 0x1ff) } // 0777 & ~umask
        return Location.Local(p)
    }

    override fun createFile(dir: Location, name: String): Location {
        validateName(name)
        val p = joinPath(path(dir), name)
        errno(p) {
            val fd = Os.open(p, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_CLOEXEC, 0x1b6)
            Os.close(fd)
        }
        return Location.Local(p)
    }

    override fun delete(location: Location) {
        val p = path(location)
        lstatOrThrow(p)
        errno(p) { Os.remove(p) } // remove(3) also removes empty directories; never recursive
    }

    override fun rename(location: Location, newName: String): Location {
        validateName(newName)
        val p = path(location)
        val target = joinPath(parentPath(p) ?: "/", newName)
        moveExclusive(p, target)
        return Location.Local(target)
    }

    override fun move(location: Location, newParent: Location, newName: String): Location? {
        if (newParent !is Location.Local) return null
        validateName(newName)
        val target = joinPath(newParent.path, newName)
        return try {
            moveExclusive(path(location), target)
            Location.Local(target)
        } catch (e: FsException) {
            if ((e.cause as? ErrnoException)?.errno == OsConstants.EXDEV) null else throw e
        }
    }

    private fun moveExclusive(from: String, to: String) {
        val code = LocalRename.noReplace(from.encodeToByteArray(throwOnInvalidSequence = true),
            to.encodeToByteArray(throwOnInvalidSequence = true))
        if (code == 0) return
        if (code != OsConstants.ENOSYS && code != OsConstants.EINVAL) {
            throw map(to, ErrnoException("renameat2", code))
        }
        linkExclusive(from, to, { stat(Location.Local(it)) }, link = {
            try {
                Os.link(from, to)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EPERM || e.errno == OsConstants.EINVAL) {
                    throw FsException(FsError.UNSUPPORTED, "Exclusive rename is unavailable here", e)
                }
                throw map(to, e)
            }
        }, unlink = { errno(from) { Os.remove(from) } })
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
        errno(p) { Os.symlink(target, p) }
        return Location.Local(p)
    }

    override fun createHardLink(dir: Location, name: String, existing: Location): Location {
        validateName(name)
        val p = joinPath(path(dir), name)
        errno(p) { Os.link(path(existing), p) }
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
            throw if (e is FsException) e else FsException(FsError.IO, "Save failed: ${e.message}", e)
        }
    }

    override fun localPath(location: Location) = path(location)

    // --- helpers -------------------------------------------------------------

    private fun lstatOrThrow(p: String): StructStat = try { Os.lstat(p) } catch (e: ErrnoException) { throw map(p, e) }

    private inline fun <T> errno(p: String, block: () -> T): T = try { block() } catch (e: ErrnoException) { throw map(p, e) }

    fun map(p: String, e: ErrnoException): FsException {
        val kind = when (e.errno) {
            OsConstants.ENOENT -> FsError.NOT_FOUND
            OsConstants.EACCES, OsConstants.EPERM, OsConstants.EROFS -> FsError.ACCESS_DENIED
            OsConstants.EEXIST -> FsError.EXISTS
            OsConstants.ENOTEMPTY -> FsError.NOT_EMPTY
            OsConstants.ENOTDIR -> FsError.NOT_DIRECTORY
            OsConstants.EISDIR -> FsError.IS_DIRECTORY
            OsConstants.EINVAL, OsConstants.ENAMETOOLONG -> FsError.INVALID
            OsConstants.ENOSYS, OsConstants.EOPNOTSUPP, OsConstants.EXDEV -> FsError.UNSUPPORTED
            else -> FsError.IO
        }
        val reason = when (kind) {
            FsError.ACCESS_DENIED -> if (e.errno == OsConstants.EROFS) "Read-only filesystem" else "Permission denied"
            FsError.NOT_FOUND -> "Not found"
            FsError.EXISTS -> "Already exists"
            FsError.NOT_EMPTY -> "Folder is not empty"
            FsError.NOT_DIRECTORY -> "Not a folder"
            FsError.IS_DIRECTORY -> "Is a folder"
            FsError.UNSUPPORTED -> "Not supported here"
            else -> runCatching { android.system.Os.strerror(e.errno) }.getOrDefault(e.message ?: "error")
        }
        return FsException(kind, "$reason: $p", e)
    }

    private fun errorFor(p: String, e: Exception): FsException = when {
        !File(p).exists() && !exists(p) -> FsException(FsError.NOT_FOUND, "Not found: $p", e)
        else -> FsException(FsError.ACCESS_DENIED, e.message ?: "Cannot open $p", e)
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
}

/**
 * link(2) installs a name exclusively. Never undo a link on error because either
 * name could have changed. Unlink by path can still race a writer after the last
 * check. Job stages use random private names and writers with directory access
 * could already remove them directly.
 */
internal fun linkExclusive(from: String, to: String, stat: (String) -> Entry, link: () -> Unit, unlink: () -> Unit) {
    val before = stat(from)
    if (before.type != EntryType.FILE || before.device == null || before.inode == null) {
        throw FsException(FsError.UNSUPPORTED, "Exclusive rename is unavailable for this entry")
    }
    link()
    for (name in listOf(to, from)) {
        val now = stat(name)
        if (before.device != now.device || before.inode != now.inode) {
            throw FsException(FsError.IO, "Entry changed while linking. Check $from and $to")
        }
    }
    unlink()
}
