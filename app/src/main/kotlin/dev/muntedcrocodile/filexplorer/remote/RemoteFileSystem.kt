// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.fs.SiblingPublisher
import dev.muntedcrocodile.filexplorer.fs.validateName
import java.io.InputStream
import java.io.OutputStream

/** [FileSystem] for [Location.Remote]: SFTP, SMB 3 and WebDAV through a shared [SessionPool]. */
class RemoteFileSystem(private val pool: SessionPool) : FileSystem {
    override fun handles(location: Location) = location is Location.Remote

    private fun remote(location: Location): Location.Remote =
        location as? Location.Remote ?: throw FsException(FsError.INVALID, "Not a remote location")

    private fun path(location: Location) = RemotePaths.normalize(remote(location).path)

    private fun at(base: Location.Remote, path: String) = base.copy(path = path)

    private fun entry(base: Location.Remote, s: RemoteStat) = Entry(
        location = at(base, s.path), name = if (s.path == "/") base.name else s.name, type = s.type,
        size = s.size, modified = s.modified, mode = s.mode, links = s.links, uid = s.uid, gid = s.gid,
        linkTarget = s.linkTarget, targetType = s.targetType, accessed = s.accessed, changed = s.changed,
        mimeType = s.mimeType, etag = s.etag, inode = s.fileIndex,
    )

    override fun list(dir: Location): Listing {
        val r = remote(dir)
        val items = pool.use(r) { it.listing(path(r)) }
        return Listing(items.entries.map { entry(r, it) }, complete = items.complete,
            note = if (items.complete) null else "Partial folder listing. Some entries could not be read or the listing exceeded the limit.")
    }

    override fun stat(location: Location): Entry {
        val r = remote(location)
        return entry(r, pool.use(r) { it.stat(path(r)) })
    }

    override fun parent(location: Location): Location? {
        val r = remote(location)
        return RemotePaths.parent(RemotePaths.normalize(r.path))?.let { at(r, it) }
    }

    override fun child(dir: Location, name: String): Location {
        validateName(name)
        val r = remote(dir)
        return at(r, RemotePaths.join(RemotePaths.normalize(r.path), name))
    }

    override fun capabilities(location: Location): Capabilities {
        val r = remote(location)
        return try {
            pool.use(r) { it.capabilities() }
        } catch (e: FsException) {
            Capabilities(note = "Not connected: ${e.userMessage}")
        }
    }

    override fun openInput(location: Location, offset: Long): InputStream {
        val r = remote(location)
        return pool.input(r, retry = true) { it.openInput(path(r), offset) }
    }

    /** Reads only the representation that [sameValidator] equates with the expected look. */
    internal fun openInput(location: Location, expectedEtag: String, size: Long?, modified: Long?): InputStream {
        val r = remote(location)
        return pool.input(r, retry = true) { session ->
            if (session !is WebDavSession) throw FsException(FsError.IO, "Cannot verify WebDAV revision")
            session.openInput(path(r), 0, expectedEtag, size, modified)
        }
    }

    override fun openOutput(location: Location): OutputStream {
        val r = remote(location)
        return pool.output(r) { it.openOutput(path(r), append = false) }
    }

    internal fun openStage(expected: Entry, beforeMutation: (ProtocolSession, Location.Remote) -> Unit): OutputStream {
        val r = remote(expected.location)
        val identity = RemoteStat(path(r), expected.name, expected.type, expected.size, expected.modified,
            changed = expected.changed, mode = expected.mode, uid = expected.uid, gid = expected.gid, links = expected.links,
            etag = expected.etag)
        return pool.output(r) {
            beforeMutation(it, parent(r) as Location.Remote)
            it.openStage(identity)
        }
    }

    internal fun deleteStage(stage: Entry, beforeMutation: (ProtocolSession, Location.Remote) -> Unit) {
        val r = remote(stage.location)
        pool.use(r, retry = false) {
            beforeMutation(it, parent(r) as Location.Remote)
            it.deleteBackup(path(r), stage)
        }
    }

    override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? =
        pool.use(remote(location), retry = false) { it.writeWithReceipt(path(location), write) }

    // Pin every phase, including rollback, to the same session. A reconnect could rebind
    // a saved connection and a replay could repeat a committed mutation.
    internal fun publisher(
        staged: Location,
        beforeMutation: ((ProtocolSession, Location.Remote) -> Unit)? = null,
        block: (SiblingPublisher) -> Location,
    ): Location {
        val base = remote(staged)
        return pool.use(base, retry = false) { session ->
            block(sessionPublisher(base, session, beforeMutation))
        }
    }

    internal fun sessionPublisher(
        base: Location.Remote, session: ProtocolSession,
        beforeMutation: ((ProtocolSession, Location.Remote) -> Unit)? = null,
    ): SiblingPublisher {
        val dir = parent(base) as? Location.Remote ?: throw FsException(FsError.INVALID, "Cannot publish a root")
        return SiblingPublisher(session.capabilities(),
            stat = { entry(base, session.statForPublication(path(it))) },
            open = { session.openInput(path(it), 0) },
            move = { from, name ->
                val target = child(dir, name)
                beforeMutation?.invoke(session, dir)
                session.publishNoReplace(path(from.location), path(target), from)
                target
            },
            remove = {
                beforeMutation?.invoke(session, dir)
                session.deleteBackup(path(it.location), it)
            },
            preflight = { session.checkPublish(path(it.location), it) },
            validateComponent = session::validateComponent,
            moveChangesValidators = session.moveChangesValidators,
            restore = { backup, name, type ->
                beforeMutation?.invoke(session, dir)
                session.restoreBackup(path(backup), path(child(dir, name)), type)
            },
        )
    }

    override fun publishNoReplace(staged: Location, newName: String) =
        publisher(staged) { it.publish(staged, newName) }

    override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit) =
        publisher(staged) { it.publish(staged, newName, onCreated) }

    override fun replaceRecoverably(
        staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
        verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?, onCommitted: ((Entry) -> Unit)?,
    ): Location {
        if (parent(expected.location) != parent(staged)) throw FsException(FsError.INVALID, "Replacement must be a sibling")
        return publisher(staged) { it.replace(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, onCommitted) }
    }

    override fun openAppend(location: Location): OutputStream {
        val r = remote(location)
        return pool.output(r) { it.openOutput(path(r), append = true) }
    }

    override fun createDirectory(dir: Location, name: String): Location {
        val target = child(dir, name) as Location.Remote
        pool.use(target, retry = false) { it.mkdir(target.path) }
        return target
    }

    override fun createFile(dir: Location, name: String): Location {
        val target = child(dir, name) as Location.Remote
        pool.use(target, retry = false) { it.createFile(target.path) }
        return target
    }

    override fun delete(location: Location) = delete(location, null)

    override fun delete(location: Location, isolationName: String?) {
        val r = remote(location)
        pool.use(r, retry = false) { it.delete(path(r), isolationName) }
    }

    override fun rename(location: Location, newName: String): Location {
        val r = remote(location)
        val parent = parent(r) ?: throw FsException(FsError.INVALID, "The connection's root folder cannot be renamed")
        val target = child(parent, newName) as Location.Remote
        pool.use(r, retry = false) { it.rename(path(r), target.path) }
        return target
    }

    override fun move(location: Location, newParent: Location, newName: String): Location? {
        val r = remote(location)
        if (newParent !is Location.Remote || newParent.connectionId != r.connectionId || newParent.fingerprint != r.fingerprint) return null
        val target = child(newParent, newName) as Location.Remote
        val from = path(r)
        if (target.path == from || target.path.startsWith("$from/")) throw FsException(FsError.INVALID, "A folder cannot be moved into itself")
        pool.use(r, retry = false) { it.rename(from, target.path) }
        return target
    }

    /** Copies a file on the server without downloading it; null when the server cannot (caller copies). */
    fun serverCopy(location: Location, newParent: Location, newName: String): Location? {
        val r = remote(location)
        if (newParent !is Location.Remote || newParent.connectionId != r.connectionId || newParent.fingerprint != r.fingerprint) return null
        val target = child(newParent, newName) as Location.Remote
        return if (pool.use(r, retry = false) { it.copy(path(r), target.path) }) target else null
    }

    override fun setModified(location: Location, millis: Long): Boolean {
        val r = remote(location)
        return pool.use(r, retry = false) { it.setModified(path(r), millis) }
    }

    override fun setMode(location: Location, mode: Int) {
        val r = remote(location)
        pool.use(r, retry = false) { it.setMode(path(r), mode) }
    }

    override fun setOwner(location: Location, uid: Int?, gid: Int?) {
        val r = remote(location)
        pool.use(r, retry = false) { it.setOwner(path(r), uid, gid) }
    }

    override fun createSymlink(dir: Location, name: String, target: String): Location {
        val link = child(dir, name) as Location.Remote
        pool.use(link, retry = false) { it.symlink(link.path, target) }
        return link
    }

    override fun createHardLink(dir: Location, name: String, existing: Location): Location {
        val link = child(dir, name) as Location.Remote
        val src = remote(existing)
        if (src.connectionId != link.connectionId || src.fingerprint != link.fingerprint) throw FsException(FsError.UNSUPPORTED, "Hard links must stay on the same server")
        pool.use(link, retry = false) { it.hardlink(path(src), link.path) }
        return link
    }

    override fun replaceContents(location: Location, write: (OutputStream) -> Unit): Boolean {
        val r = remote(location)
        return pool.use(r, retry = false) { it.replaceContents(path(r), write) }
    }
}
