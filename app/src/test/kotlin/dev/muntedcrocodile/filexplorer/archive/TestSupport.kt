// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import android.content.Context
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.fs.SiblingPublisher
import dev.muntedcrocodile.filexplorer.fs.joinPath
import dev.muntedcrocodile.filexplorer.fs.parentPath
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission

/** Local filesystem for host tests (LocalFileSystem needs android.system.Os). */
object JavaIoFileSystem : FileSystem {
    private val NF = LinkOption.NOFOLLOW_LINKS
    override fun handles(location: Location) = location is Location.Local
    private fun p(l: Location): Path = Paths.get((l as Location.Local).path)

    private inline fun <T> io(l: Location, block: () -> T): T = try { block() } catch (e: NoSuchFileException) {
        throw FsException(FsError.NOT_FOUND, "Not found: ${l.display}", e)
    } catch (e: FileAlreadyExistsException) {
        throw FsException(FsError.EXISTS, "Exists: ${l.display}", e)
    } catch (e: java.io.IOException) {
        throw FsException(FsError.IO, "${e.javaClass.simpleName}: ${e.message}", e)
    }

    override fun list(dir: Location): Listing = io(dir) {
        Files.list(p(dir)).use { s -> Listing(s.map { stat(Location.Local(it.toString())) }.toList()) }
    }

    override fun stat(location: Location): Entry = io(location) {
        val path = p(location)
        val a = Files.readAttributes(path, PosixFileAttributes::class.java, NF)
        val type = when {
            a.isSymbolicLink -> EntryType.SYMLINK
            a.isDirectory -> EntryType.DIRECTORY
            a.isRegularFile -> EntryType.FILE
            else -> EntryType.OTHER
        }
        var mode = 0
        for (perm in a.permissions()) mode = mode or (1 shl (8 - perm.ordinal))
        Entry(
            location = location, name = location.name, type = type, size = a.size(),
            modified = a.lastModifiedTime().toMillis(), mode = mode,
            inode = Files.getAttribute(path, "unix:ino", NF) as Long, device = Files.getAttribute(path, "unix:dev", NF) as Long,
            linkTarget = if (type == EntryType.SYMLINK) Files.readSymbolicLink(path).toString() else null,
            targetType = if (type == EntryType.SYMLINK) runCatching { if (Files.isDirectory(path)) EntryType.DIRECTORY else EntryType.FILE }.getOrNull() else null,
        )
    }

    override fun parent(location: Location) = parentPath((location as Location.Local).path)?.let { Location.Local(it) }
    override fun child(dir: Location, name: String) = Location.Local(joinPath((dir as Location.Local).path, name))
    override fun capabilities(location: Location) =
        Capabilities(write = true, rename = true, publishNoReplace = true, recoverableReplace = true, chmod = true, symlink = true, hardlink = true, setModified = true)

    override fun openInput(location: Location, offset: Long): InputStream = io(location) {
        Files.newInputStream(p(location)).also { it.skip(offset) }
    }
    override fun openOutput(location: Location): OutputStream = io(location) { Files.newOutputStream(p(location)) }
    override fun createDirectory(dir: Location, name: String): Location {
        validateName(name); val c = child(dir, name); io(c) { Files.createDirectory(p(c)) }; return c
    }
    override fun createFile(dir: Location, name: String): Location {
        validateName(name); val c = child(dir, name); io(c) { Files.createFile(p(c)) }; return c
    }
    override fun delete(location: Location) = io(location) { Files.delete(p(location)) }
    private fun publisher(stage: Location) = SiblingPublisher(capabilities(stage), ::stat,
        move = { entry, name -> rename(entry.location, name) }, remove = { delete(it.location) }, open = { openInput(it) })
    override fun publishNoReplace(staged: Location, newName: String) = publisher(staged).publish(staged, newName)
    override fun replaceRecoverably(
        staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
        verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
        beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
    ) = publisher(staged).replace(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback, onCommitted)
    override fun rename(location: Location, newName: String): Location {
        validateName(newName)
        val target = child(parent(location)!!, newName)
        if (Files.exists(p(target), NF)) throw FsException(FsError.EXISTS, "Exists: $newName")
        io(location) { Files.move(p(location), p(target)) }
        return target
    }
    override fun setModified(location: Location, millis: Long): Boolean {
        if (Files.isSymbolicLink(p(location))) return false
        Files.setLastModifiedTime(p(location), FileTime.fromMillis(millis)); return true
    }
    override fun setMode(location: Location, mode: Int) {
        val perms = PosixFilePermission.entries.filter { mode and (1 shl (8 - it.ordinal)) != 0 }.toSet()
        Files.setPosixFilePermissions(p(location), perms)
    }
    override fun createSymlink(dir: Location, name: String, target: String): Location {
        val c = child(dir, name); io(c) { Files.createSymbolicLink(p(c), Paths.get(target)) }; return c
    }
    override fun createHardLink(dir: Location, name: String, existing: Location): Location {
        val c = child(dir, name); io(c) { Files.createLink(p(c), p(existing)) }; return c
    }
    override fun localPath(location: Location) = (location as Location.Local).path
}

/** A filesystem standing in for a document provider: not local, so archives in it need staging. */
object FakeProviderFileSystem : FileSystem by JavaIoFileSystem {
    override fun handles(location: Location) = location is Location.Remote
    private fun local(l: Location) = Location.Local((l as Location.Remote).path)
    override fun stat(location: Location) = JavaIoFileSystem.stat(local(location)).copy(location = location)
    override fun openInput(location: Location, offset: Long) = JavaIoFileSystem.openInput(local(location), offset)
    override fun localPath(location: Location): String? = null
}

class FakeJobContext(
    override val id: String = "testjob-0000",
    override val recovered: Boolean = false,
    override val state: JSONObject = JSONObject(),
    private val onConflict: (Entry, String) -> ConflictDecision = { _, _ -> ConflictDecision(ConflictChoice.REPLACE) },
) : JobContext {
    val results = ArrayList<ItemResult>()
    val conflicts = ArrayList<String>()
    override val appContext: Context get() = throw UnsupportedOperationException()
    /** What the job wanted to wait. Its files stay as they are, so the test need not. */
    val waits = ArrayList<Long>()
    override suspend fun waitFor(millis: Long) { waits.add(millis) }
    override suspend fun checkpoint() {}
    override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {}
    override fun result(item: ItemResult) { results.add(item) }
    override val previousResults: List<ItemResult> get() = results
    override suspend fun resolveConflict(existing: Entry, incomingName: String, incoming: Entry?): ConflictDecision {
        conflicts.add(incomingName)
        return onConflict(existing, incomingName)
    }
    override fun saveState() {}
}

object TestEnv {
    private var done = false
    private val roots = ArrayList<Path>()

    /** A new folder for one test. It is deleted when the tests of this process are over. */
    @Synchronized
    fun init(): Path {
        val root = Files.createTempDirectory("fx-archive-test").also(roots::add)
        if (!done) {
            done = true
            Runtime.getRuntime().addShutdownHook(Thread { synchronized(this) { roots.forEach(::delete) } })
            FileSystems.register(JavaIoFileSystem)
            FileSystems.register(FakeProviderFileSystem)
            FileSystems.register(ArchiveFileSystem)
            // No JobQueue runs here. Password prompts pause and resume nothing.
            ArchivePasswords.jobControl = ArchivePasswords.JobControl({}, {})
        }
        ArchiveStaging.resumableJobs = { emptySet() }
        ArchiveStaging.init(root.resolve("staging").toFile())
        return root
    }

    /** Deletes [path] with all in it, also in folders that a test locked. Links are not followed. */
    private fun delete(path: Path) {
        runCatching {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                path.toFile().run { setReadable(true); setWritable(true); setExecutable(true) }
                Files.newDirectoryStream(path).use { it.toList() }.forEach(::delete)
            }
            Files.deleteIfExists(path)
        }
    }
}

fun Path.loc() = Location.Local(toAbsolutePath().toString())
