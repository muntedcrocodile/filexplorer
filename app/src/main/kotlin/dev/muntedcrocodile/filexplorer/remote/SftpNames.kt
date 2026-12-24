// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import java.util.UUID

/** Single SFTP requests. Each throws what sshj throws, so a refusal and a lost reply stay distinct. */
internal interface SftpRequests {
    /** Null only when the server says nothing has this name. */
    fun lstat(path: String): FileAttributes?
    /** OPEN with CREAT and EXCL, then close. */
    fun create(path: String)
    /** Standard RENAME, never the overwriting POSIX extension. */
    fun rename(from: String, to: String)
    /** hardlink@openssh.com. */
    fun link(existing: String, path: String)
    fun remove(path: String)
}

/** Ends the connection when the user cancels. */
internal class SftpCancel(private val graceMillis: Long = 3_000, private val close: () -> Unit) {
    fun abort() = close()
}

/**
 * Gives files their names on one SFTP connection without replacing what already has the name.
 *
 * The protocol says RENAME fails when the new name exists, but servers differ (ADR-0013).
 * SFTPGo and `rclone serve sftp` replace the file. rclone also ignores EXCL, and offers hard
 * links that it cannot make. LSTAT cannot make up for that, because a server may answer it from
 * a cache. So this class tries the server's behaviour on its own empty files.
 */
internal class SftpNames(
    private val server: SftpRequests, linksOffered: Boolean, private val cancel: SftpCancel = SftpCancel {},
) {
    /** Which requests this server refuses when the name is taken. */
    private class Refusals(val create: Boolean, val rename: Boolean)

    private var refusals: Refusals? = null
    private var links = linksOffered

    /**
     * Whether the last published name was free by the server's own guarantee. Only a hard link
     * gives one. The checks around RENAME leave a moment in which another program can take the name.
     */
    var guaranteed = false
        private set

    /** Fails before anything is written if a new name such as [path] cannot be claimed safely. */
    fun requireSafe(path: String) {
        if (!refusals(path).create) unsafe()
    }

    /** As [requireSafe], before a file is published. The app's own file at [staged] may already exist. */
    fun requirePublishable(path: String, staged: String?) = requireSafe(path)

    /**
     * Installs a job-owned file under a public name. A link fails if the name is taken. If the
     * connection is lost before the old name is removed, both names lead to the one file.
     */
    fun publish(from: String, to: String) {
        guaranteed = false
        if (!links) return rename(from, to)
        val stage = server.lstat(from) ?: throw FsException(FsError.NOT_FOUND, "Not found: $from")
        try {
            server.link(from, to)
        } catch (e: SFTPException) {
            if (e.unanswered) throw e
            // The status rarely says why. A taken name is visible. Otherwise links do not work
            // here, or the server hides the name, and rename() refuses that by itself.
            if (server.lstat(to) != null) throw taken(to, e)
            if (e.statusCode == StatusCode.OP_UNSUPPORTED) links = false
            return rename(from, to)
        }
        if (!stage.sameFile(server.lstat(to)))
            throw FsException(FsError.IO, "Publication not confirmed. Check $to and $from")
        try {
            server.remove(from)
        } catch (e: Exception) {
            throw FsException(Ssh.sftpError(from, e).error, "$to is complete, but $from may remain", e)
        }
        guaranteed = true
    }

    /** Moves the user's file to a private random name, which nothing else can have. */
    fun setAside(from: String, to: String) =
        sftpRenameExclusive(to, { server.lstat(to) != null }) { server.rename(from, to) }

    /**
     * Renames in one request, so a version of [from] saved a moment ago moves too. Where RENAME
     * replaces files, an empty placeholder claims the name first. Only a program that replaces
     * the placeholder before the RENAME arrives can then lose its file.
     */
    fun rename(from: String, to: String) {
        val moving = server.lstat(from) ?: throw FsException(FsError.NOT_FOUND, "Not found: $from")
        if (server.lstat(to) != null) exists(FsError.EXISTS, to)
        // No server tried replaces anything with a folder, and rename(2) replaces only an empty folder.
        if (moving.type == FileMode.Type.DIRECTORY) return setAside(from, to)
        val refusals = refusals(to)
        when {
            refusals.rename -> setAside(from, to)
            refusals.create -> renameOverPlaceholder(from, to)
            else -> unsafe()
        }
    }

    private fun renameOverPlaceholder(from: String, to: String) {
        try {
            server.create(to)
        } catch (e: SFTPException) {
            if (!e.unanswered && server.lstat(to) != null) throw taken(to, e)
            throw e
        }
        val placeholder = server.lstat(to)
        if (placeholder?.type != FileMode.Type.REGULAR || placeholder.size != 0L) throw taken(to)
        try {
            server.rename(from, to)
        } catch (e: Exception) {
            val refused = e is SFTPException && !e.unanswered
            val removed = refused && try {
                if (placeholder.sameFile(server.lstat(to))) server.remove(to)
                true
            } catch (cleanup: Exception) {
                e.addSuppressed(cleanup)
                false
            }
            if (removed) throw e
            throw FsException(Ssh.sftpError(from, e).error, "Rename not confirmed. Check $from and $to", e)
        }
    }

    /** Tries the server once per connection, on two empty files with private random names. */
    private fun refusals(path: String): Refusals = refusals ?: run {
        val dir = RemotePaths.parent(path) ?: "/"
        val (one, two) = List(2) { RemotePaths.join(dir, ".fx-probe-${UUID.randomUUID()}") }
        try {
            server.create(one)
            server.create(two)
            Refusals(create = refuses { server.create(one) }, rename = refuses { server.rename(one, two) })
        } finally {
            // Both are empty. The RENAME may already have consumed the first.
            for (name in listOf(one, two)) runCatching { server.remove(name) }
        }
    }.also { refusals = it }

    private fun refuses(request: () -> Unit): Boolean = try {
        request()
        false
    } catch (e: SFTPException) {
        if (e.unanswered) throw e
        true
    }

    private fun taken(path: String, cause: Exception? = null) =
        FsException(FsError.EXISTS, "Already exists: $path", cause)

    private fun unsafe(): Nothing = throw FsException(FsError.UNSUPPORTED,
        "This server can replace an existing file without saying so. FileXplorer does not create or rename files on it.")
}

/** The server gave no verdict, so the request may still have taken effect. */
private val SFTPException.unanswered: Boolean
    get() = statusCode in setOf(StatusCode.UNKNOWN, StatusCode.NO_CONNECTION, StatusCode.CONNECITON_LOST)

/** SFTP reports no inode. These fields can rule one file out, not prove it. */
private fun FileAttributes.sameFile(other: FileAttributes?): Boolean = other != null && mode.mask == other.mode.mask &&
    size == other.size && mtime == other.mtime && uid == other.uid && gid == other.gid
