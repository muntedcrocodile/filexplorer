// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Failure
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
import java.util.Collections

/** Collection isolation and rollback must stay on a WebDAV session. */
internal interface WebDavCollections {
    fun isWebDav(location: Location.Remote): Boolean
    fun restoreCollection(original: Location.Remote, isolationName: String)
}

/** [FileSystem] for [Location.Remote]: SFTP, SMB 3 and WebDAV through a shared [SessionPool]. */
class RemoteFileSystem(private val pool: SessionPool) : FileSystem, WebDavCollections {
    /**
     * Files recently published under the server's own guarantee that the name was free. A caller
     * asks right after publishing. A forgotten file counts as not guaranteed.
     */
    private val guaranteed: MutableSet<Location> = Collections.synchronizedSet(Collections.newSetFromMap(
        object : LinkedHashMap<Location, Boolean>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Location, Boolean>?) = size > 256
        }))

    override fun handles(location: Location) = location is Location.Remote

    private fun remote(location: Location): Location.Remote =
        location as? Location.Remote ?: throw FsException(FsError.INVALID, "Not a remote location")

    private fun path(location: Location) = RemotePaths.normalize(remote(location).path)

    /** Runs again once on a new connection if the old one was lost. */
    private fun <T> look(location: Location, block: ProtocolSession.(path: String) -> T): T =
        pool.use(remote(location)) { it.block(path(location)) }

    /** Runs once, because a change whose answer was lost may have been made. */
    private fun <T> change(location: Location, block: ProtocolSession.(path: String) -> T): T =
        pool.use(remote(location), retry = false) { it.block(path(location)) }

    private fun create(dir: Location, name: String, block: ProtocolSession.(path: String) -> Unit): Location =
        child(dir, name).also { change(it, block) }

    override fun list(dir: Location): Listing {
        val items = look(dir) { listing(it) }
        return Listing(items.entries.map { it.on(remote(dir)) }, complete = items.complete,
            note = if (items.complete) null else "Partial folder listing. Some entries could not be read or the listing exceeded the limit.")
    }

    override fun stat(location: Location): Entry = look(location) { stat(it) }.on(remote(location))

    override fun parent(location: Location): Location.Remote? =
        RemotePaths.parent(path(location))?.let { remote(location).copy(path = it) }

    private fun parentOf(location: Location, atRoot: String) = parent(location) ?: throw FsException(FsError.INVALID, atRoot)

    override fun child(dir: Location, name: String): Location.Remote {
        validateName(name)
        return remote(dir).copy(path = RemotePaths.join(path(dir), name))
    }

    override fun capabilities(location: Location): Capabilities = try {
        val caps = look(location) { capabilities() }
        if (caps.mayOverwrite && location in guaranteed) caps.copy(mayOverwrite = false) else caps
    } catch (e: FsException) {
        // A job must not take these defaults for what the server can do.
        if (e.waitsForUser() && RemoteCancellation.current?.inJob == true) throw e
        Capabilities(note = "Not connected: ${e.userMessage}", unreachable = e.userMessage, mayOverwrite = true)
    }

    override fun openInput(location: Location, offset: Long): InputStream =
        pool.input(remote(location), retry = true) { it.openInput(path(location), offset) }

    /** Reads only the representation that [sameValidator] equates with the expected look. */
    internal fun openInput(location: Location, expectedEtag: String, size: Long?, modified: Long?): InputStream =
        pool.input(remote(location), retry = true) { session ->
            if (session !is WebDavSession) throw FsException(FsError.IO, "Cannot verify WebDAV revision")
            session.openInput(path(location), 0, expectedEtag, size, modified)
        }

    internal fun openStage(expected: Entry, beforeMutation: (ProtocolSession, Location.Remote) -> Unit): OutputStream {
        val r = remote(expected.location)
        return pool.output(r) {
            beforeMutation(it, requireNotNull(parent(r)))
            it.openStage(expected.copy(location = here(path(r))))
        }
    }

    internal fun deleteStage(stage: Entry, beforeMutation: (ProtocolSession, Location.Remote) -> Unit) = change(stage.location) {
        beforeMutation(this, requireNotNull(parent(stage.location)))
        deleteBackup(it, stage)
    }

    override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? =
        change(location) { writeWithReceipt(it, write) }

    // Pin every phase, including rollback, to the same session. A reconnect could rebind
    // a saved connection and a replay could repeat a committed mutation. Cancelling a job
    // leaves this session alone, so an interrupted replacement can put the original back.
    internal fun publisher(
        staged: Location,
        beforeMutation: ((ProtocolSession, Location.Remote) -> Unit)? = null,
        block: (SiblingPublisher) -> Location,
    ): Location = pool.use(remote(staged), retry = false, critical = true) { session ->
        block(sessionPublisher(remote(staged), session, beforeMutation))
    }

    internal fun sessionPublisher(
        base: Location.Remote, session: ProtocolSession,
        beforeMutation: ((ProtocolSession, Location.Remote) -> Unit)? = null,
    ): SiblingPublisher {
        val dir = parentOf(base, "Cannot publish a root")
        fun moveTo(name: String, move: (target: String) -> Unit): Location.Remote {
            val target = child(dir, name)
            beforeMutation?.invoke(session, dir)
            move(target.path)
            return target
        }
        return SiblingPublisher(session.capabilities(),
            stat = { session.statForPublication(path(it)).on(base) },
            open = { session.openInput(path(it), 0) },
            move = { from, name -> moveTo(name) { session.setAside(path(from.location), it, from) } },
            install = { stage, name ->
                guaranteed.remove(child(dir, name))
                val target = moveTo(name) { session.publishNoReplace(path(stage.location), it, stage) }
                if (session.nameGuaranteed) guaranteed.add(target)
                SiblingPublisher.Installed(target)
            },
            remove = {
                beforeMutation?.invoke(session, dir)
                session.deleteBackup(path(it.location), it)
            },
            preflight = { session.checkPublish(path(it.location), it, path(base)) },
            validateComponent = session::validateComponent,
            moveChangesValidators = session.moveChangesValidators,
            restore = { backup, name, type -> moveTo(name) { session.restoreBackup(path(backup), it, type) } },
        )
    }

    override fun publishNoReplace(staged: Location, newName: String) =
        publisher(staged) { it.publish(staged, newName) }

    override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit) =
        publisher(staged) { it.publish(staged, newName, onCreated = onCreated) }

    override fun restoreBackupExclusive(backup: Entry, name: String) {
        val base = remote(backup.location)
        // The check and the move use one session, as in [publisher].
        pool.use(base, retry = false, critical = true) { session ->
            session.checkRestore(child(requireNotNull(parent(base)), name).path)
            sessionPublisher(base, session).publish(base, name, expected = backup)
        }
    }

    override fun replaceRecoverably(
        staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
        verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
        beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
    ): Location {
        if (parent(expected.location) != parent(staged)) throw FsException(FsError.INVALID, "Replacement must be a sibling")
        return publisher(staged) {
            it.replace(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback, onCommitted)
        }
    }

    override fun createDirectory(dir: Location, name: String) = create(dir, name) { inFolder(dir) { mkdir(it) } }
    override fun createFile(dir: Location, name: String) = create(dir, name) { inFolder(dir) { createFile(it) } }

    /** Nothing exists yet at the new name, so what is gone is the folder. */
    private fun inFolder(dir: Location, make: () -> Unit) = try { make() } catch (e: FsException) {
        throw if (e.failure == Failure.GONE) FsException(Failure.GONE, path(dir), e) else e
    }

    override fun checkNewFile(target: Location) = change(target) { checkNewFile(it) }

    override fun delete(location: Location) = change(location) { delete(it) }

    override fun delete(location: Location, isolationName: String, expected: Entry) {
        if (expected.location != location || expected.type != EntryType.DIRECTORY)
            throw FsException(FsError.INVALID, "Expected the observed collection")
        withWebDav(location) { deleteObserved(it, expected, isolationName) }
    }

    override fun deleteObserved(expected: Entry) = change(expected.location) { deleteObserved(it, expected) }

    override fun isWebDav(location: Location.Remote) = pool.connection(location.connectionId).protocol == Protocol.WEBDAV

    private fun withWebDav(location: Location, block: WebDavSession.(path: String) -> Unit) = change(location) {
        (this as? WebDavSession ?: throw FsException(FsError.INVALID, "Expected a WebDAV collection")).block(it)
    }

    override fun restoreCollection(original: Location.Remote, isolationName: String) = withWebDav(original) {
        val parent = parentOf(original, "Cannot restore the server root")
        restoreBackup(child(parent, isolationName).path, it, EntryType.DIRECTORY)
    }

    override fun rename(location: Location, newName: String): Location {
        val target = child(parentOf(location, "The connection's root folder cannot be renamed"), newName)
        change(location) { rename(it, target.path) }
        return target
    }

    private fun sameServer(a: Location, b: Location) = a is Location.Remote && b is Location.Remote &&
        a.connectionId == b.connectionId && a.fingerprint == b.fingerprint

    override fun move(location: Location, newParent: Location, newName: String): Location? {
        if (!sameServer(location, newParent)) return null
        val target = child(newParent, newName)
        val from = path(location)
        if (target.path == from || target.path.startsWith("$from/")) throw FsException(FsError.INVALID, "A folder cannot be moved into itself")
        change(location) { rename(it, target.path) }
        return target
    }

    override fun setModified(location: Location, millis: Long) = change(location) { setModified(it, millis) }
    override fun setMode(location: Location, mode: Int) = change(location) { setMode(it, mode) }
    override fun setOwner(location: Location, uid: Int?, gid: Int?) = change(location) { setOwner(it, uid, gid) }
    override fun createSymlink(dir: Location, name: String, target: String) = create(dir, name) { symlink(it, target) }

    override fun createHardLink(dir: Location, name: String, existing: Location): Location {
        if (!sameServer(existing, dir)) throw FsException(FsError.UNSUPPORTED, "Hard links must stay on the same server")
        return create(dir, name) { hardlink(path(existing), it) }
    }
}
