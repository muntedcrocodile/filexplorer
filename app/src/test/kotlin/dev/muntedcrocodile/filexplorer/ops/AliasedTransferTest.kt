// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Remote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** One folder reached under two names, on storage that reports no identity. */
class AliasedTransferTest {
    private val root = TestEnv.init()
    private val home = Files.createDirectories(root.resolve("real/home"))
    private val photos = Files.createDirectory(home.resolve("photos"))
    private val file = write(photos.resolve("a.jpg"), "the only copy")
    /** link/home is home. The link itself is never the chosen destination. */
    private val alias = Files.createSymbolicLink(root.resolve("link"), Path.of("real")).resolve("home")
    private val sameItem = "Source and destination refer to the same item. Choose a different folder."
    private val sourceKept = "Source kept, because it may be the same file under another address"

    @After fun cleanup() { root.toFile().deleteRecursively() }

    private fun write(path: Path, text: String): Path {
        Files.writeString(path, text)
        return Files.setLastModifiedTime(path, FileTime.fromMillis(1_600_000_000_000))
    }

    private fun spec(source: Location, dest: Location, move: Boolean = true) = JSONObject()
        .put("sources", JSONArray().put(source.toJson())).put("dest", dest.toJson()).put("move", move)

    private fun answer(choice: ConflictChoice) = FakeJobContext { _, _ -> ConflictDecision(choice, applyToAll = true) }

    private fun transfer(source: Location, dest: Location, move: Boolean = true, job: FakeJobContext = answer(ConflictChoice.REPLACE)) =
        job.also { runBlocking { TransferJob.run(spec(source, dest, move), it) } }

    private fun names(dir: Path) = Files.list(dir).use { it.toList() }.map { it.fileName.toString() }.sorted()

    private fun FakeJobContext.last(name: String) = results.last { it.name == name }

    @Test fun replacingAFileWithItselfKeepsItAndFails() {
        for (move in listOf(true, false)) for (times in listOf(true, false)) {
            val fs = SftpLikeFs(times).also(FileSystems::register)
            val inode = Files.getAttribute(file, "unix:ino")
            val job = transfer(fs.at(file), fs.at(alias.resolve("photos")), move)
            assertEquals("the only copy", Files.readString(file))
            assertEquals(inode, Files.getAttribute(file, "unix:ino"))
            assertEquals(listOf("a.jpg"), names(photos))
            assertEquals(ItemResult("a.jpg", ItemOutcome.FAILED, sameItem), job.results.single())
        }
    }

    @Test fun twoProfilesOrProtocolsForOneFolderCannotReplaceAFileWithItself() {
        Remote.init(ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null))
        val from = SftpLikeFs().also(FileSystems::register)
        val to = SftpLikeFs().also(FileSystems::register)
        val job = transfer(from.at(file), to.at(photos))
        assertEquals("the only copy", Files.readString(file))
        assertEquals(listOf("a.jpg"), names(photos))
        assertEquals(ItemResult("a.jpg", ItemOutcome.FAILED, sameItem), job.results.single())
    }

    @Test fun anUnreadableSourceAlsoPutsTheOriginalBack() {
        val source = write(root.resolve("a.jpg"), "new")
        val fs = object : SftpLikeFs() {
            override fun stat(location: Location): Entry {
                if (location == at(source) && !Files.exists(file)) throw FsException(FsError.IO, "Connection lost")
                return super.stat(location)
            }
        }
        FileSystems.register(fs)
        val job = transfer(fs.at(source), fs.at(photos))
        assertEquals("the only copy", Files.readString(file))
        assertEquals("new", Files.readString(source))
        assertEquals(listOf("a.jpg"), names(photos))
        assertEquals(ItemResult("a.jpg", ItemOutcome.FAILED, "Connection lost"), job.results.single())
    }

    @Test fun replacingFromLocalStorageStillMovesTheFile() {
        FileSystems.register(TransferTestFs(root))
        val remote = SftpLikeFs().also(FileSystems::register)
        for (dest in listOf(photos.loc(), remote.at(photos))) {
            write(file, "older")
            val source = write(root.resolve("a.jpg"), "new")
            val job = transfer(source.loc(), dest)
            assertEquals("new", Files.readString(file))
            assertFalse(Files.exists(source))
            assertEquals(listOf("a.jpg"), names(photos))
            assertEquals(ItemOutcome.DONE, job.results.single().outcome)
        }
    }

    @Test fun replacingFromAServerCopiesTheFileAndKeepsItsSource() {
        FileSystems.register(TransferTestFs(root))
        val fs = SftpLikeFs().also(FileSystems::register)
        for (dest in listOf(photos.loc(), fs.at(photos))) {
            write(file, "older")
            val source = write(root.resolve("a.jpg"), "new")
            val job = transfer(fs.at(source), dest)
            assertEquals("new", Files.readString(file))
            assertEquals("new", Files.readString(source))
            assertEquals(listOf("a.jpg"), names(photos))
            val result = job.results.single()
            assertEquals(ItemOutcome.DONE, result.outcome)
            assertTrue(result.message, result.message!!.contains(sourceKept))
        }
        // Copy never removes a source, so it has nothing to explain.
        val copied = transfer(fs.at(root.resolve("a.jpg")), fs.at(photos), move = false).results.single()
        assertFalse(copied.message.orEmpty().contains(sourceKept))
    }

    @Test fun aKeptFileAlsoKeepsItsSourceFolders() {
        write(Files.createDirectories(photos.resolve("sub/deep")).resolve("b.jpg"), "second")
        write(photos.resolve("c.jpg"), "third")
        val other = Files.createDirectories(root.resolve("other/photos/sub/deep"))
        write(other.resolve("b.jpg"), "older")
        val fs = SftpLikeFs().also(FileSystems::register)
        val job = transfer(fs.at(photos), fs.at(root.resolve("other")))
        assertEquals("second", Files.readString(other.resolve("b.jpg")))
        assertEquals(listOf("sub"), names(photos))
        assertEquals("second", Files.readString(photos.resolve("sub/deep/b.jpg")))
        assertTrue(job.results.none { it.outcome == ItemOutcome.FAILED })
        for (name in listOf("photos", "photos/sub", "photos/sub/deep"))
            assertTrue(name, job.results.single { it.name == name }.message!!.startsWith("Source folder kept"))
    }

    /** Answers for the source from a cache that a rename through the other name doesn't clear. */
    @Test fun aCachedAnswerForTheSourceNeverAuthorisesItsRemoval() {
        val fs = object : SftpLikeFs() {
            private var cached: Entry? = null
            override fun stat(location: Location) = if (location != at(file)) super.stat(location)
                else cached ?: super.stat(location).also { cached = it }
        }
        FileSystems.register(fs)
        val job = transfer(fs.at(file), fs.at(alias.resolve("photos")))
        assertEquals("the only copy", Files.readString(file))
        assertEquals(listOf("a.jpg"), names(photos))
        assertTrue(job.results.single().message!!.contains(sourceKept))
    }

    /** A document that always looks unchanged, because its provider answers from its own database. */
    private inner class DatabaseProvider : FileSystem by JavaIoFileSystem {
        val document = Location.Document("content://sync.app/tree/root", "a.jpg")
        override fun handles(location: Location) = location == document
        override fun stat(location: Location) =
            Entry(document, "a.jpg", EntryType.FILE, "the only copy".length.toLong(), synthetic = setOf("deletable"))
        override fun parent(location: Location): Location? = null
        override fun capabilities(location: Location) = Capabilities(write = true)
        override fun openInput(location: Location, offset: Long) = JavaIoFileSystem.openInput(file.loc(), offset)
        override fun delete(location: Location) = Files.delete(file)
        override fun deleteObserved(expected: Entry) = super<FileSystem>.deleteObserved(expected)
    }

    @Test fun aDocumentIsKeptAfterReplacingTheSameFileAtAnotherAddress() {
        FileSystems.register(TransferTestFs(root))
        val remote = SftpLikeFs().also(FileSystems::register)
        val provider = DatabaseProvider().also(FileSystems::register)
        for (dest in listOf(remote.at(photos), photos.loc())) {
            val job = transfer(provider.document, dest)
            assertTrue("$dest", Files.exists(file))
            assertEquals("the only copy", Files.readString(file))
            assertEquals(listOf("a.jpg"), names(photos))
            assertEquals(ItemOutcome.DONE, job.results.single().outcome)
            assertTrue(job.results.single().message!!.contains(sourceKept))
        }
    }

    /**
     * [folder] holds f with contents A and [inner]/f with contents C. Moving it as planned
     * puts A where C is, so C must be moved first or left alone.
     */
    private fun nested(folder: Path, inner: String): Pair<Path, Path> {
        val first = write(Files.createDirectories(folder).resolve("f"), "contents A")
        return first to write(Files.createDirectories(folder.resolve(inner)).resolve("f"), "contents C, longer")
    }

    /**
     * Gives the folders in [top] an old time, as [write] does for files. Any later change to a
     * folder then shows in whole seconds, whatever size the test host reports for a folder.
     */
    private fun ageFolders(top: Path) = Files.walk(top).use { it.toList() }.filter { Files.isDirectory(it) }
        .forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(1_600_000_000_000)) }

    private val stillToMove = "which this job has not moved yet. Both files were kept."

    /** The refused stage was in this source folder for a moment, so the job leaves the folder alone. */
    private val folderChanged = "Source changed before copying. Source kept."

    @Test fun aLocalReplaceNeverDestroysAFileTheJobStillHasToMove() {
        val outer = Files.createDirectories(root.resolve("a/x"))
        val source = outer.resolve("x")
        val (pending, incoming) = nested(source, "x")
        // The inner folder is listed first, so its f reaches the outer f before that is moved.
        var backups = 0
        FileSystems.register(object : TransferTestFs(root) {
            override fun list(dir: Location) = super.list(dir).let { listing ->
                listing.copy(entries = listing.entries.sortedBy { it.type != EntryType.DIRECTORY })
            }
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location {
                backups++
                return super.replaceRecoverably(staged, expected, backupName, expectedStage, verifyOriginal,
                    verifyPublished, beforeRollback, onCommitted)
            }
        })
        val job = transfer(source.loc(), root.resolve("a").loc())
        assertEquals("contents C, longer", Files.readString(incoming))
        assertEquals(0, backups)
        val refused = job.results.single { it.name == "x/x/f" }
        assertEquals(ItemOutcome.FAILED, refused.outcome)
        assertEquals("The file to replace may be x/f, $stillToMove", refused.message)
        // The file it would have destroyed then moves as asked.
        assertEquals("contents A", Files.readString(outer.resolve("f")))
        assertEquals(ItemOutcome.DONE, job.results.last { it.name == "x/f" }.outcome)
        assertFalse(Files.exists(pending))
        assertEquals(listOf("x"), names(source))
    }

    @Test fun aLinkedReplaceNeverDestroysAFileTheJobStillHasToMove() {
        val source = root.resolve("a/x")
        val (first, pending) = nested(source, "sub/x")
        val link = Files.createSymbolicLink(root.resolve("shortcut"), Path.of("a"))
        val fs = object : SftpLikeFs() {
            override fun list(dir: Location) = super.list(dir).let { listing ->
                listing.copy(entries = listing.entries.sortedBy { it.type == EntryType.DIRECTORY })
            }
        }
        FileSystems.register(fs)
        ageFolders(source)
        val job = transfer(fs.at(source), fs.at(link.resolve("x/sub")))
        assertEquals("contents A", Files.readString(first))
        assertEquals(ItemResult("x/f", ItemOutcome.FAILED, "The file to replace may be x/sub/x/f, $stillToMove"),
            job.results.single { it.name == "x/f" })
        val survivors = Files.walk(root.resolve("a")).use { it.toList() }.filter { it.fileName.toString() == "f" }
            .map { Files.readString(it) }.sorted()
        assertEquals(listOf("contents A", "contents C, longer"), survivors)
        assertEquals("contents C, longer", Files.readString(pending))
        assertEquals("$folderChanged 1 item in it was left out too.", job.last("x/sub/x").message)
    }

    /** The server and local storage have no identity in common, but the planned entry matches. */
    @Test fun aFileReachedFromTheServerAndLocallyIsPutBackIfTheJobStillHasToMoveIt() {
        val source = root.resolve("a/x")
        val (first, pending) = nested(source, "sub/x")
        FileSystems.register(TransferTestFs(root))
        val fs = object : SftpLikeFs() {
            override fun list(dir: Location) = super.list(dir).let { listing ->
                listing.copy(entries = listing.entries.sortedBy { it.type == EntryType.DIRECTORY })
            }
        }
        FileSystems.register(fs)
        val inode = Files.getAttribute(pending, "unix:ino")
        val job = transfer(fs.at(source), source.resolve("sub").loc(), move = false)
        assertEquals("contents A", Files.readString(first))
        assertEquals("contents C, longer", Files.readString(pending))
        assertEquals(inode, Files.getAttribute(pending, "unix:ino"))
        assertEquals(listOf("f", "sub"), names(source.resolve("sub/x")))
        assertEquals(ItemResult("x/f", ItemOutcome.FAILED,
            "The file to replace may be x/sub/x/f, which this job has not copied yet. Both files were kept."),
            job.results.single { it.name == "x/f" })
    }

    /**
     * Lists folders first, so the inner f reaches the outer f before that is moved. Names are in
     * descending order, so x comes before c, c before b, and g before f.
     */
    private inner class InnerFirst : TransferTestFs(root) {
        override fun list(dir: Location) = super.list(dir).let { listing ->
            listing.copy(entries = listing.entries.sortedByDescending { it.name }.sortedBy { it.type != EntryType.DIRECTORY })
        }
    }

    /**
     * Replaces everything, and runs [edit] once, when the plan is already saved: at the first
     * question, or the first about [name].
     */
    private fun replaceAfter(name: String? = null, edit: () -> Unit): FakeJobContext {
        var edited = false
        return FakeJobContext { _, asked ->
            if (!edited && (name == null || asked == name)) {
                edited = true
                edit()
            }
            ConflictDecision(ConflictChoice.REPLACE, applyToAll = true)
        }
    }

    @Test fun aPendingLocalFileEditedAfterPlanningIsStillRecognised() {
        FileSystems.register(InnerFirst())
        Files.createSymbolicLink(root.resolve("again"), Path.of("top"))
        for (dest in listOf("top/a", "again/a")) for (swap in listOf(false, true)) {
            val outer = Files.createDirectories(root.resolve("top/a/x"))
            val (pending, incoming) = nested(outer.resolve("x"), "x")
            // The job asks about g after it has entered both x folders. A change to a source
            // folder before that stops the job before it reaches f.
            write(outer.resolve("x/g"), "outer g")
            write(outer.resolve("x/x/g"), "inner g, longer")
            val job = replaceAfter("g") {
                // An editor either writes in place or puts a new file under the old name.
                val target = if (swap) root.resolve("new") else pending
                Files.writeString(target, "edited while the job waited")
                if (swap) Files.move(target, pending, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            transfer(outer.resolve("x").loc(), root.resolve(dest).loc(), job = job)
            val case = "$dest, swap $swap"
            assertEquals(case, "edited while the job waited", Files.readString(pending))
            assertEquals(case, "contents C, longer", Files.readString(incoming))
            assertEquals(case, "The file to replace may be x/f, $stillToMove", job.last("x/x/f").message)
            root.resolve("top/a").toFile().deleteRecursively()
        }
    }

    @Test fun aPendingFileWhoseFolderWasReplacedAfterPlanningIsStillRecognised() {
        FileSystems.register(InnerFirst())
        val outer = Files.createDirectories(root.resolve("a/x"))
        val folder = Files.createDirectories(outer.resolve("x/b"))
        write(folder.resolve("f"), "contents A")
        val incoming = write(Files.createDirectories(outer.resolve("x/x/b")).resolve("f"), "contents C, longer")
        // The job asks about c after it has entered both x folders, and before it reaches b.
        for (path in listOf("x/c", "x/x/c")) Files.createDirectory(outer.resolve(path))
        val job = replaceAfter("c") {
            // The old folder stays, so the new one can't get its inode.
            Files.move(folder, root.resolve("old"))
            write(Files.createDirectory(folder).resolve("f"), "put there while the job waited")
        }
        transfer(outer.resolve("x").loc(), root.resolve("a").loc(), job = job)
        assertEquals("put there while the job waited", Files.readString(folder.resolve("f")))
        assertEquals("contents C, longer", Files.readString(incoming))
        assertEquals("The file to replace may be x/b/f, $stillToMove", job.last("x/x/b/f").message)
    }

    /** The pending file lies in the selected folder itself, so that folder's name is compared too. */
    @Test fun anEditedServerFileInTheSelectedFolderIsStillRecognised() {
        Remote.init(ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null))
        // The top of a connection or document tree has a name of its own, which proves nothing.
        for (top in listOf(false, true)) {
            val selected = Files.createDirectories(root.resolve(if (top) "a/start" else "a/x")).resolve("x")
            val (pending, incoming) = nested(selected, "x")
            val from = object : SftpLikeFs() {
                override fun parent(location: Location) =
                    if (top && location == at(selected)) null else super.parent(location)
                override fun stat(location: Location) = super.stat(location).let {
                    if (top && location == at(selected)) it.copy(name = "start") else it
                }
                override fun list(dir: Location) = super.list(dir).let { listing ->
                    listing.copy(entries = listing.entries.sortedBy { it.type != EntryType.DIRECTORY })
                }
            }
            FileSystems.register(from)
            val to = SftpLikeFs().also(FileSystems::register)
            val job = replaceAfter { Files.writeString(pending, "edited while the job waited") }
            transfer(from.at(selected), to.at(root.resolve("a")), job = job)
            val name = if (top) "start" else "x"
            assertEquals(name, "edited while the job waited", Files.readString(pending))
            assertEquals(name, "contents C, longer", Files.readString(incoming))
            assertEquals("The file to replace may be $name/f, $stillToMove", job.last("$name/x/f").message)
            root.resolve("a").toFile().deleteRecursively()
        }
    }

    /** Moves a/x into its own sub folder by way of a link, listing files first. */
    private fun moveIntoItself(fs: SftpLikeFs, job: FakeJobContext = answer(ConflictChoice.REPLACE)): FakeJobContext {
        FileSystems.register(fs)
        val link = root.resolve("shortcut")
        if (!Files.isSymbolicLink(link)) Files.createSymbolicLink(link, Path.of("a"))
        return transfer(fs.at(root.resolve("a/x")), fs.at(link.resolve("x/sub")), job = job)
    }

    private open class FilesFirst : SftpLikeFs() {
        override fun list(dir: Location) = super.list(dir).let { listing ->
            listing.copy(entries = listing.entries.sortedBy { it.type == EntryType.DIRECTORY })
        }
    }

    @Test fun aPendingServerFileEditedAfterPlanningIsStillRecognised() {
        val (first, pending) = nested(root.resolve("a/x"), "sub/x")
        val job = moveIntoItself(FilesFirst(), replaceAfter { Files.writeString(pending, "edited while the job waited") })
        assertEquals("edited while the job waited", Files.readString(pending))
        assertEquals("contents A", Files.readString(first))
        assertEquals("The file to replace may be x/sub/x/f, $stillToMove", job.last("x/f").message)
    }

    /**
     * The refused stage leaves no trace in its folder: the time is still in the same second, and
     * the folder's size is the same. The job can't see that change, so it goes on and moves the
     * pending file to where it belongs.
     */
    @Test fun aPendingServerFileStillMovesWhenItsFolderShowsNoChange() {
        val now = 1_700_000_000_000
        for (longer in listOf("", ", longer")) {
            val source = root.resolve("a/x")
            val first = write(Files.createDirectories(source).resolve("f"), "contents A")
            val pending = write(Files.createDirectories(source.resolve("sub/x")).resolve("f"), "contents C$longer")
            val job = moveIntoItself(object : FilesFirst() {
                private fun Entry.still() = copy(modified = modified?.coerceAtMost(now),
                    size = if (type == EntryType.DIRECTORY) 4096 else size)
                override fun stat(location: Location) = super.stat(location).still()
                override fun list(dir: Location) = super.list(dir).let { l -> l.copy(entries = l.entries.map { it.still() }) }
            })
            assertEquals("contents A", Files.readString(first))
            assertEquals("The file to replace may be x/sub/x/f, $stillToMove", job.last("x/f").message)
            assertEquals("contents C$longer", Files.readString(source.resolve("sub/x/sub/x/f")))
            assertFalse(Files.exists(pending))
            assertEquals(ItemOutcome.DONE, job.last("x/sub/x/f").outcome)
            val files = Files.walk(root.resolve("a")).use { it.toList() }.filter { Files.isRegularFile(it) }
            assertEquals(setOf(first, source.resolve("sub/x/sub/x/f")), files.toSet())
            root.resolve("a").toFile().deleteRecursively()
        }
    }

    /**
     * Storage that keeps the form a name was written in, but finds it in either one. The names
     * are encoded on disk, because the test host may not accept them.
     */
    private class EitherForm : FilesFirst() {
        private fun encode(path: String) = path.replace(COMPOSED, "%C").replace(DECOMPOSED, "%D")
        private fun disk(location: Location): Location {
            val path = encode((location as Location.Remote).path)
            val other = if (path.endsWith("%C")) path.dropLast(1) + "D" else path.dropLast(1) + "C"
            val found = if (path.substringAfterLast('/') in setOf("%C", "%D") && !Files.exists(Path.of(path)) &&
                Files.exists(Path.of(other))) other else path
            return location.copy(path = found)
        }
        override fun stat(location: Location) = super.stat(disk(location)).copy(location = location, name = location.name)
        override fun list(dir: Location) = super.list(dir).let { listing ->
            listing.copy(entries = listing.entries.map {
                val name = it.name.replace("%C", COMPOSED).replace("%D", DECOMPOSED)
                it.copy(location = child(dir, name), name = name)
            })
        }
        override fun openInput(location: Location, offset: Long) = super.openInput(disk(location), offset)
        override fun delete(location: Location) = super.delete(disk(location))
        override fun rename(location: Location, newName: String): Location.Remote {
            super.rename(disk(location), encode(newName))
            return child(requireNotNull(parent(location)), newName)
        }
        override fun setModified(location: Location, millis: Long) = super.setModified(disk(location), millis)
        override fun setMode(location: Location, mode: Int) = super.setMode(disk(location), mode)
        companion object {
            const val COMPOSED = "\u00e9"
            const val DECOMPOSED = "e\u0301"
        }
    }

    @Test fun aPendingFileWithAnotherUnicodeFormIsStillRecognised() {
        val source = root.resolve("a/x")
        val first = write(Files.createDirectories(source).resolve("%C"), "contents A")
        val pending = write(Files.createDirectories(source.resolve("sub/x")).resolve("%D"), "contents C, longer")
        ageFolders(source)
        val job = moveIntoItself(EitherForm())
        assertEquals("contents A", Files.readString(first))
        assertEquals("The file to replace may be x/sub/x/${EitherForm.DECOMPOSED}, $stillToMove",
            job.last("x/${EitherForm.COMPOSED}").message)
        assertEquals("contents C, longer", Files.readString(pending))
        assertEquals("$folderChanged 1 item in it was left out too.", job.last("x/sub/x").message)
    }

    /** Documents identified by inode. A renamed document keeps its ID and reports its new name. */
    private inner class RowProvider(private val top: Path, private val clockOffset: Long) : FileSystem by JavaIoFileSystem {
        fun at(path: Path) = Location.Document("content://rows.app/tree/top", Files.getAttribute(path, "unix:ino").toString())
        private fun path(location: Location) = Files.walk(top).use { it.toList() }.firstOrNull { at(it) == location }
            ?: throw FsException(FsError.NOT_FOUND, "missing")
        private fun entry(path: Path) = JavaIoFileSystem.stat(path.loc()).let {
            it.copy(location = at(path), device = null, inode = null, mode = null, modified = it.modified?.plus(clockOffset))
        }
        override fun handles(location: Location) = location is Location.Document && location.treeUri == "content://rows.app/tree/top"
        override fun stat(location: Location) = entry(path(location))
        override fun list(dir: Location) = JavaIoFileSystem.list(path(dir).loc()).let { listing ->
            listing.copy(entries = listing.entries.map { entry(Path.of((it.location as Location.Local).path)) }
                .sortedBy { it.type == EntryType.DIRECTORY })
        }
        override fun parent(location: Location): Location? = null
        override fun openInput(location: Location, offset: Long) = JavaIoFileSystem.openInput(path(location).loc(), offset)
    }

    @Test fun aPendingDocumentThatKeepsItsIdIsStillRecognised() {
        FileSystems.register(TransferTestFs(root))
        // With another clock the entries don't match, so only the lookup during the rename can tell.
        for (clockOffset in listOf(0L, 3_600_000L)) {
            val source = root.resolve("a/x")
            val (_, pending) = nested(source, "sub/x")
            // Folders made in the same millisecond would look like one item.
            Files.setLastModifiedTime(source, FileTime.fromMillis(1_500_000_000_000))
            val inode = Files.getAttribute(pending, "unix:ino")
            val provider = RowProvider(root.resolve("a"), clockOffset).also(FileSystems::register)
            val job = transfer(provider.at(source), source.resolve("sub").loc(), move = false)
            assertEquals("contents C, longer", Files.readString(pending))
            assertEquals(inode, Files.getAttribute(pending, "unix:ino"))
            assertEquals("The file to replace may be x/sub/x/f, which this job has not copied yet. Both files were kept.",
                job.last("x/f").message)
            assertEquals(listOf("f", "sub"), names(source.resolve("sub/x")))
            root.resolve("a").toFile().deleteRecursively()
        }
    }

    /** Counts reads of the old copy, before it is replaced. */
    private inner class CountingFs(private val readable: Boolean = true) : SftpLikeFs() {
        var oldReads = 0
        val lookups = HashMap<Location, Int>()
        override fun stat(location: Location): Entry {
            lookups[location] = (lookups[location] ?: 0) + 1
            return super.stat(location)
        }
        override fun openInput(location: Location, offset: Long): java.io.InputStream {
            val path = Path.of((location as Location.Remote).path)
            if (path.startsWith(root.resolve("dst")) && !path.fileName.toString().startsWith(".fx-") &&
                Files.list(path.parent).use { it.toList() }.none { it.fileName.toString().startsWith(".fx-backup-") }) {
                oldReads++
                if (!readable) throw FsException(FsError.ACCESS_DENIED, "Permission denied")
            }
            return super.openInput(location, offset)
        }
    }

    private fun duplicates(top: Path) = listOf("one", "two").map {
        write(Files.createDirectories(top.resolve("tree/$it")).resolve("LICENSE"), "same")
    }

    @Test fun duplicatesOnServersCanBeReplacedAgainAndAgain() {
        FileSystems.register(TransferTestFs(root))
        duplicates(root.resolve("src"))
        val copies = duplicates(root.resolve("dst"))
        for (local in listOf(false, true)) repeat(2) {
            val fs = CountingFs().also(FileSystems::register)
            val dest = root.resolve("dst")
            val job = transfer(fs.at(root.resolve("src/tree")), if (local) dest.loc() else fs.at(dest), move = false)
            assertTrue(job.results.toString(), job.results.all { it.outcome == ItemOutcome.DONE })
            for (copy in copies) assertEquals("same", Files.readString(copy))
            // Only the first one still had an unfinished twin.
            if (!local) assertEquals(1, fs.oldReads)
        }
    }

    @Test fun aDuplicateThatCannotBeComparedIsRefused() {
        duplicates(root.resolve("src"))
        val (one, _) = duplicates(root.resolve("dst"))
        val inode = Files.getAttribute(one, "unix:ino")
        val fs = CountingFs(readable = false).also(FileSystems::register)
        val job = transfer(fs.at(root.resolve("src/tree")), fs.at(root.resolve("dst")), move = false)
        val results = job.results.filter { it.name.endsWith("LICENSE") }
        assertEquals(List(2) { ItemOutcome.FAILED }, results.map { it.outcome })
        assertTrue(results.all { it.message!!.startsWith("The file to replace may be tree/") })
        assertEquals(inode, Files.getAttribute(one, "unix:ino"))
    }

    @Test fun manyFilesWithOneNameNeedNeitherExtraReadsNorLookupsOfEachOther() {
        val pages = (1..40).map { number ->
            val page = write(Files.createDirectories(root.resolve("src/site/page$number")).resolve("index.html"), "new".repeat(number))
            write(Files.createDirectories(root.resolve("dst/site/page$number")).resolve("index.html"), "older versions")
            page
        }
        val fs = CountingFs().also(FileSystems::register)
        val job = transfer(fs.at(root.resolve("src/site")), fs.at(root.resolve("dst")), move = false)
        assertTrue(job.results.toString(), job.results.all { it.outcome == ItemOutcome.DONE })
        assertEquals(0, fs.oldReads)
        for (page in pages) assertTrue("${fs.lookups[fs.at(page)]}", fs.lookups.getValue(fs.at(page)) < 20)
    }

    @Test fun manySelectedFilesWithOneNameAreLookedUpOncePerFolder() {
        val pages = (1..40).map { number ->
            write(Files.createDirectories(root.resolve("src/page$number")).resolve("index.html"), "new".repeat(number))
        }
        val copy = write(Files.createDirectories(root.resolve("dst")).resolve("index.html"), "older versions")
        val fs = CountingFs().also(FileSystems::register)
        val spec = spec(fs.at(pages[0]), fs.at(root.resolve("dst")), move = false)
            .put("sources", JSONArray(pages.map { fs.at(it).toJson() }))
        val job = answer(ConflictChoice.REPLACE)
        runBlocking { TransferJob.run(spec, job) }
        assertEquals(List(40) { ItemOutcome.DONE }, job.results.map { it.outcome })
        assertEquals("new".repeat(40), Files.readString(copy))
        assertEquals(0, fs.oldReads)
        for (page in pages) assertTrue("${fs.lookups[fs.at(page)]}", fs.lookups.getValue(fs.at(page)) < 20)
    }

    @Test fun manySelectedFoldersWithOneFileNameAreNotLookedUpForEachOther() {
        FileSystems.register(TransferTestFs(root))
        val folders = (1..40).map { Files.createDirectories(root.resolve("src/page$it")) }
        val pages = folders.mapIndexed { i, folder -> write(folder.resolve("index.html"), "new".repeat(i + 1)) }
        for (local in listOf(false, true)) {
            for (folder in folders)
                write(Files.createDirectories(root.resolve("dst/${folder.fileName}")).resolve("index.html"), "older versions")
            val fs = CountingFs().also(FileSystems::register)
            val dest = root.resolve("dst")
            val spec = spec(fs.at(folders[0]), if (local) dest.loc() else fs.at(dest), move = false)
                .put("sources", JSONArray(folders.map { fs.at(it).toJson() }))
            val job = answer(ConflictChoice.REPLACE)
            runBlocking { TransferJob.run(spec, job) }
            assertTrue(job.results.toString(), job.results.all { it.outcome == ItemOutcome.DONE })
            for (page in pages) assertTrue("${fs.lookups[fs.at(page)]}", fs.lookups.getValue(fs.at(page)) < 20)
        }
    }

    @Test fun aPendingFileMayBeReplacedByItsOwnContents() {
        FileSystems.register(InnerFirst())
        for (link in listOf(false, true)) {
            val outer = Files.createDirectories(root.resolve("a/x"))
            val inner = Files.createDirectories(outer.resolve("x/x"))
            for (dir in listOf(outer.resolve("x"), inner))
                if (link) Files.createSymbolicLink(dir.resolve("f"), Path.of("somewhere")) else write(dir.resolve("f"), "same")
            val job = transfer(outer.resolve("x").loc(), root.resolve("a").loc())
            assertEquals("link $link: ${job.results}", ItemOutcome.DONE, job.results.first { it.name == "x/x/f" }.outcome)
            val left = outer.resolve("x/f")
            if (link) assertEquals(Path.of("somewhere"), Files.readSymbolicLink(left))
            else assertEquals("same", Files.readString(left))
            root.resolve("a").toFile().deleteRecursively()
        }
    }

    /** Same name, size and time, but a different file, so nothing stands in the way. */
    @Test fun aLookalikeInTheSameJobDoesNotBlockALocalReplace() {
        val source = Files.createDirectories(root.resolve("src/tree"))
        for (folder in listOf("one", "two")) write(Files.createDirectory(source.resolve(folder)).resolve("LICENSE"), "same")
        val dest = Files.createDirectories(root.resolve("dst/tree/one"))
        write(dest.resolve("LICENSE"), "same")
        FileSystems.register(TransferTestFs(root))
        val job = transfer(source.loc(), root.resolve("dst").loc())
        assertTrue(job.results.toString(), job.results.all { it.outcome == ItemOutcome.DONE })
        assertFalse(Files.exists(source))
        assertEquals("same", Files.readString(dest.resolve("LICENSE")))
    }

    @Test fun keepBothInTheSameFolderKeepsTheContents() {
        val fs = SftpLikeFs().also(FileSystems::register)
        transfer(fs.at(file), fs.at(alias.resolve("photos")), job = answer(ConflictChoice.KEEP_BOTH))
        assertEquals(listOf("a (1).jpg"), names(photos))
        assertEquals("the only copy", Files.readString(photos.resolve("a (1).jpg")))
    }

    @Test fun mergingAFolderIntoItselfKeepsEverything() {
        for (times in listOf(true, false)) {
            write(photos.resolve("b.jpg"), "second")
            Files.createDirectories(photos.resolve("empty/nested"))
            val fs = SftpLikeFs(times).also(FileSystems::register)
            val job = transfer(fs.at(photos), fs.at(alias))
            assertEquals(listOf("a.jpg", "b.jpg", "empty"), names(photos))
            assertEquals("the only copy", Files.readString(file))
            assertEquals("second", Files.readString(photos.resolve("b.jpg")))
            assertTrue(Files.isDirectory(photos.resolve("empty/nested")))
            assertEquals(ItemOutcome.FAILED, job.last("photos/a.jpg").outcome)
            assertEquals(ItemOutcome.FAILED, job.last("photos/b.jpg").outcome)
            assertTrue(job.last("photos/empty/nested").message!!.startsWith("Source folder kept"))
            assertTrue(job.last("photos/empty").message!!.startsWith("Source folder kept"))
        }
    }

    @Test fun replacingEveryFileOfAFolderWithItselfKeepsTheirContents() {
        val files = mapOf("a.jpg" to "the only copy", "b.jpg" to "second", "c.jpg" to "third ".repeat(20_000))
        for ((name, text) in files) write(photos.resolve(name), text)
        fun contents() = names(photos).associateWith { Files.readString(photos.resolve(it)) }
        fun inodes() = names(photos).associateWith { Files.getAttribute(photos.resolve(it), "unix:ino") }
        val before = inodes()
        for (move in listOf(true, false)) for (times in listOf(true, false)) {
            val fs = SftpLikeFs(times).also(FileSystems::register)
            val job = transfer(fs.at(photos), fs.at(alias), move)
            assertEquals(files, contents())
            assertEquals(before, inodes())
            for (name in files.keys) assertEquals(ItemResult("photos/$name", ItemOutcome.FAILED, sameItem),
                job.results.single { it.name == "photos/$name" })
        }
    }

    @Test fun mergingAnEmptyFolderIntoItselfKeepsIt() {
        Files.delete(file)
        val fs = SftpLikeFs().also(FileSystems::register)
        val job = transfer(fs.at(photos), fs.at(alias))
        assertTrue(Files.isDirectory(photos))
        assertEquals("Source folder kept. It and the destination folder are both empty and may be the same folder.",
            job.results.single().message)
    }

    @Test fun anOrdinaryMergeStillRemovesItsSourceFolders() {
        write(Files.createDirectory(photos.resolve("sub")).resolve("c.jpg"), "third")
        Files.createDirectory(photos.resolve("new"))
        val other = Files.createDirectories(root.resolve("other/photos/sub"))
        val fs = SftpLikeFs().also(FileSystems::register)
        val job = transfer(fs.at(photos), fs.at(root.resolve("other")))
        assertFalse(Files.exists(photos))
        assertEquals("third", Files.readString(other.resolve("c.jpg")))
        assertEquals("the only copy", Files.readString(other.resolveSibling("a.jpg")))
        assertTrue(Files.isDirectory(other.resolveSibling("new")))
        assertTrue(job.results.none { it.outcome == ItemOutcome.FAILED })
    }

    @Test fun anUnlistableDestinationNeverAuthorisesFolderRemoval() {
        Files.delete(file)
        val fs = object : SftpLikeFs() {
            override fun list(dir: Location) = super.list(dir).copy(complete = dir != at(alias.resolve("photos")))
        }
        FileSystems.register(fs)
        val job = transfer(fs.at(photos), fs.at(alias))
        assertTrue(Files.isDirectory(photos))
        assertEquals(ItemOutcome.FAILED, job.results.last().outcome)
    }

    /** Stops at the [cut]th durable write, keeping exactly what was written. Null if the job ended first. */
    private fun interrupt(spec: JSONObject, cut: Int, worker: FakeJobContext = answer(ConflictChoice.REPLACE)): FakeJobContext? {
        var writes = 0
        var saved: FakeJobContext? = null
        val job = object : JobContext by worker {
            private fun persisted() {
                if (saved != null) throw CancellationException()
                if (++writes < cut) return
                saved = FakeJobContext(recovered = true, state = JSONObject(state.toString())) { _, _ -> error("Asked again") }
                    .also { it.results.addAll(worker.results) }
                throw CancellationException()
            }
            override fun saveState() = persisted()
            override fun saveState(vararg paths: List<String>) = persisted()
            override fun commit(result: ItemResult) { worker.commit(result); persisted() }
            override fun commit(result: ItemResult, vararg paths: List<String>) { worker.commit(result, *paths); persisted() }
        }
        try { runBlocking { TransferJob.run(spec, job) } } catch (_: CancellationException) { }
        return saved
    }

    @Test fun resumingAfterAnyInterruptionNeverLosesTheOnlyCopy() {
        var cut = 1
        while (true) {
            val fs = SftpLikeFs().also(FileSystems::register)
            val spec = spec(fs.at(file), fs.at(alias.resolve("photos")))
            val next = interrupt(spec, cut)
            if (next != null) runCatching { runBlocking { TransferJob.run(spec, next) } }
            val kept = Files.list(photos).use { it.toList() }.filter { !it.fileName.toString().startsWith(".fx-stage-") }
            assertEquals("cut $cut", 1, kept.size)
            assertEquals("cut $cut", "the only copy", Files.readString(kept.single()))
            if (kept.single() != file) {
                // A rollback that may still be in flight is reported, never repeated.
                assertTrue("cut $cut", next!!.results.last().message!!.contains(kept.single().fileName.toString()))
            }
            photos.toFile().listFiles()!!.forEach { it.delete() }
            write(file, "the only copy")
            if (next == null) break
            cut++
        }
        assertTrue("Only $cut steps", cut > 5)
    }

    /** Interrupts at every durable write, resumes, and reports the phase saved at that point. */
    private fun resumeOrdinaryReplaceEverywhere(from: (Path) -> Location, to: Location, check: (String, Path, FakeJobContext) -> Unit) {
        val source = root.resolve("a.jpg")
        val phases = HashSet<String>()
        var cut = 1
        while (true) {
            write(file, "older")
            write(source, "new")
            val spec = spec(from(source), to)
            val next = interrupt(spec, cut)
            if (next != null) {
                val phase = next.state.optJSONObject("item0")?.optString("phase").orEmpty()
                phases.add(phase)
                runCatching { runBlocking { TransferJob.run(spec, next) } }
                check(phase, source, next)
            }
            photos.toFile().listFiles()!!.forEach { it.delete() }
            Files.deleteIfExists(source)
            if (next == null) break
            cut++
        }
        assertTrue("$phases", phases.containsAll(listOf("writing", "publishing", "published")))
    }

    @Test fun aResumedLocalReplaceRemovesItsSourceOncePublished() {
        FileSystems.register(TransferTestFs(root))
        resumeOrdinaryReplaceEverywhere({ it.loc() }, photos.loc()) { phase, source, next ->
            // Resume never repeats a removal it had already started, so "deleting" keeps the source.
            if (phase in setOf("published", "deleted")) {
                assertFalse(phase, Files.exists(source))
                assertEquals(phase, "new", Files.readString(file))
                assertEquals(phase, ItemOutcome.DONE, next.results.last().outcome)
            } else assertTrue(phase, Files.exists(source) || Files.readString(file) == "new")
        }
    }

    @Test fun aResumedReplaceFromAServerNeverRemovesItsSource() {
        val fs = SftpLikeFs().also(FileSystems::register)
        resumeOrdinaryReplaceEverywhere({ fs.at(it) }, fs.at(photos)) { phase, source, next ->
            assertEquals(phase, "new", Files.readString(source))
            if (phase in setOf("published", "retained")) {
                assertEquals(phase, "new", Files.readString(file))
                assertEquals(phase, ItemOutcome.DONE, next.results.last().outcome)
                assertTrue(phase, next.results.last().message!!.contains(sourceKept))
            }
        }
    }

    /** Earlier versions saved "published" here. */
    @Test fun aFinishedReceiptFromAnEarlierVersionNeverAuthorisesRemoval() {
        val fs = SftpLikeFs().also(FileSystems::register)
        write(file, "older")
        val source = write(root.resolve("a.jpg"), "new")
        val first = transfer(fs.at(source), fs.at(photos))
        write(source, "new")
        val next = FakeJobContext(recovered = true, state = JSONObject(first.state.toString()))
        next.results.add(ItemResult("a.jpg", ItemOutcome.DONE, "SHA-256 verified"))
        next.state.getJSONObject("item0").put("phase", "published")
        runBlocking { TransferJob.run(spec(fs.at(source), fs.at(photos)), next) }
        assertEquals("new", Files.readString(source))
        assertEquals(ItemOutcome.DONE, next.results.last().outcome)
        assertTrue(next.results.last().message!!.contains(sourceKept))
    }

    /** An earlier version could delete both names and die before it recorded the removal. */
    @Test fun anInterruptedRemovalIsNotReportedAsMovedWhenTheCopyIsGoneToo() {
        val fs = SftpLikeFs().also(FileSystems::register)
        val source = write(root.resolve("a.jpg"), "new")
        Files.delete(file)
        val spec = spec(fs.at(source), fs.at(photos))
        var seen = 0
        var cut = 1
        while (true) {
            val next = interrupt(spec, cut++) ?: break
            if (next.state.optJSONObject("item0")?.optString("phase") == "deleting") {
                seen++
                Files.delete(file)
                Files.delete(source)
                runBlocking { TransferJob.run(spec, next) }
                assertEquals(ItemOutcome.FAILED, next.results.last().outcome)
                assertEquals("Neither the source nor the copy of a.jpg can be found.", next.results.last().message)
            }
            photos.toFile().listFiles()!!.forEach { it.delete() }
            write(source, "new")
        }
        assertEquals(1, seen)
    }

    /** Stops a move after it deleted the source and before it recorded that, lets [change] act on the copy, and resumes. */
    private fun resumedAfterRemoval(fs: FileSystem, at: (Path) -> Location, change: () -> Unit): ItemResult {
        FileSystems.register(fs)
        val source = write(root.resolve("a.jpg"), "new")
        Files.delete(file)
        val spec = spec(at(source), at(photos))
        var cut = 1
        while (true) {
            val next = checkNotNull(interrupt(spec, cut++)) { "never stopped while deleting" }
            if (next.state.optJSONObject("item0")?.optString("phase") == "deleting") {
                Files.deleteIfExists(source)
                change()
                runBlocking { TransferJob.run(spec, next) }
                return next.results.last()
            }
            Files.deleteIfExists(file)
            write(source, "new")
        }
    }

    private val otherCopy = "The source is gone, but a.jpg is not the complete copy that this job made. Check it."

    @Test fun anInterruptedRemovalIsNotReportedAsMovedWhenTheCopyIsNotTheJobsOwn() {
        val changes = mapOf<String, () -> Unit>(
            "cut off" to { Files.write(file, ByteArray(0)) },
            "same size" to { write(file, "bad") },
            "another file" to { Files.delete(file); write(file, "someone else's") },
            "a folder" to { Files.delete(file); Files.createDirectory(file) },
            "a link" to { Files.delete(file); Files.createSymbolicLink(file, root.resolve("elsewhere")) },
        )
        for ((name, change) in changes) for (local in listOf(true, false)) {
            val sftp = SftpLikeFs()
            val result = if (local) resumedAfterRemoval(TransferTestFs(root), { it.loc() }, change)
                else resumedAfterRemoval(sftp, { sftp.at(it) }, change)
            assertEquals(name, otherCopy, result.message)
            assertEquals(name, ItemOutcome.FAILED, result.outcome)
            file.toFile().deleteRecursively()
            write(file, "older")
        }
    }

    @Test fun anInterruptedRemovalIsReportedAsMovedWhenTheCopyIsComplete() {
        val changes = mapOf<String, () -> Unit>(
            "untouched" to {},
            "other times" to { Files.setLastModifiedTime(file, FileTime.fromMillis(1_000)) },
            "restored from a backup" to { Files.delete(file); write(file, "new") },
        )
        for ((name, change) in changes) for (local in listOf(true, false)) {
            val sftp = SftpLikeFs()
            val result = if (local) resumedAfterRemoval(TransferTestFs(root), { it.loc() }, change)
                else resumedAfterRemoval(sftp, { sftp.at(it) }, change)
            assertEquals("$name ${result.message}", ItemOutcome.DONE, result.outcome)
            assertEquals("new", Files.readString(file))
        }
    }

    /** Behaves as versions that did not look at the source while the original was away. */
    private class Unchecked : SftpLikeFs() {
        var dieAfterBackup = false
        override fun replaceRecoverably(
            staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
            verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
            beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
        ): Location {
            if (dieAfterBackup) {
                rename(expected.location, backupName)
                throw CancellationException()
            }
            return super.replaceRecoverably(staged, expected, backupName, expectedStage, null, verifyPublished, beforeRollback, onCommitted)
        }
    }

    @Test fun aReceiptFromAnEarlierVersionNeverAuthorisesRemoval() {
        val fs = Unchecked().also(FileSystems::register)
        val spec = spec(fs.at(file), fs.at(alias.resolve("photos")))
        var published = 0
        var cut = 1
        while (true) {
            val next = interrupt(spec, cut++) ?: break
            val receipt = next.state.optJSONObject("item0")
            if (receipt?.optString("phase") == "published") {
                published++
                runBlocking { TransferJob.run(spec, next) }
                assertEquals("the only copy", Files.readString(file))
                assertEquals(ItemOutcome.DONE, next.results.last().outcome)
                assertTrue(next.results.last().message!!.contains(sourceKept))
            }
            photos.toFile().listFiles()!!.forEach { it.delete() }
            write(file, "the only copy")
        }
        assertTrue(published > 0)
        assertEquals("the only copy", Files.readString(file))
    }

    @Test fun deathWhileTheOriginalIsAwayRestoresItOnResume() {
        val fs = Unchecked().also(FileSystems::register)
        fs.dieAfterBackup = true
        val spec = spec(fs.at(file), fs.at(alias.resolve("photos")))
        val job = answer(ConflictChoice.REPLACE)
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, job) } }
        assertFalse(Files.exists(file))
        val next = FakeJobContext(recovered = true, state = JSONObject(job.state.toString()))
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("the only copy", Files.readString(file))
        assertEquals(ItemOutcome.FAILED, next.results.single().outcome)
    }
}
