// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import kotlinx.coroutines.CancellationException
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import java.util.UUID
import kotlin.concurrent.thread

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

/**
 * Cancel closes the connection, because nothing else ends a request that the server does not
 * answer. The few short requests in [finish] would leave an empty file behind if they were cut
 * off, so they get [graceMillis] to end first.
 */
internal class SftpCancel(private val graceMillis: Long = 3_000, private val close: () -> Unit) {
    private var finishing = false
    private var requested = false

    fun <T> finish(block: () -> T): T {
        synchronized(this) {
            if (requested) throw CancellationException("Remote operation cancelled")
            finishing = true
        }
        try {
            return block()
        } finally {
            val closeNow = synchronized(this) {
                finishing = false
                requested
            }
            if (closeNow) close()
        }
    }

    /** Never waits. */
    fun abort() {
        val wait = synchronized(this) {
            requested = true
            finishing
        }
        if (!wait) return close()
        thread(isDaemon = true, name = "sftp-cancel") {
            Thread.sleep(graceMillis)
            close()
        }
    }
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
    /** Whether the server refuses each request when the name is taken. Null until a check has shown it. */
    private var refusesCreate: Boolean? = null
    private var refusesRename: Boolean? = null
    private var links = linksOffered

    /**
     * Whether the last published name was free by the server's own guarantee. Only a hard link
     * gives one. The checks around RENAME leave a moment in which another program can take the name.
     */
    var guaranteed = false
        private set

    /** Creates the empty file [path], unless the server could open an existing file instead. */
    fun createFile(path: String) {
        if (!refusesCreate(path)) unprotected(null)
        server.create(path)
    }

    /** Fails before anything is written if a file cannot be published as [path] safely. */
    fun checkNewFile(path: String): String? {
        requirePublishable(path, null)
        return null
    }

    /**
     * As [checkNewFile], just before publication. The app's own file at [staged] may already
     * exist. Tries RENAME now too, so that no check is left to fail while an original is moved.
     */
    fun requirePublishable(path: String, staged: String?) {
        if (!refusesCreate(path)) unprotected(staged)
        refusesRename(path)
    }

    /**
     * Installs a job-owned file under a public name. A link fails if the name is taken. If the
     * connection is lost before the old name is removed, both names lead to the one file.
     */
    fun publish(from: String, to: String) {
        guaranteed = false
        if (!links) return move(from, to, staged = from)
        val stage = server.lstat(from) ?: throw FsException(FsError.NOT_FOUND, "Not found: $from")
        try {
            server.link(from, to)
        } catch (e: SFTPException) {
            if (e.unanswered) throw e
            // The status rarely says why. A taken name is visible. Otherwise links do not work
            // here, or the server hides the name, and move() refuses that by itself.
            if (server.lstat(to) != null) throw taken(to, e)
            if (e.statusCode == StatusCode.OP_UNSUPPORTED) links = false
            return move(from, to, staged = from)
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
    fun rename(from: String, to: String) = move(from, to, staged = null)

    private fun move(from: String, to: String, staged: String?) {
        val moving = server.lstat(from) ?: throw FsException(FsError.NOT_FOUND, "Not found: $from")
        if (server.lstat(to) != null) exists(FsError.EXISTS, to)
        // No server tried replaces anything with a folder, and rename(2) replaces only an empty folder.
        if (moving.type == FileMode.Type.DIRECTORY) return setAside(from, to)
        when {
            refusesRename(to) -> setAside(from, to)
            refusesCreate(to) -> renameOverPlaceholder(from, to)
            else -> unprotected(staged)
        }
    }

    private fun renameOverPlaceholder(from: String, to: String) = cancel.finish {
        fun unconfirmed(e: Exception) = FsException(Ssh.sftpError(from, e).error,
            "Rename not confirmed. Check $from and $to", WebDavSession.RecoveryRequired(e))
        try {
            server.create(to)
        } catch (e: SFTPException) {
            if (e.unanswered) throw unconfirmed(e)
            if (server.lstat(to) != null) throw taken(to, e)
            throw e
        }
        val placeholder = try { server.lstat(to) } catch (e: Exception) { throw unconfirmed(e) }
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
            throw if (removed) e else unconfirmed(e)
        }
    }

    private fun refusesCreate(path: String): Boolean = refusesCreate ?: tryOut(path, { refusesCreate = it }) { name ->
        val one = name()
        server.create(one)
        refused({ server.create(one) }, onFreeName = { server.create(name()) })
    }

    private fun refusesRename(path: String): Boolean = refusesRename ?: tryOut(path, { refusesRename = it }) { name ->
        val one = name()
        server.create(one)
        val two = name()
        server.create(two)
        refused({ server.rename(one, two) }, onFreeName = { server.rename(one, name()) })
    }

    /**
     * A request was refused for the name only if it fails on a taken name and then works on a
     * free one. FAILURE can also mean a full disk, and most servers send nothing clearer. Any
     * other failure says nothing about names, so it is reported as it is.
     */
    private fun refused(onTakenName: () -> Unit, onFreeName: () -> Unit): Boolean {
        try {
            onTakenName()
        } catch (e: SFTPException) {
            if (e.statusCode != StatusCode.FAILURE && e.statusCode != StatusCode.FILE_ALREADY_EXISTS) throw e
            onFreeName()
            return true
        }
        return false
    }

    /**
     * Runs one [check] on empty files with private random names in the folder of [path]. Its
     * result goes to [record] and holds for this connection. A check that fails decides nothing.
     * The files are removed whatever happens, also after Cancel. One that may remain is named.
     */
    private fun tryOut(
        path: String, record: (Boolean) -> Unit, check: (name: () -> String) -> Boolean,
    ): Boolean = cancel.finish {
        val dir = RemotePaths.parent(path) ?: "/"
        val names = mutableListOf<String>()
        val result = runCatching { check { RemotePaths.join(dir, ".fx-probe-${UUID.randomUUID()}").also { names += it } } }
        // A result stands even if a file cannot be removed. Trying again would only leave more.
        result.onSuccess(record)
        val remaining = mutableListOf<String>()
        var problem = result.exceptionOrNull()?.let { Ssh.sftpError(path, it) }
        var connected = true
        for (name in names) {
            if (connected) {
                val failure = removalFailure(name) ?: continue
                connected = failure is SFTPException && !failure.unanswered
                if (problem == null) problem = Ssh.sftpError(name, failure)
            }
            remaining += name
        }
        problem?.takeIf { remaining.isNotEmpty() }?.let {
            throw FsException(it.error, it.userMessage.trimEnd('.') + ". These empty test files made by FileXplorer may " +
                "remain: ${remaining.joinToString()}", WebDavSession.RecoveryRequired(it))
        }
        result.getOrThrow()
    }

    /** Null once nothing has this name. The check may have renamed the file, or never made it. */
    private fun removalFailure(name: String): Exception? = try {
        server.remove(name)
        null
    } catch (e: Exception) {
        val gone = e is SFTPException && !e.unanswered && runCatching { server.lstat(name) == null }.getOrDefault(false)
        if (gone) null else e
    }

    private fun taken(path: String, cause: Exception? = null) =
        FsException(FsError.EXISTS, "Already exists: $path", cause)

    /** [staged] is the app's own file that already exists. Without one, nothing has been written yet. */
    private fun unprotected(staged: String?): Nothing {
        val reason = "This server can't protect existing files from being overwritten"
        throw FsException(FsError.UNSUPPORTED,
            if (staged == null) "No file was changed. $reason" else "$reason. Check $staged")
    }
}

/** The server gave no verdict, so the request may still have taken effect. */
private val SFTPException.unanswered: Boolean
    get() = statusCode in setOf(StatusCode.UNKNOWN, StatusCode.NO_CONNECTION, StatusCode.CONNECITON_LOST)

/** SFTP reports no inode. These fields can rule one file out, not prove it. */
private fun FileAttributes.sameFile(other: FileAttributes?): Boolean = other != null && mode.mask == other.mode.mask &&
    size == other.size && mtime == other.mtime && uid == other.uid && gid == other.gid
