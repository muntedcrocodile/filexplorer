// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.fs.SiblingPublisher
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Advertise the host fixture's exclusive rename only inside this test's scratch directory. */
internal open class TransferTestFs(private val root: Path) : FileSystem by JavaIoFileSystem {
    override fun handles(location: Location) = location is Location.Local && Path.of(location.path).startsWith(root)
    override fun capabilities(location: Location) =
        JavaIoFileSystem.capabilities(location).copy(publishNoReplace = true, recoverableReplace = true, emptyOnlyDelete = true)
    override fun stat(location: Location): Entry {
        val entry = JavaIoFileSystem.stat(location)
        val posix = Files.readAttributes(Path.of((location as Location.Local).path), "unix:dev,ino", LinkOption.NOFOLLOW_LINKS)
        return entry.copy(device = posix["dev"] as Long, inode = posix["ino"] as Long)
    }
    override fun list(dir: Location) = JavaIoFileSystem.list(dir).let { listing ->
        listing.copy(entries = listing.entries.map { stat(it.location) })
    }
    override fun deleteObserved(expected: Entry) = super<FileSystem>.deleteObserved(expected)
    private fun publisher(staged: Location) = SiblingPublisher(capabilities(requireNotNull(parent(staged))), ::stat,
        move = { e, name -> rename(e.location, name) }, remove = { delete(it.location) }, open = { openInput(it) })
    override fun publishNoReplace(staged: Location, newName: String) = publisher(staged).publish(staged, newName)
    override fun restoreBackupExclusive(backup: Entry, name: String) {
        publisher(backup.location).publish(backup.location, name, expected = backup)
    }
    override fun replaceRecoverably(
        staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
        verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
        beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
    ) =
        publisher(staged).replace(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback, onCommitted)
    override fun writeWithReceipt(location: Location, write: (java.io.OutputStream) -> Unit) =
        super<FileSystem>.writeWithReceipt(location, write)
}

/** Reports ctime and the link count, as Android's local storage does. */
internal open class LinkTimesFs(root: Path) : TransferTestFs(root) {
    override fun stat(location: Location): Entry {
        val entry = super.stat(location)
        val posix = Files.readAttributes(Path.of((location as Location.Local).path), "unix:ctime,nlink", LinkOption.NOFOLLOW_LINKS)
        return entry.copy(changed = (posix["ctime"] as java.nio.file.attribute.FileTime).toMillis(),
            links = (posix["nlink"] as Number).toLong())
    }
}

/**
 * WebDAV-like storage addressed by path alone. It reports validators that change with
 * contents but no device or inode, so a folder replaced at the same path differs only
 * in its ETag and modification time. Remote paths are the scratch directory's local paths.
 */
internal class PathAddressedFs(val id: String = java.util.UUID.randomUUID().toString()) : FileSystem by JavaIoFileSystem {
    fun at(path: Path) = Location.Remote(id, path.toString())
    private fun local(location: Location) = Location.Local((location as Location.Remote).path)
    private fun remote(location: Location) = Location.Remote(id, (location as Location.Local).path)
    private fun Entry.addressed() = copy(location = remote(location), device = null, inode = null,
        etag = "\"$modified-$size\"")
    override fun handles(location: Location) = location is Location.Remote && location.connectionId == id
    override fun capabilities(location: Location) = Capabilities(write = true, rename = true, publishNoReplace = true)
    override fun stat(location: Location) = JavaIoFileSystem.stat(local(location)).addressed()
    override fun list(dir: Location) = JavaIoFileSystem.list(local(dir)).let { listing ->
        listing.copy(entries = listing.entries.map { it.addressed() })
    }
    override fun parent(location: Location) = JavaIoFileSystem.parent(local(location))?.let(::remote)
    override fun child(dir: Location, name: String) = remote(JavaIoFileSystem.child(local(dir), name))
    override fun openInput(location: Location, offset: Long) = JavaIoFileSystem.openInput(local(location), offset)
    override fun openOutput(location: Location) = JavaIoFileSystem.openOutput(local(location))
    override fun createDirectory(dir: Location, name: String) = remote(JavaIoFileSystem.createDirectory(local(dir), name))
    override fun createFile(dir: Location, name: String) = remote(JavaIoFileSystem.createFile(local(dir), name))
    override fun delete(location: Location) = JavaIoFileSystem.delete(local(location))
    override fun deleteObserved(expected: Entry) = super<FileSystem>.deleteObserved(expected)
    override fun rename(location: Location, newName: String) = remote(JavaIoFileSystem.rename(local(location), newName))
    override fun publishNoReplace(staged: Location, newName: String) = rename(staged, newName)
    override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit) =
        publishNoReplace(staged, newName).also { onCreated(stat(it)) }
    override fun writeWithReceipt(location: Location, write: (java.io.OutputStream) -> Unit) =
        super<FileSystem>.writeWithReceipt(location, write)
    override fun localPath(location: Location): String? = null
}

/**
 * SFTP-like storage: whole-second times and neither validators nor identity. Only the last
 * path component is looked up without following links, so a symlinked parent gives one file
 * two addresses. Several instances over one directory act as profiles or protocols.
 */
internal open class SftpLikeFs(
    private val times: Boolean = true, val id: String = java.util.UUID.randomUUID().toString(),
) : FileSystem by JavaIoFileSystem {
    fun at(path: Path) = Location.Remote(id, path.toString())
    private fun local(location: Location) = Location.Local((location as Location.Remote).path)
    private fun remote(location: Location) = Location.Remote(id, (location as Location.Local).path)
    private fun Entry.addressed() = copy(location = remote(location), device = null, inode = null,
        modified = modified?.let { it / 1000 * 1000 })
    private val caps = Capabilities(write = true, rename = true, chmod = true, setModified = times,
        emptyOnlyDelete = true, publishNoReplace = true, recoverableReplace = true)
    private val publisher = SiblingPublisher(caps, { stat(it) }, move = { e, name -> rename(e.location, name) },
        remove = { delete(it.location) }, open = { openInput(it) })
    override fun handles(location: Location) = location is Location.Remote && location.connectionId == id
    override fun capabilities(location: Location) = caps
    override fun stat(location: Location) = JavaIoFileSystem.stat(local(location)).addressed()
    override fun list(dir: Location) = JavaIoFileSystem.list(local(dir)).let { listing ->
        listing.copy(entries = listing.entries.map { it.addressed() })
    }
    override fun parent(location: Location) = JavaIoFileSystem.parent(local(location))?.let(::remote)
    override fun child(dir: Location, name: String) = remote(JavaIoFileSystem.child(local(dir), name))
    override fun openInput(location: Location, offset: Long) = JavaIoFileSystem.openInput(local(location), offset)
    override fun openOutput(location: Location) = JavaIoFileSystem.openOutput(local(location))
    override fun createDirectory(dir: Location, name: String) = remote(JavaIoFileSystem.createDirectory(local(dir), name))
    override fun createFile(dir: Location, name: String) = remote(JavaIoFileSystem.createFile(local(dir), name))
    override fun delete(location: Location) = JavaIoFileSystem.delete(local(location))
    /** SFTP has nothing to bind a deletion to, so it compares every reported field. */
    override fun deleteObserved(expected: Entry) {
        check(stat(expected.location) == expected) { "Changed before deletion" }
        delete(expected.location)
    }
    override fun rename(location: Location, newName: String) = remote(JavaIoFileSystem.rename(local(location), newName))
    override fun publishNoReplace(staged: Location, newName: String) = publisher.publish(staged, newName)
    override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit) =
        publisher.publish(staged, newName, onCreated = onCreated)
    override fun restoreBackupExclusive(backup: Entry, name: String) {
        publisher.publish(backup.location, name, expected = backup)
    }
    override fun replaceRecoverably(
        staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
        verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
        beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
    ) = publisher.replace(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback, onCommitted)
    override fun setModified(location: Location, millis: Long) = JavaIoFileSystem.setModified(local(location), millis)
    override fun setMode(location: Location, mode: Int) = JavaIoFileSystem.setMode(local(location), mode)
    override fun writeWithReceipt(location: Location, write: (java.io.OutputStream) -> Unit) =
        super<FileSystem>.writeWithReceipt(location, write)
    override fun localPath(location: Location): String? = null
}
