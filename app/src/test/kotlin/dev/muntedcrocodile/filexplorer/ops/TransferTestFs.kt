// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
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
