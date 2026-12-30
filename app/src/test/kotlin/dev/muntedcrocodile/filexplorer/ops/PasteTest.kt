// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.ArchiveAccess
import dev.muntedcrocodile.filexplorer.archive.ArchiveFileSystem
import dev.muntedcrocodile.filexplorer.archive.ArchivePasswords
import dev.muntedcrocodile.filexplorer.archive.ArchiveStaging
import dev.muntedcrocodile.filexplorer.archive.FakeProviderFileSystem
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
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobRecord
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.workspace.TransferDefaults
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Copy, Cut and Paste with the real job queue. No wrong file may be copied and no original lost. */
class PasteTest {
    private val root = TestEnv.init()
    private val home = Files.createDirectory(root.resolve("home"))
    private val out = Files.createDirectory(root.resolve("out"))
    private val owners = ArrayList<ThreadPoolExecutor>()
    /** Runs after the queue has taken the job and before the job looks at anything. */
    private var beforePlan: suspend () -> Unit = {}
    /** Run once each, after the plan is saved and after the first copy is recorded. */
    private var afterPlan: () -> Unit = {}
    private var afterCopy: () -> Unit = {}
    /** Runs once, after the job has saved that it removes the source, and before it does. */
    private var beforeRemoval: () -> Unit = {}
    private var promote = true
    @Volatile private var queues = 0
    private var failSave = false
    private var choice: ConflictChoice? = null

    init {
        FileSystems.register(TransferTestFs(root))
        NotedItems.drop()
        NotedItems.matches = { true }
    }

    private val queue = queue()

    @After fun stop() {
        NotedItems.drop()
        NotedItems.matches = { Remote.store.matches(it) }
        Operations.submit = { kind, title, spec, id -> dev.muntedcrocodile.filexplorer.jobs.JobManager.submit(kind, title, spec, id) }
        owners.forEach { it.shutdown() }
        owners.forEach { assertTrue(it.awaitTermination(30, TimeUnit.SECONDS)) }
        ArchivePasswords.clearAll()
        root.toFile().deleteRecursively()
    }

    /** With [starts], jobs may start from now on, but only in this queue. */
    private fun queue(starts: Boolean = promote): JobQueue {
        val owner = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
        owners.add(owner)
        val kind = object : JobKind by TransferJob {
            override suspend fun run(spec: JSONObject, ctx: JobContext) {
                beforePlan()
                TransferJob.run(spec, object : JobContext by ctx {
                    override fun saveState() {
                        ctx.saveState()
                        if (ctx.state.has("plan")) afterPlan.also { afterPlan = {} }()
                    }
                    override fun saveState(vararg paths: List<String>) {
                        ctx.saveState(*paths)
                        if (paths.any { ctx.state.optJSONObject(it.first())?.optString("phase") == "deleting" })
                            beforeRemoval.also { beforeRemoval = {} }()
                    }
                    override fun commit(result: ItemResult, vararg paths: List<String>) {
                        ctx.commit(result, *paths)
                        if (result.outcome == ItemOutcome.DONE) afterCopy.also { afterCopy = {} }()
                    }
                    override suspend fun resolveConflict(existing: Entry, incomingName: String, incoming: Entry?): ConflictDecision {
                        val answer = choice ?: return ctx.resolveConflict(existing, incomingName, incoming)
                        if (answer == ConflictChoice.CANCEL) throw kotlinx.coroutines.CancellationException("Cancelled at conflict")
                        return ConflictDecision(answer)
                    }
                })
            }
        }
        val journal = object : JobJournal(root.resolve("jobs").toFile()) {
            override fun write(record: JobRecord) = if (failSave) throw IOException("full") else super.write(record)
        }
        val number = ++queues
        promote = starts
        val foreground = object : JobForeground {
            // An earlier queue stands for a process that has ended.
            override fun start(session: ForegroundSession) { if (promote && number == queues) session.promoted() }
            override fun stop(session: ForegroundSession) = Unit
        }
        return JobQueue({ journal }, mapOf(kind.kind to kind), foreground, { error("No Android context") }, owner) { true }.also {
            it.start()
            Operations.submit = it::submit
        }
    }

    private fun test(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking { withTimeout(60_000, block) }

    private suspend fun ended(id: String, queue: JobQueue = this.queue): JobSnapshot {
        val job = queue.jobs.first { all -> all.any { it.id == id && it.status.finished } }.single { it.id == id }
        settled()
        return job
    }

    /** Lets the queue's thread finish what it does after the job is shown as ended. */
    private fun settled() = owners.forEach { it.submit {}.get(30, TimeUnit.SECONDS) }

    private fun write(path: Path, text: String): Path = Files.writeString(path, text)
    private fun names(dir: Path) = dir.toFile().list()!!.sorted()
    private suspend fun note(cut: Boolean, vararg paths: Path) = noteAt(cut, home.loc(), paths.map { it.loc() })
    /** Notes what the listing says, as the interface does. */
    private suspend fun noteAt(cut: Boolean, folder: Location, items: List<Location>): Noted {
        val listed = FileSystems.of(folder).list(folder).entries.associateBy { it.location }
        return NotedItems.note(cut, items.map(listed::getValue), folder, "tab")
    }
    private suspend fun paste(check: PasteCheck, dest: Location) = NotedItems.paste(check, dest).jobId
    private suspend fun pasteAll(dest: Location = out.loc()) = paste(NotedItems.check(NotedItems.noted.value!!), dest)
    private suspend fun refusal(block: suspend () -> Unit): String {
        try { block() } catch (e: FsException) { return e.userMessage }
        throw AssertionError("Not refused")
    }

    // --- every kind of storage ---

    /** Documents addressed by path. Like most providers, this one reports no identity. */
    private inner class Documents : FileSystem by JavaIoFileSystem {
        private val tree = "content://test/tree/${root.fileName}"
        fun at(path: Path) = Location.Document(tree, path.toString())
        private fun local(l: Location) = Location.Local((l as Location.Document).documentId)
        private fun Entry.document() = copy(location = at(Path.of((location as Location.Local).path)), device = null, inode = null, mode = null,
            synthetic = setOf("deletable"))
        override fun handles(location: Location) = location is Location.Document && location.treeUri == tree
        override fun stat(location: Location) = JavaIoFileSystem.stat(local(location)).document()
        override fun list(dir: Location) = JavaIoFileSystem.list(local(dir)).let { l -> l.copy(entries = l.entries.map { it.document() }) }
        override fun parent(location: Location): Location? =
            Path.of((location as Location.Document).documentId).takeIf { it != root }?.let { at(it.parent) }
        override fun child(dir: Location, name: String) = at(Path.of((dir as Location.Document).documentId).resolve(name))
        override fun createFile(dir: Location, name: String) = child(dir, name).also { JavaIoFileSystem.createFile(local(dir), name) }
        override fun createDirectory(dir: Location, name: String) = child(dir, name).also { JavaIoFileSystem.createDirectory(local(dir), name) }
        override fun openOutput(location: Location) = JavaIoFileSystem.openOutput(local(location))
        override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit) = super<FileSystem>.writeWithReceipt(location, write)
        override fun openInput(location: Location, offset: Long) = JavaIoFileSystem.openInput(local(location), offset)
        override fun capabilities(location: Location) = Capabilities(write = true, publishNoReplace = true, publishByCopy = true)
        override fun deleteObserved(expected: Entry) = super<FileSystem>.deleteObserved(expected)
        override fun delete(location: Location) = JavaIoFileSystem.delete(local(location))
    }

    /** SMB reports a file index and exact times. */
    private class SmbLike : SftpLikeFs() {
        private fun Entry.smb(): Entry {
            val path = Path.of((location as Location.Remote).path)
            return copy(inode = Files.getAttribute(path, "unix:ino", LinkOption.NOFOLLOW_LINKS) as Long, smbWriteTime = modified)
        }
        override fun stat(location: Location) = super.stat(location).smb()
        override fun list(dir: Location) = super.list(dir).let { l -> l.copy(entries = l.entries.map { it.smb() }) }
    }

    private enum class Kind(val identity: Boolean) { PHONE(true), DOCUMENT(false), SFTP(false), SMB(true), WEBDAV(false) }

    private fun storage(kind: Kind): (Path) -> Location = when (kind) {
        Kind.PHONE -> { path -> path.loc() }
        Kind.DOCUMENT -> Documents().also(FileSystems::register)::at
        Kind.SFTP -> SftpLikeFs().also(FileSystems::register)::at
        Kind.SMB -> SmbLike().also(FileSystems::register)::at
        Kind.WEBDAV -> PathAddressedFs().also(FileSystems::register)::at
    }

    private enum class Change { EDITED, REPLACED, DELETED, LINK }

    private val old = "the noted file"
    private val new = "another file!!"

    private fun change(what: Change, path: Path, kind: Kind) {
        val before = Files.getLastModifiedTime(path)
        when (what) {
            Change.EDITED -> write(path, "$old, edited")
            Change.REPLACED -> {
                assertEquals(old.length, new.length)
                val other = write(root.resolve("other"), new)
                // Without an identity only the time can tell two files of one size apart.
                Files.setLastModifiedTime(other, if (kind.identity) before else FileTime.fromMillis(before.toMillis() + 5000))
                Files.move(other, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            Change.DELETED -> Files.delete(path)
            Change.LINK -> {
                Files.delete(path)
                Files.createSymbolicLink(path, write(root.resolve("secret"), "must not be copied"))
            }
        }
    }

    private fun everyCase(block: suspend (kind: Kind, what: Change, cut: Boolean, where: String) -> Unit) {
        for (kind in Kind.entries) for (what in Change.entries) for (cut in listOf(false, true)) test {
            for (dir in listOf(home, out)) dir.toFile().listFiles()!!.forEach { it.deleteRecursively() }
            Files.deleteIfExists(root.resolve("secret"))
            beforePlan = {}
            block(kind, what, cut, "$kind, $what, ${if (cut) "cut" else "copied"}")
            NotedItems.drop()
        }
    }

    @Test fun aChangeBetweenCopyAndPasteIsFound() = everyCase { kind, what, cut, where ->
        val at = storage(kind)
        val a = write(home.resolve("a.txt"), old)
        val b = write(home.resolve("b.txt"), "unchanged")
        noteAt(cut, at(home), listOf(at(a), at(b)))
        change(what, a, kind)
        val check = NotedItems.check(NotedItems.noted.value!!)
        assertTrue(where, check.asks)
        assertEquals(where, listOf("b.txt"), check.unchanged.map { it.name })
        assertEquals(where, if (what == Change.DELETED) emptyList() else listOf("a.txt"), check.changed.map { it.name })
        assertEquals(where, if (what == Change.DELETED) listOf("a.txt") else emptyList(), check.gone.map { it.name })
        assertEquals(where, 0, check.unreadable.size)
        assertEquals(where, emptyList<String>(), names(out))

        // The user agrees: the job takes the items as they are now.
        val job = ended(paste(check, out.loc()))
        assertEquals("$where: ${job.results}", "unchanged", Files.readString(out.resolve("b.txt")))
        val copy = out.resolve("a.txt")
        when (what) {
            Change.EDITED -> assertEquals(where, "$old, edited", Files.readString(copy))
            Change.REPLACED -> assertEquals(where, new, Files.readString(copy))
            Change.DELETED -> assertFalse(where, Files.exists(copy))
            Change.LINK -> {
                assertEquals("$where: ${job.results}", root.resolve("secret"), Files.readSymbolicLink(copy))
                assertEquals(where, "must not be copied", Files.readString(root.resolve("secret")))
            }
        }
        if (!cut) assertTrue(where, Files.exists(b))
        assertEquals(where, !cut, NotedItems.noted.value != null)
    }

    @Test fun aChangeBetweenPasteAndThePlanStopsTheJob() = everyCase { kind, what, cut, where ->
        val at = storage(kind)
        val a = write(home.resolve("a.txt"), old)
        val b = write(home.resolve("b.txt"), "unchanged")
        noteAt(cut, at(home), listOf(at(b), at(a)))
        beforePlan = { change(what, a, kind) }
        val job = ended(pasteAll())
        assertEquals(where, JobStatus.FAILED, job.status)
        if (what != Change.DELETED) assertEquals(where, "Item changed. Kept a.txt", job.error)
        assertEquals(where, emptyList<String>(), names(out))
        assertEquals(where, "unchanged", Files.readString(b))
        when (what) {
            Change.EDITED -> assertEquals(where, "$old, edited", Files.readString(a))
            Change.REPLACED -> assertEquals(where, new, Files.readString(a))
            Change.DELETED -> assertFalse(where, Files.exists(a))
            Change.LINK -> assertTrue(where, Files.isSymbolicLink(a))
        }
        // Nothing was changed, so the items are waiting again, also after Cut.
        assertEquals(where, listOf("b.txt", "a.txt"), NotedItems.noted.value?.items?.map { it.name })
        assertTrue(where, NotedItems.check(NotedItems.noted.value!!).asks)
    }

    /** Android's own storage: documents without an identity, and the same files as local paths with one. */
    private fun androidStorage(looked: (Path) -> Unit = {}): (Path) -> Location {
        val top = "/storage/emulated/0"
        val tree = "content://com.android.externalstorage.documents/tree/primary%3A"
        val documents = Documents()
        fun outside(l: Location) = documents.at(root.resolve((l as Location.Document).documentId.removePrefix("primary:")))
        fun at(path: Path) = Location.Document(tree, "primary:" + root.relativize(path))
        fun Entry.inside() = copy(location = at(Path.of((location as Location.Document).documentId)))
        FileSystems.register(object : FileSystem by documents {
            override fun handles(location: Location) = location is Location.Document && location.treeUri == tree
            override fun stat(location: Location) = documents.stat(outside(location)).inside()
            override fun list(dir: Location) = documents.list(outside(dir)).let { l -> l.copy(entries = l.entries.map { it.inside() }) }
            override fun parent(location: Location): Location? = null
            override fun openInput(location: Location, offset: Long) = documents.openInput(outside(location), offset)
            override fun delete(location: Location) = documents.delete(outside(location))
            override fun deleteObserved(expected: Entry) = super<FileSystem>.deleteObserved(expected)
        })
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location is Location.Local && location.path.startsWith("$top/")
            override fun stat(location: Location): Entry {
                val path = root.resolve((location as Location.Local).path.removePrefix("$top/"))
                return JavaIoFileSystem.stat(path.loc()).copy(location = location).also { looked(path) }
            }
        })
        return ::at
    }

    @Test fun aReplacedDocumentWithEqualFactsIsNeitherCopiedNorRemoved() = test {
        val at = androidStorage()
        for (inFolder in listOf(false, true)) for (cut in listOf(false, true)) for (moment in if (cut) listOf("planned", "copied", "removing") else listOf("planned")) {
            val where = "in a folder: $inFolder, cut: $cut, $moment"
            val copied = moment != "planned"
            for (dir in listOf(home, out)) dir.toFile().listFiles()!!.forEach { it.deleteRecursively() }
            val folder = Files.createDirectory(home.resolve("folder"))
            val a = write((if (inFolder) folder else home).resolve("a.txt"), old)
            noteAt(cut, at(home), listOf(at(if (inFolder) folder else a)))
            var inode: Any? = null
            val replace = {
                val facts = Files.getLastModifiedTime(a)
                // Equal contents after the copy, because the contents are compared as well.
                val other = write(root.resolve("other"), if (copied) old else new)
                Files.setLastModifiedTime(other, facts)
                Files.move(other, a, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                inode = Files.getAttribute(a, "unix:ino")
            }
            when (moment) {
                "planned" -> afterPlan = replace
                "copied" -> afterCopy = replace
                else -> beforeRemoval = replace
            }
            val job = ended(pasteAll())
            assertNotNull(where, inode)
            assertTrue("$where: ${job.results}", job.results.any { it.outcome == ItemOutcome.FAILED })
            assertEquals(where, if (copied) old else new, Files.readString(a))
            assertEquals(where, inode, Files.getAttribute(a, "unix:ino"))
            assertEquals(where, copied, Files.exists(out.resolve(if (inFolder) "folder/a.txt" else "a.txt")))
        }
        // Without a replacement the move is complete.
        for (dir in listOf(home, out)) dir.toFile().listFiles()!!.forEach { it.deleteRecursively() }
        val a = write(home.resolve("a.txt"), old)
        noteAt(true, at(home), listOf(at(a)))
        val job = ended(pasteAll())
        assertEquals("${job.results}", JobStatus.COMPLETED, job.status)
        assertFalse(Files.exists(a))
        assertEquals(old, Files.readString(out.resolve("a.txt")))
    }

    @Test fun aDocumentReplacedDuringTheCheckIsNotAccepted() = test {
        for (cut in listOf(false, true)) for (look in 1..3) {
            for (dir in listOf(home, out)) dir.toFile().listFiles()!!.forEach { it.deleteRecursively() }
            val a = write(home.resolve("a.txt"), old)
            var looks = Int.MIN_VALUE
            val at = androidStorage { path ->
                if (path == a && ++looks == look) {
                    val other = write(root.resolve("other"), new)
                    Files.setLastModifiedTime(other, Files.getLastModifiedTime(a))
                    Files.move(other, a, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
            }
            noteAt(cut, at(home), listOf(at(a)))
            looks = 0
            val check = NotedItems.check(NotedItems.noted.value!!)
            val where = "cut: $cut, look $look, changed: ${check.changed.map { it.name }}"
            if (look > looks) write(a, old) // fewer looks than that
            if (!check.asks && Files.readString(a) == new) {
                val failure = runCatching { ended(paste(check, out.loc())) }
                assertTrue("$where: $failure", failure.isFailure || failure.getOrThrow().status == JobStatus.FAILED)
                assertEquals(where, new, Files.readString(a))
                assertEquals(where, emptyList<String>(), names(out))
            }
            NotedItems.drop()
        }
    }

    // --- folders ---

    /** The folder is replaced while the job waits in the queue. */
    @Test fun aReplacedDestinationFolderIsNotUsed() {
        for (kind in listOf(Kind.PHONE, Kind.SMB)) for (cut in listOf(false, true)) for (known in listOf(true, false)) test {
            val where = "$kind, cut: $cut, folder saved: $known"
            for (dir in listOf(home, out)) dir.toFile().listFiles()!!.forEach { it.deleteRecursively() }
            val at = storage(kind)
            val a = write(home.resolve("a.txt"), old)
            val chosen = Files.createDirectory(out.resolve("chosen"))
            note(cut, a)
            Operations.submit = { type, title, spec, id ->
                if (!known) assertNotNull(where, spec.remove("acceptedFolder")) // as saved by an earlier version
                queue.submit(type, title, spec, id)
            }
            beforePlan = {
                Files.move(chosen, out.resolve("aside"))
                Files.createDirectory(chosen)
            }
            val id = pasteAll(at(chosen))
            if (known) {
                val paused = queue.jobs.first { all -> all.any { it.id == id && it.status == JobStatus.PAUSED } }.single { it.id == id }
                assertEquals(where, "The folder chosen is not the one this job used before. Nothing more was changed. " +
                    "Cancel this job and start it again.", paused.current)
                queue.cancel(id)
            }
            val job = ended(id)
            if (known) {
                assertEquals(where, emptyList<String>(), names(chosen))
                assertEquals(where, old, Files.readString(a))
                assertEquals(where, listOf("a.txt"), NotedItems.noted.value?.items?.map { it.name })
            } else {
                assertEquals("$where: ${job.error} ${job.results}", JobStatus.COMPLETED, job.status)
                assertEquals(where, old, Files.readString(chosen.resolve("a.txt")))
            }
            NotedItems.drop()
        }
    }

    @Test fun onlyACutFolderIsAskedAboutWhenItsContentsChange() = everyKind { kind, at ->
        for (cut in listOf(false, true)) {
            val folder = Files.createDirectory(home.resolve("folder-$cut"))
            write(folder.resolve("one"), "1")
            Files.setLastModifiedTime(folder, FileTime.fromMillis(1_500_000_000_000))
            noteAt(cut, at(home), listOf(at(folder)))
            write(folder.resolve("two"), "2")
            val check = NotedItems.check(NotedItems.noted.value!!)
            assertEquals("$kind, $cut", cut, check.asks)
            assertEquals("$kind, $cut", if (cut) 1 else 0, check.changed.size)
        }
    }

    @Test fun newContentsAfterPasteStopOnlyAMove() = everyKind { kind, at ->
        for (cut in listOf(false, true)) {
            val folder = Files.createDirectory(home.resolve("folder-$cut"))
            write(folder.resolve("one"), "1")
            Files.setLastModifiedTime(folder, FileTime.fromMillis(1_500_000_000_000))
            noteAt(cut, at(home), listOf(at(folder)))
            beforePlan = { write(folder.resolve("two"), "2") }
            val job = ended(pasteAll())
            assertEquals("$kind: ${job.error} ${job.results}", if (cut) JobStatus.FAILED else JobStatus.COMPLETED, job.status)
            assertEquals("$kind, $cut", !cut, Files.exists(out.resolve("folder-$cut/two")))
            assertEquals("$kind, $cut", listOf("one", "two"), names(folder))
            beforePlan = {}
        }
    }

    private fun everyKind(block: suspend (Kind, (Path) -> Location) -> Unit) {
        for (kind in Kind.entries) test {
            for (dir in listOf(home, out)) dir.toFile().listFiles()!!.forEach { it.deleteRecursively() }
            block(kind, storage(kind))
            NotedItems.drop()
        }
    }

    // --- the same folder, and a folder into itself ---

    @Test fun aCopyIntoTheSameFolderGetsANewName() = everyKind { kind, at ->
        val a = write(home.resolve("a.txt"), old)
        val folder = Files.createDirectory(home.resolve("folder"))
        write(folder.resolve("one"), "1")
        noteAt(false, at(home), listOf(at(a), at(folder)))
        for (n in 1..2) {
            val job = ended(if (kind == Kind.DOCUMENT) pasteDocuments(at(home)) else pasteAll(at(home)))
            assertEquals("$kind: ${job.error} ${job.results}", JobStatus.COMPLETED, job.status)
            assertNull(job.question)
            assertEquals("$kind", old, Files.readString(home.resolve("a ($n).txt")))
            assertEquals("$kind", "1", Files.readString(home.resolve("folder ($n)/one")))
        }
        assertEquals("$kind", old, Files.readString(a))
        assertEquals("$kind", listOf("one"), names(folder))
        assertEquals(2, NotedItems.noted.value!!.pastes)
    }

    /** The job's title needs Android for a document's address, so the spec gets this destination here. */
    private suspend fun pasteDocuments(dest: Location): String {
        val submit = Operations.submit
        Operations.submit = { kind, title, spec, id ->
            spec.getJSONObject("acceptedFolder").put("location", dest.toJson()).put("name", runBlocking { FileSystems.of(dest).stat(dest) }.name)
                .run { for (key in listOf("device", "inode", "mode")) remove(key) }
            submit(kind, title, spec.put("dest", dest.toJson()), id)
        }
        try {
            Operations.checkDestination(NotedItems.check(NotedItems.noted.value!!).accepted, dest, newNames = true)
            return pasteAll()
        } finally {
            Operations.submit = submit
        }
    }

    @Test fun cutItemsStayWhereTheyAreInTheirOwnFolder() = test {
        val a = write(home.resolve("a.txt"), old)
        val alias = Files.createSymbolicLink(root.resolve("alias"), home)
        val note = note(true, a)
        assertEquals("The cut items are already in this folder.", pasteProblem(note, home.loc()))
        assertEquals("The cut items are already in this folder.", refusal { pasteAll(home.loc()) })
        // A second address of the folder. Only storage can tell.
        Files.createDirectory(home.resolve("sub"))
        val again = alias.resolve("sub/..").toString()
        assertNull(pasteProblem(note, Location.Local(again)))
        assertEquals("Source and destination refer to the same item. Choose a different folder.", refusal { pasteAll(Location.Local(again)) })
        assertEquals(note.id, NotedItems.noted.value?.id)
        assertEquals(old, Files.readString(a))
        assertTrue(queue.jobs.value.isEmpty())
    }

    @Test fun aFolderNeverGoesIntoItself() = test {
        val folder = Files.createDirectories(home.resolve("folder/sub")).parent
        write(folder.resolve("one"), "1")
        val alias = Files.createSymbolicLink(root.resolve("alias"), home)
        for (cut in listOf(false, true)) {
            val note = note(cut, folder)
            for (inside in listOf(folder, folder.resolve("sub")))
                assertEquals("\"folder\" can't go into itself.", pasteProblem(note, inside.loc()))
            assertNull(pasteProblem(note, home.resolve("folder-2").loc()))
            val other = alias.resolve("folder/sub").loc()
            assertNull(pasteProblem(note, other))
            assertEquals("Cannot transfer a folder into itself", refusal { pasteAll(other) })
        }
        assertEquals(emptyList<String>(), names(folder.resolve("sub")))
        assertTrue(queue.jobs.value.isEmpty())
    }

    @Test fun aFolderNeverGoesIntoItselfThroughAnotherConnection() = test {
        Remote.init(ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null))
        val first = SftpLikeFs().also(FileSystems::register)
        val second = SftpLikeFs().also(FileSystems::register)
        for (fs in listOf(first, second)) Remote.store.save(Connection(fs.id, Protocol.SFTP, fs.id, "server", username = "user"))
        val sub = Files.createDirectories(home.resolve("folder/sub"))
        val a = write(home.resolve("a.txt"), old)
        noteAt(true, first.at(home), listOf(first.at(sub.parent)))
        assertEquals("Cannot transfer a folder into itself", refusal { pasteAll(second.at(sub)) })
        noteAt(true, first.at(home), listOf(first.at(a)))
        assertEquals("Source and destination refer to the same item. Choose a different folder.", refusal { pasteAll(second.at(home)) })
        // A copy goes beside the original.
        noteAt(false, first.at(home), listOf(first.at(a)))
        assertEquals(JobStatus.COMPLETED, ended(pasteAll(second.at(home))).status)
        assertEquals(listOf("a (1).txt", "a.txt", "folder"), names(home))
    }

    // --- why Paste can't be used ---

    @Test fun thePlaceSaysWhyPasteCannotBeUsed() = test {
        val a = write(home.resolve("a.txt"), old)
        assertEquals("Nothing is waiting to be pasted. Use Copy or Cut first.", pasteProblem(null, out.loc()))
        val note = note(false, a)
        assertNull(pasteProblem(note, out.loc()))
        assertNull(pasteProblem(note, home.loc()))
        assertEquals("This folder is read-only.", pasteProblem(note, out.loc(), Capabilities(write = false)))
        assertEquals("The inside of an archive can't be changed.", pasteProblem(note, Location.Archive(a.loc(), "")))
        val server = Location.Remote("gone", "/", fingerprint = "old")
        assertEquals("The connection was changed or deleted.", pasteProblem(note, server) { false })
        val items = listOf(Entry(server.copy(path = "/a.txt"), "a.txt", EntryType.FILE))
        val remote = note.copy(items = items, folder = server)
        assertEquals("The connection of the noted items was changed or deleted.", pasteProblem(remote, out.loc()) { false })
        assertNull(pasteProblem(remote, out.loc()) { true })
        // Android's own storage has paths in its document IDs.
        val tree = "content://com.android.externalstorage.documents/tree/primary%3A"
        val folder = Location.Document(tree, "primary:Pictures")
        val pictures = note.copy(items = listOf(Entry(folder, "Pictures", EntryType.DIRECTORY)))
        assertEquals("\"Pictures\" can't go into itself.", pasteProblem(pictures, Location.Document(tree, "primary:Pictures/2026")))
        assertNull(pasteProblem(pictures, Location.Document(tree, "primary:Pictures 2")))
    }

    // --- a cut is used once ---

    @Test fun aCutIsUsedUpOnceAlsoWhenPasteIsTappedTwice() = test {
        val a = write(home.resolve("a.txt"), old)
        val other = Files.createDirectory(root.resolve("other-pane"))
        note(true, a)
        val saving = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        var submitted = 0
        Operations.submit = { kind, title, spec, id ->
            submitted++
            saving.complete(Unit)
            // Pasting can't be cancelled here, so a second paste that gets this far must not wait for ever.
            withTimeoutOrNull(5000) { go.await() }
            queue.submit(kind, title, spec, id)
        }
        val check = NotedItems.check(NotedItems.noted.value!!)
        val first = async { paste(check, out.loc()) }
        saving.await()
        // Still noted, because the queue has not taken the job yet.
        assertNotNull(NotedItems.noted.value)
        assertEquals("These items are already being pasted.", refusal { NotedItems.paste(check, other.loc()) })
        go.complete(Unit)
        val job = ended(first.await())
        assertEquals("${job.results}", JobStatus.COMPLETED, job.status)
        assertNull(NotedItems.noted.value)
        assertEquals("These items are no longer waiting to be pasted.", refusal { NotedItems.paste(check, other.loc()) })
        assertEquals(1, submitted)
        assertEquals(emptyList<String>(), names(other))
        assertEquals(old, Files.readString(out.resolve("a.txt")))
        assertFalse(Files.exists(a))
    }

    /** The provider of the first destination never answers, and the user drops the items. */
    @Test fun aSilentDestinationDoesNotHoldUpTheNextCut() = test {
        val silent = Files.createDirectory(root.resolve("silent"))
        val asked = CompletableDeferred<Unit>()
        val answer = java.util.concurrent.CountDownLatch(1)
        FileSystems.register(object : TransferTestFs(root) {
            override fun stat(location: Location): Entry {
                if (location == silent.loc()) {
                    asked.complete(Unit)
                    answer.await(30, TimeUnit.SECONDS)
                }
                return super.stat(location)
            }
        })
        val a = write(home.resolve("a.txt"), old)
        val b = write(home.resolve("b.txt"), old)
        note(true, a)
        val first = async(kotlinx.coroutines.Dispatchers.Default) { runCatching { pasteAll(silent.loc()) } }
        try {
            asked.await()
            NotedItems.drop()
            note(true, b)
            assertEquals(JobStatus.COMPLETED, ended(pasteAll()).status)
            assertEquals(listOf("b.txt"), names(out))
        } finally {
            answer.countDown()
        }
        assertEquals("These items are no longer waiting to be pasted.", first.await().exceptionOrNull()?.message)
        assertEquals(old, Files.readString(a))
        assertEquals(emptyList<String>(), names(silent))
    }

    @Test fun twoPastesAfterCopyAreTwoJobs() = test {
        val other = Files.createDirectory(root.resolve("other-pane"))
        note(false, write(home.resolve("a.txt"), old))
        val check = NotedItems.check(NotedItems.noted.value!!)
        val jobs = listOf(out, other).map { async { paste(check, it.loc()) } }.map { it.await() }
        for (id in jobs) assertEquals(JobStatus.COMPLETED, ended(id).status)
        for (dir in listOf(out, other)) assertEquals(old, Files.readString(dir.resolve("a.txt")))
        assertEquals(2, NotedItems.noted.value!!.pastes)
    }

    @Test fun aJobThatIsNotSavedLeavesTheCutNoted() = test {
        val a = write(home.resolve("a.txt"), old)
        val note = note(true, a)
        failSave = true
        assertTrue(runCatching { pasteAll() }.exceptionOrNull() is IOException)
        failSave = false
        assertEquals(note, NotedItems.noted.value)
        assertEquals(old, Files.readString(a))
        assertEquals(JobStatus.COMPLETED, ended(pasteAll()).status)
        assertNull(NotedItems.noted.value)
    }

    private fun conflict(answer: ConflictChoice, check: suspend (a: Path, job: JobSnapshot) -> Unit) = test {
        val a = write(home.resolve("a.txt"), old)
        write(out.resolve("a.txt"), "already here")
        note(true, a)
        choice = answer
        check(a, ended(pasteAll()))
    }

    @Test fun skipAfterCutKeepsBothFilesAndTheNote() = conflict(ConflictChoice.SKIP) { a, job ->
        assertEquals(JobStatus.COMPLETED, job.status)
        assertEquals(old, Files.readString(a))
        assertEquals("already here", Files.readString(out.resolve("a.txt")))
        assertEquals(listOf("a.txt"), NotedItems.noted.value?.items?.map { it.name })
    }

    @Test fun keepBothAfterCutMovesUnderANewName() = conflict(ConflictChoice.KEEP_BOTH) { a, job ->
        assertEquals("${job.results}", JobStatus.COMPLETED, job.status)
        assertFalse(Files.exists(a))
        assertEquals("already here", Files.readString(out.resolve("a.txt")))
        assertEquals(old, Files.readString(out.resolve("a (1).txt")))
        assertNull(NotedItems.noted.value)
    }

    @Test fun replaceAfterCutMovesOverTheOtherFile() = conflict(ConflictChoice.REPLACE) { a, job ->
        assertEquals("${job.results}", JobStatus.COMPLETED, job.status)
        assertFalse(Files.exists(a))
        assertEquals(listOf("a.txt"), names(out))
        assertEquals(old, Files.readString(out.resolve("a.txt")))
        assertNull(NotedItems.noted.value)
    }

    @Test fun cancelInTheQuestionBringsTheCutBack() = conflict(ConflictChoice.CANCEL) { a, job ->
        assertEquals(JobStatus.CANCELLED, job.status)
        assertEquals(old, Files.readString(a))
        assertEquals("already here", Files.readString(out.resolve("a.txt")))
        assertEquals(listOf("a.txt"), NotedItems.noted.value?.items?.map { it.name })
        // The items can be pasted somewhere else.
        val other = Files.createDirectory(root.resolve("elsewhere"))
        assertEquals(JobStatus.COMPLETED, ended(pasteAll(other.loc())).status)
        assertEquals(old, Files.readString(other.resolve("a.txt")))
    }

    @Test fun somethingNewerIsNeverReplacedByAFailedCut() = test {
        val a = write(home.resolve("a.txt"), old)
        val b = write(home.resolve("b.txt"), "newer")
        for (dropped in listOf(false, true)) {
            note(true, a)
            beforePlan = {
                note(false, b)
                if (dropped) NotedItems.drop()
                throw FsException(FsError.IO, "stopped")
            }
            assertEquals(JobStatus.FAILED, ended(pasteAll()).status)
            assertEquals(if (dropped) null else listOf("b.txt"), NotedItems.noted.value?.items?.map { it.name })
        }
    }

    /** Reading the archive takes a while. Until then nobody knows whether something newer will be noted. */
    @Test fun aFailedCutWaitsForANewerCopyThatIsStillBeingNoted() {
        for (fails in listOf(false, true)) test {
            val a = write(home.resolve("a.txt"), old)
            val archive = zip(home.resolve("in.zip"), "a member").loc()
            val member = ArchiveFileSystem.list(Location.Archive(archive, "")).entries
            val reached = CompletableDeferred<Unit>()
            val go = java.util.concurrent.CountDownLatch(1)
            note(true, a)
            FileSystems.register(object : TransferTestFs(root) {
                override fun stat(location: Location): Entry {
                    if (location == archive) {
                        reached.complete(Unit)
                        assertTrue(go.await(30, TimeUnit.SECONDS))
                        if (fails) throw FsException(FsError.IO, "unreadable")
                    }
                    return super.stat(location)
                }
            })
            lateinit var newer: kotlinx.coroutines.Deferred<Result<Noted>>
            beforePlan = {
                newer = async(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { NotedItems.note(false, member, Location.Archive(archive, ""), "tab") }
                }
                reached.await()
                throw FsException(FsError.IO, "stopped")
            }
            try {
                assertEquals(JobStatus.FAILED, ended(pasteAll()).status)
                assertNull("$fails", NotedItems.noted.value)
            } finally {
                go.countDown()
            }
            assertEquals(fails, newer.await().isFailure)
            assertEquals("$fails", fails, NotedItems.noted.value!!.cut)
            assertEquals("$fails", a.loc() == NotedItems.noted.value!!.items.single().location, fails)
            NotedItems.drop()
            FileSystems.register(TransferTestFs(root))
        }
    }

    @Test fun aCutThatMovedSomethingDoesNotComeBack() = test {
        val a = write(home.resolve("a.txt"), old)
        val b = write(home.resolve("b.txt"), "second")
        write(out.resolve("b.txt"), "already here")
        note(true, a, b)
        choice = ConflictChoice.SKIP
        ended(pasteAll())
        assertFalse(Files.exists(a))
        assertTrue(Files.exists(b))
        assertNull(NotedItems.noted.value)
    }

    /** On the phone the unfinished copy is removed for certain. On a server it can still appear later. */
    @Test fun onlyAKnownOutcomeBringsTheCutBack() = test {
        val a = write(home.resolve("a.txt"), old)
        class Full : TransferTestFs(root) {
            override fun openOutput(location: Location): OutputStream = throw FsException(FsError.IO, "No space left")
        }
        val server = object : SftpLikeFs() {
            override fun openOutput(location: Location): OutputStream = throw FsException(FsError.DISCONNECTED, "Connection lost")
        }.also(FileSystems::register)
        note(true, a)
        val lost = ended(pasteAll(server.at(out)))
        assertEquals(JobStatus.COMPLETED_WITH_ISSUES, lost.status)
        assertTrue("${lost.results}", lost.results.single().message!!.startsWith("Remote write unresolved"))
        assertNull(NotedItems.noted.value)
        assertEquals(old, Files.readString(a))

        out.toFile().listFiles()!!.forEach { it.delete() }
        FileSystems.register(Full())
        note(true, a)
        val full = ended(pasteAll())
        assertEquals("${full.results}", JobStatus.COMPLETED_WITH_ISSUES, full.status)
        assertEquals(emptyList<String>(), names(out))
        assertEquals(listOf("a.txt"), NotedItems.noted.value?.items?.map { it.name })
        assertEquals(old, Files.readString(a))
    }

    @Test fun everyDoubtfulStepCountsAsAChange() {
        val stage = ".fx-stage-1"
        fun unchanged(phase: String, outcome: String?, status: JobStatus, message: String = "Kept") = changedNothing(
            JobSnapshot("id", "ops.transfer", "Move", status, results = listOf(ItemResult("a.txt", ItemOutcome.FAILED, message))),
            JSONObject().put("item0", JSONObject().put("phase", phase).put("stageName", stage))
                .put("outcomes", JSONObject().apply { if (outcome != null) put("0", outcome) }))
        for (phase in listOf("creating", "moving", "publishing", "restoring", "published", "deleting", "deleted", "retained", "new"))
            assertFalse(phase, unchanged(phase, "FAILED", JobStatus.COMPLETED_WITH_ISSUES))
        for (phase in listOf("writing", "copied", "verified")) {
            assertTrue(phase, unchanged(phase, "FAILED", JobStatus.COMPLETED_WITH_ISSUES))
            assertTrue(phase, unchanged(phase, null, JobStatus.CANCELLED))
            assertFalse(phase, unchanged(phase, null, JobStatus.FAILED))
            assertFalse(phase, unchanged(phase, "FAILED", JobStatus.COMPLETED_WITH_ISSUES, "Check $stage."))
        }
        assertTrue(unchanged("", "FAILED", JobStatus.COMPLETED_WITH_ISSUES))
    }

    @Test fun itemsDroppedDuringPasteAreNotPasted() = test {
        val a = write(home.resolve("a.txt"), old)
        note(true, a)
        FileSystems.register(object : TransferTestFs(root) {
            override fun capabilities(location: Location) = super.capabilities(location).also { NotedItems.drop() }
        })
        assertEquals("These items are no longer waiting to be pasted.", refusal { pasteAll() })
        assertEquals(old, Files.readString(a))
        assertTrue(queue.jobs.value.isEmpty())
    }

    // --- the end of the process ---

    @Test fun aProcessThatEndsBeforeTheJobIsSavedMovesNothing() = test {
        val a = write(home.resolve("a.txt"), old)
        note(true, a)
        val reached = CompletableDeferred<Unit>()
        val end = CompletableDeferred<String>()
        Operations.submit = { _, _, _, _ -> reached.complete(Unit); end.await() }
        val paste = launch { runCatching { pasteAll() } }
        try {
            reached.await()
            // The next start of the app has an empty note and finds no job.
            val next = queue()
            next.loaded.first { it }
            assertTrue(next.jobs.value.isEmpty())
            assertEquals(old, Files.readString(a))
            assertEquals(emptyList<String>(), names(out))
        } finally {
            end.completeExceptionally(IOException("ended")) // or a failed check would hang here
        }
        paste.join()
    }

    @Test fun aProcessThatEndsAfterTheJobIsSavedMovesOnce() = test {
        for (changed in listOf(false, true)) {
            val a = write(home.resolve("a.txt"), old)
            promote = false
            note(true, a)
            val id = pasteAll()
            assertNull(NotedItems.noted.value)
            assertTrue(Files.exists(a))
            NotedItems.drop() // the memory of the first process is gone
            if (changed) change(Change.REPLACED, a, Kind.PHONE)
            val job = ended(id, queue(starts = true))
            if (changed) {
                assertEquals("Item changed. Kept a.txt", job.error)
                assertEquals(new, Files.readString(a))
            } else {
                assertEquals("${job.results}", JobStatus.COMPLETED, job.status)
                assertFalse(Files.exists(a))
                assertEquals(old, Files.readString(out.resolve("a.txt")))
                Files.delete(out.resolve("a.txt"))
            }
            assertNull(NotedItems.noted.value)
        }
        assertEquals(emptyList<String>(), names(out))
    }

    // --- items that can't be read, and connections ---

    private inner class Trouble(private val error: FsError) : SftpLikeFs() {
        var asked = 0
        var broken = false
        override fun stat(location: Location): Entry {
            if (!broken) return super.stat(location)
            asked++
            throw FsException(error, "trouble")
        }
    }

    @Test fun anItemThatCannotBeReadIsNeverCalledGone() = test {
        val files = listOf("a.txt", "b.txt").map { write(home.resolve(it), old) }
        for (error in FsError.entries - setOf(FsError.NOT_FOUND, FsError.CANCELLED)) {
            val fs = Trouble(error).also(FileSystems::register)
            noteAt(true, fs.at(home), files.map(fs::at))
            fs.broken = true
            val check = NotedItems.check(NotedItems.noted.value!!)
            assertEquals("$error", files.map { it.fileName.toString() to "trouble" }, check.unreadable.map { it.entry.name to it.reason })
            assertEquals("$error", 0, check.gone.size + check.changed.size + check.unchanged.size)
            // A silent server isn't asked again for each item.
            assertEquals("$error", if (error == FsError.DISCONNECTED) 1 else 2, fs.asked)
            assertEquals("There is nothing left to paste.", refusal { NotedItems.paste(check, out.loc()) })
            assertNotNull(NotedItems.noted.value)
        }
    }

    @Test fun aCutTellsWhichItemsItLeftBehind() = test {
        val a = write(home.resolve("a.txt"), old)
        val b = write(home.resolve("b.txt"), "second")
        var silent = false
        val fs = object : SftpLikeFs() {
            override fun stat(location: Location) =
                if (silent && location.name == "b.txt") throw FsException(FsError.ACCESS_DENIED, "refused") else super.stat(location)
        }.also(FileSystems::register)
        noteAt(true, fs.at(home), listOf(fs.at(a), fs.at(b)))
        silent = true
        val pasted = NotedItems.paste(NotedItems.check(NotedItems.noted.value!!), out.loc())
        assertEquals(listOf("b.txt" to "refused"), pasted.leftOut.map { it.entry.name to it.reason })
        ended(pasted.jobId)
        assertNull(NotedItems.noted.value)
        assertEquals("second", Files.readString(b))
        assertFalse(Files.exists(a))
        // If nothing was changed, the item that could not be read is noted again with the others.
        silent = false
        write(a, old)
        noteAt(true, fs.at(home), listOf(fs.at(a), fs.at(b)))
        silent = true
        beforePlan = { throw FsException(FsError.IO, "stopped") }
        ended(pasteAll())
        assertEquals(listOf("a.txt", "b.txt"), NotedItems.noted.value?.items?.map { it.name })
    }

    @Test fun anUnmountedFolderSaysNothingAboutItsItems() = test {
        val card = Files.createDirectory(root.resolve("card"))
        val a = write(card.resolve("a.txt"), old)
        noteAt(true, card.loc(), listOf(a.loc()))
        Files.move(card, root.resolve("away"))
        val check = NotedItems.check(NotedItems.noted.value!!)
        assertEquals(1, check.unreadable.size)
        assertEquals(0, check.gone.size)
    }

    /** Some providers refuse a deleted document instead of saying that it is missing. */
    @Test fun aRefusedDocumentIsGoneOnlyWhenItsFolderNoLongerListsIt() = test {
        val a = write(home.resolve("a.txt"), old)
        val documents = Documents()
        var refuse = false
        FileSystems.register(object : FileSystem by documents {
            override fun stat(location: Location) = if (refuse) throw FsException(FsError.ACCESS_DENIED, "refused") else documents.stat(location)
        })
        noteAt(false, documents.at(home), listOf(documents.at(a)))
        refuse = true
        assertEquals(1, NotedItems.check(NotedItems.noted.value!!).unreadable.size)
        Files.delete(a)
        assertEquals(1, NotedItems.check(NotedItems.noted.value!!).gone.size)
    }

    @Test fun itemsOfAChangedConnectionAreNeverReadFromTheNewAddress() = test {
        val fs = Trouble(FsError.IO).also(FileSystems::register)
        val a = write(home.resolve("a.txt"), old)
        noteAt(true, fs.at(home), listOf(fs.at(a)))
        fs.broken = true
        NotedItems.matches = { false }
        val check = NotedItems.check(NotedItems.noted.value!!)
        assertEquals("The connection was changed or deleted.", check.unreadable.single().reason)
        assertEquals(0, fs.asked)
        // Nor does anything go there, even if the check was made before the change.
        note(true, a)
        val before = NotedItems.check(NotedItems.noted.value!!)
        assertEquals("The connection was changed or deleted.", refusal { NotedItems.paste(before, fs.at(out)) })
        assertEquals(old, Files.readString(a))
        assertEquals(emptyList<String>(), names(out))
    }

    // --- options ---

    @Test fun optionsChangeOnlyTheNotedItems() = test {
        val specs = ArrayList<JSONObject>()
        Operations.submit = { kind, title, spec, id -> specs.add(spec); queue.submit(kind, title, spec, id) }
        note(false, write(home.resolve("a.txt"), old))
        assertEquals(TransferDefaults(), NotedItems.noted.value!!.options)
        NotedItems.setOptions(NotedItems.noted.value!!.id, TransferDefaults(keepTimes = false, keepPermissions = false, verify = true))
        ended(pasteAll())
        val spec = specs.single()
        assertEquals(listOf(false, false, true), listOf("preserveTime", "preserveMode", "verify").map(spec::getBoolean))
        note(false, home.resolve("a.txt"))
        assertEquals(TransferDefaults(), NotedItems.noted.value!!.options)
    }

    // --- archives ---

    private var archiveTime = 1_700_000_000_000

    /** Every archive gets a time of its own. */
    private fun zip(file: Path, text: String, password: String? = null): Path {
        writeZip(file, text, password)
        archiveTime += 1000
        return Files.setLastModifiedTime(file, FileTime.fromMillis(archiveTime))
    }

    private fun writeZip(file: Path, text: String, password: String?) {
        if (password == null) java.util.zip.ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("a.txt").apply { setLastModifiedTime(FileTime.fromMillis(1_700_000_000_000)) })
            zip.write(text.toByteArray())
            zip.closeEntry()
        } else net.lingala.zip4j.io.outputstream.ZipOutputStream(Files.newOutputStream(file), password.toCharArray()).use { zip ->
            zip.putNextEntry(ZipParameters().apply {
                fileNameInZip = "a.txt"
                isEncryptFiles = true
                encryptionMethod = EncryptionMethod.AES
                lastModifiedFileTime = 1_700_000_000_000
            })
            zip.write(text.toByteArray())
            zip.closeEntry()
        }
    }

    private suspend fun noteMember(archive: Location, cut: Boolean = false): Noted {
        val top = Location.Archive(archive, "")
        val listed = ArchivePasswords.withTab("tab") { ArchiveFileSystem.list(top) }.entries
        return NotedItems.note(cut, listed, top, "tab")
    }

    private suspend fun until(what: String, ready: suspend () -> Boolean) {
        repeat(500) { if (ready()) return else delay(10) }
        throw AssertionError(what)
    }

    @Test fun aMemberIsPastedAfterItsTabIsClosed() = test {
        val archive = zip(home.resolve("in.zip"), old, "s3cret").loc()
        ArchivePasswords.set(archive, "s3cret".toCharArray(), "tab")
        val note = noteMember(archive)
        ArchivePasswords.closeTab("tab")
        repeat(2) { n ->
            val check = NotedItems.check(note)
            assertFalse(check.asks)
            val job = ended(paste(check, Files.createDirectory(out.resolve("$n")).loc()))
            assertEquals("${job.error} ${job.results}", JobStatus.COMPLETED, job.status)
            assertEquals(old, Files.readString(out.resolve("$n/a.txt")))
        }
        suspend fun password() = ArchivePasswords.withJob(note.id) { ArchivePasswords.get(archive) }
        assertNotNull(password())
        NotedItems.note(false, FileSystems.of(home.loc()).list(home.loc()).entries, home.loc(), "tab")
        until("The password is still kept") { password() == null }
    }

    /** Like SFTP: the archive has no identity, so each tab has a copy of its own. */
    private fun weak(file: Path): Location.Remote {
        val remote = Location.Remote(java.util.UUID.randomUUID().toString(), file.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location is Location.Remote && location.connectionId == remote.connectionId
            override fun stat(location: Location) = FakeProviderFileSystem.stat(location).copy(inode = null, device = null)
            override fun parent(location: Location) = remote.copy(path = Path.of((location as Location.Remote).path).parent.toString())
        })
        return remote
    }

    @Test fun theLocalCopyOfAnArchiveStaysWithTheNote() = test {
        val archive = weak(zip(home.resolve("in.zip"), old))
        ArchivePasswords.withTab("tab") { ArchiveStaging.stage(ArchiveStaging.needed(archive)!!) }
        val note = noteMember(archive)
        ArchivePasswords.closeTab("tab")
        ArchiveStaging.clear()
        val check = NotedItems.check(note)
        assertFalse("${check.unreadable}", check.asks)
        assertEquals(JobStatus.COMPLETED, ended(paste(check, out.loc())).status)
        assertEquals(old, Files.readString(out.resolve("a.txt")))
        NotedItems.drop()
        until("The copy is still kept") {
            ArchiveStaging.clear()
            ArchiveStaging.usedBytes() == 0L
        }
    }

    @Test fun theCopyOfANoteEndsWithTheProcess() = test {
        val archive = weak(zip(home.resolve("in.zip"), old))
        ArchivePasswords.withTab("tab") { ArchiveStaging.stage(ArchiveStaging.needed(archive)!!) }
        noteMember(archive)
        ArchiveStaging.init(root.resolve("staging").toFile())
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun anotherArchiveWithTheSameMemberIsAChange() = test {
        val file = zip(home.resolve("in.zip"), old)
        val note = noteMember(file.loc())
        zip(file, new)
        val check = NotedItems.check(note)
        assertEquals(listOf("a.txt"), check.changed.map { it.name })
        // It changes once more while the user reads the question.
        zip(file, "a third file!!")
        assertEquals("in.zip changed. Choose Paste again.", refusal { NotedItems.paste(check, out.loc()) })
        assertEquals(note, NotedItems.noted.value)
        // And once more after Paste, before the plan.
        beforePlan = { zip(file, new) }
        val job = ended(pasteAll())
        assertEquals("in.zip changed after this job was started. Open the archive again and start a new job.", job.error)
        assertEquals(emptyList<String>(), names(out))
    }

    /** The archive is replaced between the looks at its two items. Both must be shown as changed. */
    @Test fun allItemsOfAnArchiveAreCheckedAgainstOneVersion() = test {
        fun twoMembers(file: Path, text: String) {
            java.util.zip.ZipOutputStream(Files.newOutputStream(file)).use { zip ->
                for (name in listOf("a.txt", "b.txt")) {
                    zip.putNextEntry(java.util.zip.ZipEntry(name).apply { time = 1_700_000_000_000 })
                    zip.write(text.toByteArray())
                }
            }
        }
        val file = home.resolve("in.zip")
        var looks = 0
        var replaceAt: (Int) -> Boolean = { false }
        FileSystems.register(object : TransferTestFs(root) {
            override fun stat(location: Location): Entry {
                if (location == file.loc() && replaceAt(++looks)) {
                    Files.delete(file)
                    twoMembers(file, "version $looks of the file")
                }
                return super.stat(location)
            }
        })
        var step = 0
        do {
            step++
            replaceAt = { false }
            twoMembers(file, old)
            val note = noteMember(file.loc())
            looks = 0
            replaceAt = { it == step }
            val found = NotedItems.check(note)
            assertTrue("step $step: ${found.unchanged.map { it.name }} are called unchanged, ${found.changed.map { it.name }} changed",
                found.changed.size in setOf(0, 2) && found.unreadable.isEmpty())
        } while (looks >= step)
        assertTrue("$step", step > 3)
        // It never stays the same for long enough.
        twoMembers(file, old)
        val note = noteMember(file.loc())
        replaceAt = { true }
        val refused = runCatching { NotedItems.check(note) }
        replaceAt = { false }
        val message = refused.exceptionOrNull()?.message
        if (refused.isSuccess) assertTrue(refused.getOrThrow().asks) else assertEquals("in.zip changed. Choose Paste again.", message)
        assertEquals(note, NotedItems.noted.value)
    }

    @Test fun aDeletedArchiveAndALostCopyAreNotTheSame() = test {
        val file = zip(home.resolve("in.zip"), old)
        val note = noteMember(file.loc())
        Files.delete(file)
        assertEquals(1, NotedItems.check(note).gone.size)

        val source = zip(home.resolve("remote.zip"), old)
        val archive = weak(source)
        ArchivePasswords.withTab("tab") { ArchiveStaging.stage(ArchiveStaging.needed(archive)!!) }
        val remote = noteMember(archive)
        zip(source, "$old, longer")
        val check = NotedItems.check(remote)
        assertEquals("The copy of remote.zip is gone, or the archive changed. Open the archive again.", check.unreadable.single().reason)
    }

    @Test fun membersCannotBeCut() = test {
        val archive = zip(home.resolve("in.zip"), old).loc()
        assertEquals("Items in an archive can't be cut. Use Copy.", refusal { noteMember(archive, cut = true) })
        assertNull(NotedItems.noted.value)
    }

    @Test fun aNewNoteAlwaysHasANewId() = test {
        val a = write(home.resolve("a.txt"), old)
        assertNotEquals(note(true, a).id, note(true, a).id)
        assertTrue(NotedItems.noted.value!!.id.startsWith(ArchiveAccess.NOTE))
    }
}
