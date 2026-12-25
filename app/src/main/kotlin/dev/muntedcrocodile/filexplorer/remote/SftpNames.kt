// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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

/** What the checks showed in one folder. An answer is null until a check has given it. */
internal class SftpFolder {
    /** Whether the server refuses each request when the name is taken. */
    @Volatile var refusesCreate: Boolean? = null
    @Volatile var refusesRename: Boolean? = null
    /** Whether a hard link works here, and only on a free name. */
    @Volatile var linksSafely: Boolean? = null
}

/** Answers by folder, because one account can join different storage in one tree. */
internal class SftpChecks {
    private val folders = ConcurrentHashMap<Pair<Any, String>, SftpFolder>()

    /** [profile] is the identity of the saved connection, which changes when the user edits it. */
    fun folder(profile: Any, dir: String): SftpFolder = folders.getOrPut(profile to dir) { SftpFolder() }

    companion object {
        private val job = ThreadLocal<SftpChecks?>()
        val current: SftpChecks? get() = job.get()

        /** Keeps the answers for one job, which can need a new connection for every file. */
        suspend fun <T> forJob(block: suspend () -> T): T =
            withContext(job.asContextElement(SftpChecks())) { block() }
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
    private val server: SftpRequests, private val linksOffered: Boolean, private val cancel: SftpCancel = SftpCancel {},
    private val profile: Any = Any(),
) {
    /** Outside a job the answers last as long as this connection. */
    private val own = SftpChecks()
    private fun folder(path: String) = (SftpChecks.current ?: own).folder(profile, RemotePaths.parent(path) ?: "/")

    /** Test files that may remain and that nobody has been told about yet, and what went wrong. */
    private val remaining = mutableListOf<String>()
    private var problem: FsException? = null

    /**
     * Whether the last published name was free by the server's own guarantee. Only a hard link
     * gives one. The checks around RENAME leave a moment in which another program can take the name.
     */
    var guaranteed = false
        private set

    /** Creates the empty file [path], unless the server could open an existing file instead. */
    fun createFile(path: String) = reporting(path, "Created $path") {
        if (!refusesCreate(path)) unprotected(null)
        server.create(path)
    }

    /**
     * Fails before anything is written if a file cannot be published as [path] safely.
     * Otherwise returns null, or a note naming test files that may remain.
     */
    fun checkNewFile(path: String): String? {
        naming(path) { tryPublication(path, null) }
        return takeRemaining()?.first
    }

    /** As [checkNewFile], just before publication. The app's own file at [staged] may already exist. */
    fun requirePublishable(path: String, staged: String?) =
        reporting(path, if (staged == null) "No file was changed" else "Not published yet. Check $staged") { tryPublication(path, staged) }

    /** Tries everything that publication needs, so that no check is left to fail while an original is moved. */
    private fun tryPublication(path: String, staged: String?) {
        if (!refusesCreate(path)) unprotected(staged)
        refusesRename(path)
    }

    /**
     * Installs a job-owned file under a public name. A link fails if the name is taken. If the
     * connection is lost before the old name is removed, both names lead to the one file.
     */
    fun publish(from: String, to: String) = reporting(from, "$to is complete") { install(from, to) }

    private fun install(from: String, to: String) {
        guaranteed = false
        if (!linksSafely(to)) return move(from, to, staged = from)
        val stage = server.lstat(from) ?: throw FsException(FsError.NOT_FOUND, "Not found: $from")
        // POSIX lets link() follow a symbolic link, which would give its target a second name.
        if (stage.type != FileMode.Type.REGULAR) return move(from, to, staged = from)
        try {
            server.link(from, to)
        } catch (e: SFTPException) {
            if (e.unanswered) throw e
            // The status rarely says why. A taken name is visible, unless the server hides it.
            // Then move() refuses it by itself.
            if (server.lstat(to) != null) throw taken(to, e)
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
    fun rename(from: String, to: String) = reporting(from, "Renamed to $to") { move(from, to, staged = null) }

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

    private fun refusesCreate(path: String): Boolean {
        val folder = folder(path)
        return folder.refusesCreate ?: tryOut(path) { name ->
            val one = name()
            server.create(one)
            refused({ server.create(one) }, onFreeName = { server.create(name()) }).also { folder.refusesCreate = it }
        }
    }

    /** Tries links on the same files, because publication needs both answers. */
    private fun refusesRename(path: String): Boolean {
        val folder = folder(path)
        return folder.refusesRename ?: tryOut(path) { name ->
            val one = name()
            server.create(one)
            val two = name()
            server.create(two)
            if (linksOffered) folder.linksSafely = try {
                refused({ server.link(one, two) }, onFreeName = { server.link(one, name()) })
            } catch (e: SFTPException) {
                if (e.unanswered) throw e
                false // Offered, but not possible here. RENAME will do.
            }
            refused({ server.rename(one, two) }, onFreeName = { server.rename(one, name()) }).also { folder.refusesRename = it }
        }
    }

    private fun linksSafely(path: String): Boolean {
        if (!linksOffered) return false
        val folder = folder(path)
        if (folder.linksSafely == null) refusesRename(path)
        return folder.linksSafely == true
    }

    /**
     * A request was refused for the name only if it fails on a taken name and then works on a
     * free one. The status alone does not tell. FAILURE can also mean a full disk, and
     * PERMISSION_DENIED can mean that this account may not overwrite. If the free name fails
     * too, that error is reported and says nothing about names.
     */
    private fun refused(onTakenName: () -> Unit, onFreeName: () -> Unit): Boolean {
        try {
            onTakenName()
        } catch (e: SFTPException) {
            if (e.unanswered) throw e
            onFreeName()
            return true
        }
        return false
    }

    /**
     * Runs one [check] on empty files with private random names in the folder of [path]. A check
     * that fails decides nothing. The files are removed whatever happens, also after Cancel.
     * One that may remain goes to [remaining]. It does not undo the result, because trying again
     * would only leave more.
     */
    private fun tryOut(path: String, check: (name: () -> String) -> Boolean): Boolean = cancel.finish {
        val dir = RemotePaths.parent(path) ?: "/"
        val names = mutableListOf<String>()
        try {
            check { RemotePaths.join(dir, ".fx-probe-${UUID.randomUUID()}").also { names += it } }
        } finally {
            var connected = true
            for (name in names) {
                if (connected) {
                    val failure = removalFailure(name) ?: continue
                    connected = failure is SFTPException && !failure.unanswered
                    // Publishing by link would leave every stage behind.
                    if (connected) folder(path).linksSafely = false
                    if (problem == null) problem = Ssh.sftpError(name, failure)
                }
                remaining += name
            }
        }
    }

    /** What to tell the user about [remaining], once. */
    private fun takeRemaining(): Pair<String, FsException>? {
        val cause = problem ?: return null
        val note = "These empty test files made by FileXplorer may remain: ${remaining.joinToString()}"
        remaining.clear()
        problem = null
        return note to cause
    }

    /** Adds the test files that may remain to the error of [block]. */
    private fun <T> naming(path: String, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        val (note, _) = takeRemaining() ?: throw e
        val failure = Ssh.sftpError(path, e)
        throw FsException(failure.error, "${failure.userMessage.trimEnd('.')}. $note", WebDavSession.RecoveryRequired(failure))
    }

    /** As [naming]. If only the test files are left to report, the error also says what was [done]. */
    private fun reporting(path: String, done: String, block: () -> Unit) {
        naming(path, block)
        val (note, cause) = takeRemaining() ?: return
        throw FsException(cause.error, "$done. $note", WebDavSession.RecoveryRequired(cause))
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
