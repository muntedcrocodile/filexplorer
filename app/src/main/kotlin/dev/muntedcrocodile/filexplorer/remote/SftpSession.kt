// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.sshj.sftp.RemoteResourceSelector
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.RenameFlags
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPEngine
import net.schmizz.sshj.sftp.SFTPException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.TimeUnit

class SftpSession(private val conn: Connection, internal val client: SSHClient) : ProtocolSession {
    private companion object {
        const val WRITE_CHUNK = 32 * 1024
        /** A slow disk can take minutes to write what the server has cached. Keep-alive still ends a dead connection. */
        const val FSYNC_TIMEOUT_MS = 10 * 60_000L
        /** Answers that mean the flush itself is unavailable. OpenSSH reports a disk error or a full disk as FAILURE. */
        val CANNOT_FLUSH = setOf(Response.StatusCode.OP_UNSUPPORTED, Response.StatusCode.BAD_MESSAGE,
            Response.StatusCode.PERMISSION_DENIED)
    }

    private val sftp: SFTPClient = try {
        client.newSFTPClient()
    } catch (e: Exception) {
        runCatching { client.disconnect() }
        throw FsException(FsError.UNSUPPORTED, "The server accepted the sign-in but does not offer file access (SFTP).", e)
    }

    val hardlinkSupported = sftp.sftpEngine.supportsServerExtension("hardlink", "openssh.com")
    val posixRenameSupported = sftp.sftpEngine.supportsServerExtension("posix-rename", "openssh.com")
    /** Whether the server offers fsync@openssh.com and has not refused it in this session. */
    @Volatile var fsyncSupported = sftp.sftpEngine.supportsServerExtension("fsync", "openssh.com")
        private set

    private val cancel = SftpCancel { runCatching { client.socket?.close() } }

    private val names = SftpNames(object : SftpRequests {
        override fun lstat(path: String) = lstatOrNull(path)
        override fun create(path: String) = sftp.open(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)).close()
        override fun rename(from: String, to: String) = sftp.rename(from, to, emptySet<RenameFlags>())
        override fun link(existing: String, path: String) = extended("hardlink@openssh.com", existing, path)
        override fun remove(path: String) = sftp.rm(path)
    }, hardlinkSupported, cancel, conn.sessionGeneration)

    /** The folder SFTP starts in for this account (usually the home folder). */
    fun home(): String = run("/") { RemotePaths.normalize(sftp.canonicalize(".")) }

    override val alive: Boolean get() = client.isConnected && client.isAuthenticated && sftp.sftpEngine.subsystem.isOpen

    private inline fun <T> run(path: String, block: () -> T): T = try {
        block()
    } catch (e: FsException) {
        throw e
    } catch (e: Exception) {
        throw Ssh.sftpError(path, e)
    }

    private fun typeOf(t: FileMode.Type?): EntryType = when (t) {
        FileMode.Type.DIRECTORY -> EntryType.DIRECTORY
        FileMode.Type.REGULAR -> EntryType.FILE
        FileMode.Type.SYMLINK -> EntryType.SYMLINK
        FileMode.Type.FIFO_SPECIAL -> EntryType.FIFO
        FileMode.Type.SOCKET_SPECIAL -> EntryType.SOCKET
        FileMode.Type.CHAR_SPECIAL -> EntryType.CHAR_DEVICE
        FileMode.Type.BLOCK_SPECIAL -> EntryType.BLOCK_DEVICE
        else -> EntryType.OTHER
    }

    private fun toStat(path: String, a: FileAttributes): RemoteStat {
        val type = if (a.has(FileAttributes.Flag.MODE)) typeOf(a.type) else EntryType.OTHER
        var target: String? = null
        var targetType: EntryType? = null
        if (type == EntryType.SYMLINK) {
            target = runCatching { sftp.readlink(path) }.getOrNull()
            targetType = runCatching { typeOf(sftp.stat(path).type) }.getOrNull()
        }
        val times = a.has(FileAttributes.Flag.ACMODTIME)
        val ids = a.has(FileAttributes.Flag.UIDGID)
        return RemoteStat(
            path = path, name = if (path == "/") "/" else RemotePaths.name(path), type = type,
            size = if (a.has(FileAttributes.Flag.SIZE)) a.size else null,
            modified = if (times) a.mtime * 1000 else null,
            accessed = if (times) a.atime * 1000 else null,
            mode = if (a.has(FileAttributes.Flag.MODE)) a.mode.permissionsMask and 0xfff else null,
            uid = if (ids) a.uid else null, gid = if (ids) a.gid else null,
            linkTarget = target, targetType = targetType,
        )
    }

    private fun lstatOrNull(path: String): FileAttributes? = try {
        sftp.lstat(path)
    } catch (e: Exception) {
        val fe = Ssh.sftpError(path, e)
        if (fe.error == FsError.NOT_FOUND) null else throw fe
    }

    override fun list(path: String): List<RemoteStat> = run(path) {
        val found = ListingCollector(path)
        // Convert each entry as it arrives. sshj leaves out "." and "..", and would hold the whole list first.
        sftp.ls(path, RemoteResourceSelector { info ->
            found.add(toStat(RemotePaths.join(path, info.name), info.attributes))
            RemoteResourceSelector.Result.CONTINUE
        })
        found.entries
    }

    override fun stat(path: String): RemoteStat = run(path) { toStat(path, sftp.lstat(path)) }

    private fun closing(rf: RemoteFile, s: InputStream): InputStream = object : FilterInputStream(s) {
        override fun close() { try { super.close() } finally { runCatching { rf.close() } } }
    }

    /** sshj keeps a file's handle protected, and fsync@openssh.com needs it. */
    private class WritableFile(engine: SFTPEngine, path: String, handle: ByteArray) : RemoteFile(engine, path, handle) {
        fun fsync() {
            requester.request(requester.newExtendedRequest("fsync@openssh.com").putString(handle))
                .retrieve(FSYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS).ensureStatusPacketIsOK()
        }
    }

    private fun openWritable(path: String, modes: EnumSet<OpenMode>): WritableFile {
        val engine = sftp.sftpEngine
        val request = engine.newRequest(PacketType.OPEN).putString(path, engine.subsystem.remoteCharset)
            .putUInt32(OpenMode.toMask(modes).toLong()).putFileAttributes(FileAttributes.EMPTY)
        val handle = engine.request(request).retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .ensurePacketTypeIs(PacketType.HANDLE).readBytes()
        return WritableFile(engine, path, handle)
    }

    /**
     * SFTP v3 cannot constrain OPEN itself. A raced FIFO can block OPEN before FSTAT.
     * The user can cancel the job, though cancellation cannot prove server termination.
     * ADR 0012 removed a separate observed-path opt-in. Recheck before OPEN and on the
     * handle before any payload I/O or truncation.
     */
    private inline fun <F : RemoteFile, T> openRegular(before: FileAttributes?, open: () -> F,
        block: (F, FileAttributes) -> T): T {
        before?.let { requireRegular(it) }
        val file = open()
        try {
            val actual = file.fetchAttributes()
            requireRegular(actual, before)
            return block(file, actual)
        } catch (failure: Throwable) {
            runCatching { file.close() }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
    }

    override fun openInput(path: String, offset: Long): InputStream = run(path) {
        openRegular(sftp.lstat(path), { sftp.open(path, EnumSet.of(OpenMode.READ)) }) { rf, _ ->
            closing(rf, rf.ReadAheadRemoteFileInputStream(16, offset))
        }
    }

    override fun openOutput(path: String, append: Boolean): OutputStream = run(path) {
        val before = if (append) sftp.lstat(path) else lstatOrNull(path)
        if (before == null) return@run createOutput(path)
        openRegular(before, { openWritable(path, EnumSet.of(OpenMode.WRITE)) }) { rf, actual ->
            if (!append) rf.setLength(0)
            else if (!actual.has(FileAttributes.Flag.SIZE)) throw FsException(FsError.IO, "Missing file size")
            output(path, rf, if (append) actual.size else 0L)
        }
    }

    override fun openStage(expected: RemoteStat): OutputStream = run(expected.path) {
        val path = expected.path
        val before = sftp.lstat(path)
        toStat(path, before).requireStage(expected)
        openRegular(before, { openWritable(path, EnumSet.of(OpenMode.WRITE)) }) { rf, actual ->
            toStat(path, actual).requireStage(expected)
            output(path, rf, 0)
        }
    }

    private fun createOutput(path: String): OutputStream =
        openRegular(null, { openWritable(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)) }) { rf, _ ->
            output(path, rf, 0)
        }

    /**
     * Closing confirms every write, then flushes the file on its open handle (ADR-0013). The session
     * cannot tell whether the caller will delete another copy, so every written file is flushed.
     */
    private fun output(path: String, rf: WritableFile, start: Long): OutputStream {
        val file: RemoteFile = rf
        val out = file.RemoteFileOutputStream(start, 16)
        return object : FilterOutputStream(out) {
            // sshj sends each write as one SFTP request; servers reject requests over ~256 KiB.
            override fun write(b: ByteArray, off: Int, len: Int) {
                var o = off
                var left = len
                try {
                    while (left > 0) {
                        val n = minOf(left, WRITE_CHUNK)
                        out.write(b, o, n)
                        o += n; left -= n
                    }
                } catch (e: Exception) { throw Ssh.sftpError(path, e) }
            }
            override fun close() = run(path) {
                rf.use {
                    out.close()
                    if (fsyncSupported) flushFile(path, rf)
                }
            }
        }
    }

    /**
     * A server can offer the flush and still not do it: some refuse it by policy, others run on a
     * file system without it. That says nothing about the write, so the session stops asking.
     */
    private fun flushFile(path: String, rf: WritableFile) {
        try {
            rf.fsync()
        } catch (e: Exception) {
            if (e is SFTPException && e.statusCode in CANNOT_FLUSH) {
                fsyncSupported = false
                return
            }
            val cause = Ssh.sftpError(path, e)
            if (cause.error == FsError.DISCONNECTED) throw cause
            throw FsException(FsError.IO, "The server did not confirm that $path is on its disk.", e)
        }
    }

    override fun mkdir(path: String) = run(path) {
        if (lstatOrNull(path) != null) exists(FsError.EXISTS, path)
        sftp.mkdir(path)
    }

    override fun createFile(path: String) = run(path) {
        if (lstatOrNull(path) != null) exists(FsError.EXISTS, path)
        names.createFile(path)
    }

    override fun checkNewFile(path: String) = run(path) { names.checkNewFile(path) }

    override fun delete(path: String) = run(path) {
        if (path == "/") throw FsException(FsError.INVALID, "The server's root folder cannot be deleted")
        val a = sftp.lstat(path)
        if (a.type == FileMode.Type.DIRECTORY) {
            var empty = true
            sftp.ls(path, RemoteResourceSelector { empty = false; RemoteResourceSelector.Result.BREAK })
            if (!empty) throw FsException(FsError.NOT_EMPTY, "Folder is not empty: $path")
            sftp.rmdir(path)
        } else {
            sftp.rm(path)
        }
    }

    override fun rename(from: String, to: String) = run(from) { names.rename(from, to) }

    override val nameGuaranteed: Boolean get() = names.guaranteed

    override fun checkPublish(path: String, expected: Entry, staged: String) =
        run(path) { names.requirePublishable(path, staged) }

    override fun publishNoReplace(from: String, to: String, etag: String?) = run(from) { names.publish(from, to) }

    override fun setAside(from: String, to: String, expected: Entry) = run(from) { names.setAside(from, to) }

    override fun restoreBackup(from: String, to: String, type: EntryType) = run(from) { names.publish(from, to) }

    override fun checkRestore(path: String) = run(path) { names.checkRestore(path) }

    override fun setModified(path: String, millis: Long): Boolean = run(path) {
        change(path, FileAttributes.Flag.ACMODTIME) { now ->
            val atime = if (now.has(FileAttributes.Flag.ACMODTIME)) now.atime else millis / 1000
            withAtimeMtime(atime, millis / 1000)
        }
        true
    }

    override fun setMode(path: String, mode: Int) = run(path) {
        change(path, FileAttributes.Flag.MODE) { withPermissions(mode and 0xfff) }
    }

    override fun setOwner(path: String, uid: Int?, gid: Int?) = run(path) {
        if (uid == null && gid == null) return@run
        change(path, FileAttributes.Flag.UIDGID) { now -> withUIDGID(uid ?: now.uid, gid ?: now.gid) }
    }

    private val lsetstatSupported = sftp.sftpEngine.supportsServerExtension("lsetstat", "openssh.com")
    /** What this server could change only with SETSTAT, although it offers lsetstat@openssh.com. */
    private val lsetstatRefused = EnumSet.noneOf(FileAttributes.Flag::class.java)

    /**
     * Changes [kind] of the entry at [path], and never of a file that a link there points to (ADR-0018).
     * SETSTAT follows a link that appears after the check. lsetstat@openssh.com does not.
     */
    private fun change(path: String, kind: FileAttributes.Flag, set: FileAttributes.Builder.(FileAttributes) -> Unit) {
        fun changed() = FileAttributes.Builder().apply { set(lstatUnlinked(path)) }.build()
        val offered = lsetstatSupported && kind !in lsetstatRefused
        if (offered) {
            val attributes = changed()
            try {
                return lsetstat(path, attributes)
            } catch (e: SFTPException) {
                if (!lsetstatUnavailable(path, e.statusCode)) throw e
            }
        }
        sftp.setattr(path, changed())
        // The same change worked this way, so the other request was at fault and not the change.
        if (offered) lsetstatRefused.add(kind)
    }

    private fun lstatUnlinked(path: String): FileAttributes {
        val now = sftp.lstat(path)
        val type = if (now.has(FileAttributes.Flag.MODE)) now.type else FileMode.Type.UNKNOWN
        if (type == FileMode.Type.SYMLINK) throw FsException(FsError.UNSUPPORTED,
            "\"${RemotePaths.name(path)}\" is a link. The change would go to the file it points to, so nothing was changed.")
        if (type == FileMode.Type.UNKNOWN) throw FsException(FsError.UNSUPPORTED,
            "The server did not say whether \"${RemotePaths.name(path)}\" is a link, so nothing was changed.")
        return now
    }

    private fun lsetstat(path: String, attributes: FileAttributes) {
        val engine = sftp.sftpEngine
        val request = engine.newExtendedRequest("lsetstat@openssh.com").putString(path, engine.subsystem.remoteCharset)
            .putFileAttributes(attributes)
        engine.request(request).retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS).ensureStatusPacketIsOK()
    }

    /**
     * OpenSSH answers FAILURE for every mode change if its C library has no such call (glibc before 2.32)
     * or needs a /proc that is missing, as in a chroot. A disk error looks the same, but then SETSTAT fails
     * too. PERMISSION_DENIED is usually about the change. OpenSSH before 8.6 also sends it for a request
     * that its administrator turned off, and then for one that changes nothing as well.
     */
    private fun lsetstatUnavailable(path: String, answer: Response.StatusCode): Boolean = when (answer) {
        Response.StatusCode.OP_UNSUPPORTED, Response.StatusCode.FAILURE -> true
        Response.StatusCode.PERMISSION_DENIED -> try {
            lsetstat(path, FileAttributes.EMPTY)
            false
        } catch (e: SFTPException) {
            e.statusCode == Response.StatusCode.PERMISSION_DENIED
        }
        else -> false
    }

    override fun symlink(path: String, target: String) = run(path) {
        if (lstatOrNull(path) != null) exists(FsError.EXISTS, path)
        // OpenSSH (and servers built on its sftp-server) read SSH_FXP_SYMLINK arguments in reverse
        // order to the SFTP draft; sshj sends draft order, so swap them for those servers.
        if (reversedSymlinkArgs) sftp.symlink(target, path) else sftp.symlink(path, target)
        val made = lstatOrNull(path)
        if (made == null || made.type != FileMode.Type.SYMLINK) throw FsException(FsError.IO, "The server did not create the link as requested")
    }

    private val reversedSymlinkArgs: Boolean = client.transport.serverVersion.let { v ->
        v.contains("OpenSSH", ignoreCase = true) || v.contains("dropbear", ignoreCase = true)
    }

    private fun extended(name: String, vararg args: String) {
        val engine = sftp.sftpEngine
        val req = engine.newExtendedRequest(name)
        args.forEach { req.putString(it) }
        engine.request(req).retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS).ensureStatusPacketIsOK()
    }

    override fun hardlink(existing: String, path: String) = run(path) {
        if (!hardlinkSupported) throw FsException(FsError.UNSUPPORTED, "This server cannot create hard links")
        if (lstatOrNull(path) != null) exists(FsError.EXISTS, path)
        extended("hardlink@openssh.com", existing, path)
    }

    override fun replaceContents(path: String, write: (OutputStream) -> Unit): Boolean {
        val parent = RemotePaths.parent(path) ?: throw FsException(FsError.INVALID, "Cannot replace the root folder")
        val original = run(path) { lstatOrNull(path) }
        if (original != null) {
            requireRegular(original)
            if (!posixRenameSupported) throw FsException(FsError.UNSUPPORTED, "Server cannot safely replace this file")
        }
        if (original == null) run(path) { names.requirePublishable(path, null) }
        val temp = RemotePaths.join(parent, ".fx-${UUID.randomUUID()}.tmp")
        val stream = run(temp) { createOutput(temp) }
        try {
            stream.use(write)
            if (original != null) run(path) {
                change(temp, FileAttributes.Flag.MODE) { withPermissions(original.mode.permissionsMask and 0xfff) }
                requireRegular(sftp.lstat(path), original)
            }
        } catch (failure: Throwable) {
            runCatching { sftp.rm(temp) }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
        // A lost response is ambiguous. Leave the completed upload for reconciliation.
        try {
            if (original == null) run(path) { names.publish(temp, path) }
            else run(path) { extended("posix-rename@openssh.com", temp, path) }
        } catch (failure: FsException) {
            throw FsException(failure.error, "Save not confirmed. Check $path and $temp", failure)
        }
        return posixRenameSupported
    }

    override fun capabilities() = sftpCapabilities(posixRenameSupported, hardlinkSupported, fsyncSupported)

    override fun abort() = cancel.abort()

    override fun close() {
        runCatching { sftp.close() }
        runCatching { client.disconnect() }
    }
}


/**
 * [SftpNames] tries on each connection whether the server refuses occupied names, and refuses to
 * write where nothing does. [RemoteFileSystem] clears `mayOverwrite` for a file
 * that was published by link.
 */
internal fun sftpCapabilities(posixRename: Boolean, hardlink: Boolean, fsync: Boolean = true) = Capabilities(
    write = true, rename = true, chmod = true, chown = true, symlink = true,
    hardlink = hardlink, setModified = true, atomicReplace = posixRename, nativeMove = true,
    emptyOnlyDelete = true, publishNoReplace = true, recoverableReplace = true, mayOverwrite = true,
    unflushedWrites = !fsync,
    note = buildList {
        add("SFTP cannot prevent a path changing during open")
        if (!posixRename) add("files cannot be replaced in one step on this server")
        if (!hardlink) add("hard links are not offered by this server")
    }.joinToString("; "),
)

internal fun requireRegular(actual: FileAttributes, before: FileAttributes? = null) {
    if (!actual.has(FileAttributes.Flag.MODE) || actual.type != FileMode.Type.REGULAR) {
        if (actual.has(FileAttributes.Flag.MODE) && actual.type == FileMode.Type.SYMLINK)
            throw FsException(FsError.UNSUPPORTED, "This is a symbolic link. Open the file it points to if it still exists.")
        val directory = actual.has(FileAttributes.Flag.MODE) && actual.type == FileMode.Type.DIRECTORY
        throw FsException(if (directory) FsError.IS_DIRECTORY else FsError.UNSUPPORTED, "SFTP requires a regular file")
    }
    if (before == null) return
    if (before.mode.mask != actual.mode.mask ||
        (before.has(FileAttributes.Flag.SIZE) && (!actual.has(FileAttributes.Flag.SIZE) || actual.size != before.size)) ||
        (before.has(FileAttributes.Flag.ACMODTIME) && (!actual.has(FileAttributes.Flag.ACMODTIME) || actual.mtime != before.mtime)) ||
        (before.has(FileAttributes.Flag.UIDGID) && (!actual.has(FileAttributes.Flag.UIDGID) ||
            actual.uid != before.uid || actual.gid != before.gid))) {
        throw FsException(FsError.IO, "SFTP file changed during open")
    }
}

/**
 * Standard SFTP v3 RENAME, without the overwriting POSIX extension. Safe only for a private
 * random name, or after [SftpNames] has seen the server refuse an occupied name.
 */
internal fun sftpRenameExclusive(to: String, occupied: () -> Boolean, rename: () -> Unit) {
    if (occupied()) exists(FsError.EXISTS, to)
    try {
        rename()
    } catch (e: SFTPException) {
        if (e.statusCode == Response.StatusCode.FAILURE && runCatching(occupied).getOrDefault(false)) {
            throw FsException(FsError.EXISTS, "Already exists: $to", e)
        }
        throw e
    }
}
