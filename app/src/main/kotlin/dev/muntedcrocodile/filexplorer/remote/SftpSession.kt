// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.SFTPClient
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit

class SftpSession(private val conn: Connection, internal val client: SSHClient) : ProtocolSession {
    private companion object { const val WRITE_CHUNK = 32 * 1024 }

    private val sftp: SFTPClient = try {
        client.newSFTPClient()
    } catch (e: Exception) {
        runCatching { client.disconnect() }
        throw FsException(FsError.UNSUPPORTED, "The server accepted the sign-in but does not offer file access (SFTP).", e)
    }

    val hardlinkSupported = sftp.sftpEngine.supportsServerExtension("hardlink", "openssh.com")
    val posixRenameSupported = sftp.sftpEngine.supportsServerExtension("posix-rename", "openssh.com")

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
        sftp.ls(path).filter { it.name != "." && it.name != ".." }.map { toStat(RemotePaths.join(path, it.name), it.attributes) }
    }

    override fun stat(path: String): RemoteStat = run(path) { toStat(path, sftp.lstat(path)) }

    private fun closing(rf: RemoteFile, s: InputStream): InputStream = object : FilterInputStream(s) {
        override fun close() { try { super.close() } finally { runCatching { rf.close() } } }
    }

    override fun openInput(path: String, offset: Long): InputStream = run(path) {
        if (sftp.stat(path).type == FileMode.Type.DIRECTORY) throw FsException(FsError.IS_DIRECTORY, "Is a folder: $path")
        val rf = sftp.open(path, EnumSet.of(OpenMode.READ))
        closing(rf, rf.ReadAheadRemoteFileInputStream(16, offset))
    }

    override fun openOutput(path: String, append: Boolean): OutputStream = run(path) {
        val rf = if (append) sftp.open(path, EnumSet.of(OpenMode.WRITE))
        else sftp.open(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC))
        val start = if (append) rf.length() else 0L
        val out = rf.RemoteFileOutputStream(start, 16)
        object : FilterOutputStream(out) {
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
            override fun close() { try { out.close() } catch (e: Exception) { throw Ssh.sftpError(path, e) } finally { runCatching { rf.close() } } }
        }
    }

    override fun mkdir(path: String) = run(path) {
        if (lstatOrNull(path) != null) exists(FsError.EXISTS, path)
        sftp.mkdir(path)
    }

    override fun createFile(path: String) = run(path) {
        if (lstatOrNull(path) != null) exists(FsError.EXISTS, path)
        sftp.open(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)).close()
    }

    override fun delete(path: String) = run(path) {
        if (path == "/") throw FsException(FsError.INVALID, "The server's root folder cannot be deleted")
        val a = sftp.lstat(path)
        if (a.type == FileMode.Type.DIRECTORY) {
            if (sftp.ls(path).any { it.name != "." && it.name != ".." }) throw FsException(FsError.NOT_EMPTY, "Folder is not empty: $path")
            sftp.rmdir(path)
        } else {
            sftp.rm(path)
        }
    }

    override fun rename(from: String, to: String) = run(from) {
        if (lstatOrNull(to) != null) exists(FsError.EXISTS, to)
        sftp.rename(from, to)
    }

    override fun setModified(path: String, millis: Long): Boolean = run(path) {
        val a = sftp.stat(path)
        val atime = if (a.has(FileAttributes.Flag.ACMODTIME)) a.atime else millis / 1000
        sftp.setattr(path, FileAttributes.Builder().withAtimeMtime(atime, millis / 1000).build())
        true
    }

    override fun setMode(path: String, mode: Int) = run(path) { sftp.chmod(path, mode and 0xfff) }

    override fun setOwner(path: String, uid: Int?, gid: Int?) = run(path) {
        if (uid == null && gid == null) return@run
        val a = sftp.stat(path)
        sftp.setattr(path, FileAttributes.Builder().withUIDGID(uid ?: a.uid, gid ?: a.gid).build())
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
        val temp = RemotePaths.join(parent, ".${RemotePaths.name(path)}.fx-${System.nanoTime().toString(36)}.tmp")
        val original = run(path) { lstatOrNull(path) }
        if (original?.type == FileMode.Type.DIRECTORY) throw FsException(FsError.IS_DIRECTORY, "Is a folder: $path")
        try {
            openOutput(temp, append = false).use(write)
            if (original != null && original.has(FileAttributes.Flag.MODE)) runCatching { sftp.chmod(temp, original.mode.permissionsMask and 0xfff) }
            return run(path) {
                if (posixRenameSupported) {
                    extended("posix-rename@openssh.com", temp, path)
                    true
                } else {
                    if (original != null) sftp.rm(path)
                    sftp.rename(temp, path)
                    false
                }
            }
        } catch (e: Throwable) {
            runCatching { sftp.rm(temp) }
            throw e
        }
    }

    override fun capabilities() = Capabilities(
        write = true, rename = true, chmod = true, chown = true, symlink = true,
        hardlink = hardlinkSupported, setModified = true, atomicReplace = posixRenameSupported, nativeMove = true,
        localShell = false,
        note = buildList {
            add("SFTP: changes apply on the server with your account's permissions")
            if (!posixRenameSupported) add("saving replaces files in two steps (the server has no atomic rename)")
            if (!hardlinkSupported) add("hard links are not offered by this server")
        }.joinToString("; "),
    )

    override fun close() {
        runCatching { sftp.close() }
        runCatching { client.disconnect() }
    }
}

