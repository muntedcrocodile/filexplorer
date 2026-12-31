// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.archive.ArchiveFormat
import dev.muntedcrocodile.filexplorer.archive.CreateJob
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.DeleteJob
import dev.muntedcrocodile.filexplorer.ops.Operations
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.ProtocolSession
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import dev.muntedcrocodile.filexplorer.remote.RemoteCredentials
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import dev.muntedcrocodile.filexplorer.remote.RemoteStat
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.SmbSession
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey
import dev.muntedcrocodile.filexplorer.remote.WebDavCollections
import dev.muntedcrocodile.filexplorer.remote.sftpCapabilities
import dev.muntedcrocodile.filexplorer.thumbs.remote.SnapshotJobPressure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Stops real transfer jobs through [JobQueue], by Cancel or a full disk, on backends that stop at a chosen step. */
class JobCancelTest {
    @get:Rule val temp = TemporaryFolder()
    private val owners = mutableListOf<ExecutorService>()
    private val gates = mutableListOf<Gate>()
    private val pools = mutableListOf<SessionPool>()
    private val runs = AtomicInteger()
    private val exited = CountDownLatch(1)

    @After fun shutdown() {
        gates.forEach { it.open() }
        if (runs.get() > 0) assertTrue(exited.await(30, TimeUnit.SECONDS))
        owners.forEach { it.shutdown() }
        owners.forEach { assertTrue(it.awaitTermination(30, TimeUnit.SECONDS)) }
        pools.forEach { it.shutdown() }
    }

    /** A step that announces itself, then blocks until the test opens it. */
    private inner class Gate {
        private val reached = CountDownLatch(1)
        private val opened = CountDownLatch(1)
        init { gates.add(this) }
        val wasReached get() = reached.count == 0L
        fun hold(interrupted: () -> Boolean = { false }) {
            reached.countDown()
            while (!opened.await(5, TimeUnit.MILLISECONDS)) {
                if (interrupted()) throw FsException(FsError.DISCONNECTED, "Connection closed")
            }
        }
        fun awaitReached() = assertTrue("Step was not reached", reached.await(30, TimeUnit.SECONDS))
        fun open() = opened.countDown()
    }

    /**
     * Reports the first durable CANCELLED record, and keeps a copy of the directory as a crash image.
     * While [full], no record can be written. Setting an old record aside needs no space.
     */
    private inner class Journal(private val dir: File, private val crashed: File? = null) : JobJournal(dir) {
        val cancelled = CompletableDeferred<Unit>()
        @Volatile var full = false
        /** Setting the record aside is the last thing the queue does when a save fails. */
        val setAside = CompletableDeferred<Unit>()
        @Volatile var freedOnceSetAside = false
        @Volatile var wrote: (JSONObject) -> Unit = {}
        override fun retire(id: String) {
            super.retire(id)
            if (freedOnceSetAside) full = false
            setAside.complete(Unit)
        }
        override fun write(record: JobRecord) {
            if (full) throw IOException("No space left on device")
            super.write(record)
            wrote(record.state)
            val file = File(dir, "${record.snapshot.id}.json")
            if (!cancelled.isCompleted && JobRecord.decode(file).snapshot.status == JobStatus.CANCELLED) {
                crashed?.let { file.copyTo(File(it, file.name)) }
                cancelled.complete(Unit)
            }
        }
    }

    @Volatile private var promoted: ForegroundSession? = null
    private val foreground = object : JobForeground {
        override fun start(session: ForegroundSession) {
            promoted = session
            session.promoted()
        }
        override fun stop(session: ForegroundSession) {}
    }

    private fun queue(
        journal: JobJournal, kind: JobKind, abortMillis: Long = 5_000, unwindLimit: suspend () -> Unit = { delay(60_000) },
    ): JobQueue {
        // A worker's completion handler can post just after the test has shut its owner down.
        val owner = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
        owners.add(owner)
        return JobQueue({ journal }, mapOf(kind.kind to kind), foreground, { error("No Android context") }, owner,
            unwindLimit, abortMillis) { true }
            .also { it.start() }
    }

    private fun transfer(name: String = TransferJob.kind, body: suspend (JSONObject, JobContext) -> Unit = TransferJob::run) = object : JobKind {
        override val kind = name
        override suspend fun run(spec: JSONObject, ctx: JobContext) {
            runs.incrementAndGet()
            try { body(spec, ctx) } finally { exited.countDown() }
        }
    }

    private suspend fun JobQueue.submit(sources: List<Path>, dest: Location) = submit(TransferJob.kind, "Copy",
        JSONObject().put("sources", JSONArray().apply { sources.forEach { put(it.loc().toJson()) } })
            .put("dest", dest.toJson()).put("move", false))

    private suspend fun JobQueue.replaceWhenAsked(id: String) {
        jobs.first { list -> list.any { it.id == id && it.question != null } }.single { it.id == id }
            .question!!.answer.complete(ConflictDecision(ConflictChoice.REPLACE))
    }

    /** The worker's time is up, but it has not returned. */
    private suspend fun JobQueue.outOfTime(id: String) = jobs.first { list ->
        list.any { it.id == id && it.current == "Waiting for storage to answer. Other jobs can start." }
    }.single { it.id == id }

    private suspend fun JobQueue.cancelled(id: String) =
        jobs.first { list -> list.any { it.id == id && it.status == JobStatus.CANCELLED } }.single { it.id == id }

    /** The final record, checked against what a fresh queue loads from [dir] after an app restart. */
    private suspend fun JobQueue.settled(id: String, dir: File, kind: String = TransferJob.kind): JobSnapshot {
        val job = cancelled(id)
        val before = runs.get()
        val restarted = queue(JobJournal(dir), transfer(kind) { _, _ -> error("A cancelled job must not run") })
        restarted.loaded.first { it }
        val loaded = restarted.jobs.value.single { it.id == id }
        assertEquals(JobStatus.CANCELLED, loaded.status)
        assertEquals(job.results.toList(), loaded.results.toList())
        assertEquals(before, runs.get())
        return job
    }

    private suspend fun JobQueue.failed(id: String): JobSnapshot {
        assertTrue("The worker did not return", exited.await(30, TimeUnit.SECONDS))
        return jobs.first { list -> list.any { it.id == id && it.status == JobStatus.FAILED } }.single { it.id == id }
    }

    private fun JobSnapshot.assertNames(vararg names: String) {
        val failed = results.filter { it.outcome == ItemOutcome.FAILED }.joinToString { "${it.name}: ${it.message}" }
        assertTrue("No FAILED result in $results", failed.isNotEmpty())
        for (name in names) assertTrue("$name is not named in $failed", name in failed)
    }

    private fun Collection<String>.hidden(prefix: String) = filter { it.startsWith(prefix) }
    private fun Path.names() = toFile().list()!!.toSet()

    // ------------------------------------------------------------------ remote

    /** A server shared by every session, so a fresh session sees what an aborted one left. */
    private inner class Server {
        val id = "cancel-${UUID.randomUUID()}"
        val profile = Connection(id, Protocol.SFTP, "Example", "files.example")
        val files = java.util.concurrent.ConcurrentSkipListMap<String, Pair<ByteArray, Long>>()
        private val clock = AtomicLong(1_000)
        val aborted = AtomicInteger()
        val connections = AtomicInteger()
        @Volatile var looked: (() -> Boolean) -> Unit = {}
        @Volatile var renamed: (String, String, () -> Boolean) -> Unit = { _, _, _ -> }
        @Volatile var renaming: (String, String, () -> Boolean) -> Unit = { _, _, _ -> }
        @Volatile var reading: (() -> Boolean) -> Unit = {}
        @Volatile var opened: (String, () -> Boolean) -> Unit = { _, _ -> }
        @Volatile var wrote: (String, () -> Boolean) -> Unit = { _, _ -> }
        val dir = Location.Remote(id, "/dest", "Example", profile.fingerprint)
        fun put(name: String, text: String) { files["/dest/$name"] = text.toByteArray() to clock.incrementAndGet() }
        fun text(name: String) = files["/dest/$name"]?.first?.decodeToString()
        val names get() = files.keys.map { it.removePrefix("/dest/") }.toSet()
        fun lookUp(name: String) = FileSystems.of(dir).run { stat(child(dir, name)) }

        private inner class Session : ProtocolSession {
            @Volatile override var alive = true
            private fun <T> call(block: () -> T): T {
                if (!alive) throw FsException(FsError.DISCONNECTED, "Connection closed")
                return block()
            }
            override fun abort() { if (alive) aborted.incrementAndGet(); alive = false }
            override fun close() { alive = false }
            override fun capabilities() = sftpCapabilities(posixRename = true, hardlink = false)
            override fun list(path: String): List<RemoteStat> = call { files.keys.map { stat(it) } }
            override fun stat(path: String): RemoteStat = call {
                if (path == "/dest" || path == "/") RemoteStat(path, path.substringAfterLast('/'), EntryType.DIRECTORY)
                else {
                    looked { !alive }
                    files[path]?.let { (bytes, time) ->
                        RemoteStat(path, path.substringAfterLast('/'), EntryType.FILE, bytes.size.toLong(), time)
                    } ?: throw FsException(FsError.NOT_FOUND, path)
                }
            }
            override fun openInput(path: String, offset: Long): InputStream = call {
                opened(path) { !alive }
                object : java.io.ByteArrayInputStream(files.getValue(path).first) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        reading { !alive }
                        return super.read(b, off, len)
                    }
                }
            }
            override fun createFile(path: String): Unit = call { files[path] = byteArrayOf() to clock.incrementAndGet() }
            override fun openOutput(path: String, append: Boolean): OutputStream = call {
                object : ByteArrayOutputStream() {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        super.write(b, off, len)
                        files[path] = toByteArray() to clock.incrementAndGet()
                        wrote(path) { !alive }
                    }
                    override fun close() { call { } }
                }
            }
            override fun rename(from: String, to: String): Unit = call {
                renaming(from, to) { !alive }
                if (to in files) throw FsException(FsError.EXISTS, to)
                files[to] = files.remove(from) ?: throw FsException(FsError.NOT_FOUND, from)
                renamed(from, to) { !alive }
            }
            override fun delete(path: String): Unit = call { files.remove(path); Unit }
            override fun mkdir(path: String): Unit = error("Unexpected folder")
        }

        init {
            val credentials = object : RemoteCredentials {
                override fun password(c: Connection, retry: Boolean) = error("Unexpected prompt")
                override fun privateKey(c: Connection, retry: Boolean) = error("Unexpected prompt")
                override fun passphrase(c: Connection, retry: Boolean) = error("Unexpected prompt")
                override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = error("Rejected")
                override fun trustNewHostKey(c: Connection, key: TrustedHostKey) = error("Unexpected prompt")
            }
            val pool = SessionPool({ profile }, credentials, scheduleReaper = false, opener = { connections.incrementAndGet(); Session() }).also { pools.add(it) }
            FileSystems.register(object : FileSystem by RemoteFileSystem(pool) {
                override fun handles(location: Location) = location is Location.Remote && location.connectionId == id
            })
        }
    }

    private fun source(name: String = "a.txt", text: String = "new contents"): Path {
        val root = temp.newFolder().toPath()
        FileSystems.register(TransferTestFs(root))
        return Files.writeString(root.resolve(name), text)
    }

    /** Starts a replacing copy, cancels it at [gate] and lets the step finish. */
    private suspend fun cancelReplacement(q: JobQueue, journal: Journal, source: Path, dest: Location, gate: Gate): String {
        val id = q.submit(listOf(source), dest)
        q.replaceWhenAsked(id)
        gate.awaitReached()
        q.cancel(id)
        journal.cancelled.await()
        gate.open()
        return id
    }

    @Test fun cancellingAStalledDownloadLeavesNoResult() = cancelDownload { java.net.SocketException("Socket closed") }

    @Test fun cancellingAStalledSmbDownloadLeavesNoResult() = cancelDownload {
        SmbSession.smbError("/dest/file", java.net.SocketException("Socket closed"))
    }

    @Test fun aCancelledDownloadThatLeavesAFileNamesIt() = cancelDownload(
        dest = { root ->
            object : TransferTestFs(root) {
                override fun delete(location: Location) = throw FsException(FsError.IO, "Input/output error")
            }
        },
        check = { job, left ->
            val result = job.results.single()
            assertEquals(ItemOutcome.FAILED, result.outcome)
            assertEquals("Cancelled. Check ${left.single()}.", result.message)
        },
    ) { java.net.SocketException("Socket closed") }

    @Test fun aFailedDestinationKeepsItsReasonAfterCancel() = cancelDownload(
        dest = { root ->
            object : TransferTestFs(root) {
                override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? {
                    try { write(OutputStream.nullOutputStream()) } catch (_: IOException) {}
                    throw IOException("No space left on device")
                }
            }
        },
        check = { job, left ->
            assertEquals(emptyList<String>(), left)
            assertEquals("There is not enough free space for \"file\". Free up space and try again.", job.results.single().message)
        },
    ) { java.net.SocketException("Socket closed") }

    private fun cancelDownload(
        dest: (Path) -> TransferTestFs = ::TransferTestFs,
        check: (JobSnapshot, List<String>) -> Unit = { job, left ->
            assertEquals(JobStatus.CANCELLED, job.status)
            assertEquals(emptyList<ItemResult>(), job.results)
            assertEquals(emptyList<String>(), left)
        },
        failure: () -> Exception,
    ) = runBlocking {
        withTimeout(60_000) {
            val gate = Gate()
            val server = Server().apply {
                put("file", "contents")
                reading = { closed ->
                    try { gate.hold(closed) } catch (e: FsException) { throw failure() }
                }
            }
            val folder = temp.newFolder().toPath()
            FileSystems.register(dest(folder))
            val dir = temp.newFolder()
            val q = queue(Journal(dir), transfer())
            val id = q.submit(TransferJob.kind, "Copy", JSONObject()
                .put("sources", JSONArray().put(server.dir.copy(path = "/dest/file").toJson()))
                .put("dest", folder.loc().toJson()).put("move", false))
            gate.awaitReached()
            q.cancel(id)
            val job = q.settled(id, dir)
            assertEquals("contents", server.text("file"))
            check(job, folder.names().sorted())
        }
    }

    @Test fun anInterruptedUploadNamesTheStageAndExplainsTheConnectionLoss() = runBlocking {
        withTimeout(60_000) {
            val server = Server().apply { wrote = { _, _ -> throw java.net.SocketException("raw") } }
            val q = queue(Journal(temp.newFolder()), transfer())
            val file = source()
            val id = q.submit(listOf(file), server.dir)
            val job = q.jobs.first { list -> list.any { it.id == id && it.status.finished } }.single { it.id == id }
            val message = job.results.single().message!!
            assertTrue(message, "Source kept" in message && ".fx-stage-" in message)
            assertTrue(message, "The connection to the server was lost" in message)
            assertFalse(message, "raw" in message)
            assertEquals("new contents", Files.readString(file))
        }
    }

    @Test fun remoteCancelBetweenBackupAndInstallPutsTheOriginalBack() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            val gate = Gate()
            server.renamed = { _, to, closed -> if (".fx-backup-" in to) gate.hold(closed) }
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val q = queue(journal, transfer())
            val id = cancelReplacement(q, journal, source(), server.dir, gate)
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            val job = q.settled(id, dir)
            assertEquals("original", server.text("a.txt"))
            assertEquals(emptyList<String>(), server.names.hidden(".fx-backup-"))
            // The verified stage is job-owned but a publisher never unlinks it. It must be named.
            job.assertNames(server.names.hidden(".fx-stage-").single())
        }
    }

    @Test fun localCancelBetweenBackupAndInstallPutsTheOriginalBack() = runBlocking {
        withTimeout(120_000) {
            val source = source()
            val dest = temp.newFolder().toPath()
            Files.writeString(dest.resolve("a.txt"), "original")
            val gate = Gate()
            FileSystems.register(object : TransferTestFs(dest) {
                override fun rename(location: Location, newName: String) = super.rename(location, newName).also {
                    if (newName.startsWith(".fx-backup-")) gate.hold()
                }
            })
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val q = queue(journal, transfer())
            val id = cancelReplacement(q, journal, source, dest.loc(), gate)
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            val job = q.settled(id, dir)
            assertEquals("original", Files.readString(dest.resolve("a.txt")))
            assertEquals(emptyList<String>(), dest.names().hidden(".fx-backup-"))
            job.assertNames(dest.names().hidden(".fx-stage-").single())
        }
    }

    /** Case (b): installed, but the check that would release the backup was cancelled. */
    @Test fun cancelDuringReadBackKeepsAndNamesBothVersions() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            val gate = Gate()
            // The final name is read only after the stage was installed there.
            server.opened = { path, closed -> if (path == "/dest/a.txt") gate.hold(closed) }
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val q = queue(journal, transfer())
            val id = cancelReplacement(q, journal, source(), server.dir, gate)
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            val job = q.settled(id, dir)
            val backup = server.names.hidden(".fx-backup-").single()
            assertEquals("original", server.text(backup))
            assertEquals("new contents", server.text("a.txt"))
            job.assertNames("a.txt", backup)
        }
    }

    /** Cancelled after the last read-back block, when nothing is left that could stop the replacement. */
    @Test fun cancelDuringCommitCompletesTheReplacement() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            val gate = Gate()
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val q = queue(journal, transfer { spec, ctx -> TransferJob.runWithSync(spec, ctx) { _, _ -> gate.hold() } })
            val id = cancelReplacement(q, journal, source(), server.dir, gate)
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            val job = q.settled(id, dir)
            assertEquals("The backup and the stage are gone", setOf("a.txt"), server.names)
            assertEquals("new contents", server.text("a.txt"))
            assertEquals("Nothing is left behind", emptyList<ItemResult>(), job.results.toList())
        }
    }

    /** Every name in a missing folder is "not found", which says nothing about the files. */
    @Test fun cancelAfterTheDestinationFolderWasRenamedStillNamesTheBackup() = runBlocking {
        withTimeout(120_000) {
            val source = source()
            val parent = temp.newFolder().toPath()
            val dest = Files.createDirectory(parent.resolve("dest"))
            Files.writeString(dest.resolve("a.txt"), "original")
            val gate = Gate()
            FileSystems.register(object : TransferTestFs(parent) {
                override fun openInput(location: Location, offset: Long): InputStream = super.openInput(location, offset).also {
                    if (location.name == "a.txt" && dest.names().hidden(".fx-backup-").isNotEmpty()) gate.hold()
                }
            })
            val dir = temp.newFolder()
            val q = queue(Journal(dir), transfer())
            val id = q.submit(listOf(source), dest.loc())
            q.replaceWhenAsked(id)
            gate.awaitReached()
            val backup = dest.names().hidden(".fx-backup-").single()
            q.pause(id)
            q.jobs.first { list -> list.any { it.id == id && it.status == JobStatus.PAUSED } }
            Files.move(dest, parent.resolve("renamed"))
            gate.open() // the worker now waits at the next read-back block
            q.cancel(id)
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            q.settled(id, dir).assertNames("a.txt", backup)
        }
    }

    // ------------------------------------------------------------------ looking up sources while the original is away

    /**
     * Replaces a.txt in [dest], and cancels once [reached] is held. [verify] runs while the
     * original has only its backup name. The rollback must not wait for the 60-second bound.
     */
    private suspend fun cancelWhileVerifying(dest: Location, reached: Gate, cancelled: () -> Unit, verify: () -> Unit) {
        val journal = Journal(temp.newFolder())
        val q = queue(journal, transfer { _, _ ->
            val fs = FileSystems.of(dest)
            val stage = fs.createFile(dest, ".fx-stage-1")
            fs.openOutput(stage).use { it.write("new contents".toByteArray()) }
            fs.replaceRecoverably(stage, fs.stat(fs.child(dest, "a.txt")), ".fx-backup-1", verifyOriginal = { _, _ -> verify() })
        })
        val id = q.submit(emptyList(), dest)
        reached.awaitReached()
        q.cancel(id)
        journal.cancelled.await()
        cancelled()
        assertTrue("The rollback waited for the source server", exited.await(30, TimeUnit.SECONDS))
        q.cancelled(id)
    }

    @Test fun cancelEndsABlockedSourceLookupAndPutsTheOriginalBack() = runBlocking {
        withTimeout(120_000) {
            val source = Server().apply { put("a.txt", "new contents") }
            val server = Server().apply { put("a.txt", "original") }
            val stalled = Gate()
            val lookups = AtomicInteger()
            source.looked = { closed -> lookups.incrementAndGet(); stalled.hold(closed) }
            cancelWhileVerifying(server.dir, stalled, cancelled = {}) { source.lookUp("a.txt") }
            assertEquals("original", server.text("a.txt"))
            assertEquals(setOf("a.txt", ".fx-stage-1"), server.names)
            assertEquals("The lookup was repeated", 1, lookups.get())
            assertEquals(1, source.connections.get())
        }
    }

    /** Cancel lands between two lookups. The second must not start, because the server may have stalled. */
    private suspend fun cancelBetweenSourceLookups(dest: Location) {
        val source = Server().apply { put("a.txt", "new contents") }
        val between = Gate()
        val stalled = Gate()
        val lookups = AtomicInteger()
        source.looked = { closed -> if (lookups.incrementAndGet() > 1) stalled.hold(closed) }
        cancelWhileVerifying(dest, between, cancelled = between::open) {
            source.lookUp("a.txt")
            between.hold()
            source.lookUp("a.txt")
        }
        assertEquals("Looked up a source after Cancel", 1, lookups.get())
        assertEquals(1, source.connections.get())
    }

    @Test fun cancelBetweenSourceLookupsPutsTheRemoteOriginalBack() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            cancelBetweenSourceLookups(server.dir)
            assertEquals("original", server.text("a.txt"))
            assertEquals(setOf("a.txt", ".fx-stage-1"), server.names)
        }
    }

    @Test fun cancelBetweenSourceLookupsPutsTheLocalOriginalBack() = runBlocking {
        withTimeout(120_000) {
            val dest = temp.newFolder().toPath()
            Files.writeString(dest.resolve("a.txt"), "original")
            FileSystems.register(TransferTestFs(dest))
            cancelBetweenSourceLookups(dest.loc())
            assertEquals("original", Files.readString(dest.resolve("a.txt")))
            assertEquals(setOf("a.txt", ".fx-stage-1"), dest.names())
        }
    }

    /** The real job looks up its source while the original is away (ADR-0013), and that server stalls. */
    @Test fun cancelledMoveDoesNotWaitForAStalledSourceServer() = runBlocking {
        withTimeout(120_000) {
            // Moving between two servers compares their saved profiles. These two have none.
            Remote.init(ConnectionStore(temp.newFolder(), temp.newFolder(), null))
            val source = Server().apply { put("a.txt", "new contents") }
            val server = Server().apply { put("a.txt", "original") }
            val stalled = Gate()
            val lookups = AtomicInteger()
            source.looked = { closed ->
                lookups.incrementAndGet()
                if (server.names.hidden(".fx-backup-").isNotEmpty()) stalled.hold(closed)
            }
            val dir = temp.newFolder()
            val q = queue(Journal(dir), transfer())
            val id = q.submit(TransferJob.kind, "Move", JSONObject()
                .put("sources", JSONArray().put(source.dir.copy(path = "/dest/a.txt").toJson()))
                .put("dest", server.dir.toJson()).put("move", true))
            q.replaceWhenAsked(id)
            stalled.awaitReached()
            assertEquals("The original is away", null, server.text("a.txt"))
            val before = lookups.get()
            q.cancel(id)
            // The gate never opens. Only Cancel can end the lookup before the 60-second bound.
            assertTrue("The rollback waited for the source server", exited.await(30, TimeUnit.SECONDS))
            val job = q.settled(id, dir)
            val stage = server.names.hidden(".fx-stage-").single()
            assertEquals(setOf("a.txt", stage), server.names)
            assertEquals("original", server.text("a.txt"))
            assertEquals(setOf("a.txt"), source.names)
            assertEquals("new contents", source.text("a.txt"))
            assertEquals("Looked up the source again after Cancel", before, lookups.get())
            assertEquals(listOf(ItemResult("a.txt", ItemOutcome.FAILED,
                "Stopped before it finished. Check stage $stage in ${server.dir.display}. The original is back in place.")), job.results.toList())
        }
    }

    /** The restoring move never answers. The job isn't over then, and the next start of the app names the backup. */
    @Test fun rollbackThatNeverAnswersNamesTheBackupAfterARestart() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            val gate = Gate()
            val rollback = Gate()
            server.renamed = { _, to, closed -> if (".fx-backup-" in to) gate.hold(closed) }
            server.renaming = { from, _, _ -> if (".fx-backup-" in from) rollback.hold() }
            val dir = temp.newFolder()
            val journal = Journal(dir)
            // The time is up as soon as the restoring move is in flight, however slow this machine is.
            val q = queue(journal, transfer(), abortMillis = 200) { while (!rollback.wasReached) delay(5) }
            val id = cancelReplacement(q, journal, source(), server.dir, gate)
            val stuck = q.outOfTime(id)
            assertTrue(stuck.cancelling)
            // It neither runs for the user nor holds a connection that thumbnails must wait for.
            assertNull(jobNotices(listOf(stuck)).progress)
            assertFalse(SnapshotJobPressure(MutableStateFlow(listOf(stuck))).isPressured(server.dir.connectionId))
            val saved = temp.newFolder().also { dir.copyRecursively(it, overwrite = true) }
            val job = restarted(saved, status = JobStatus.CANCELLED)
            val backup = server.names.hidden(".fx-backup-").single()
            assertEquals("original", server.text(backup))
            val stage = server.names.hidden(".fx-stage-").single()
            job.assertNames("a.txt", backup, stage)
            assertEquals("Stopped before it finished. Check a.txt, stage $stage, backup $backup in ${server.dir.display}. " +
                "The old file may be the backup, the new one the stage. Both are hidden. To see them, turn on " +
                "Show hidden entries in Settings. If a.txt is missing, rename one of them to a.txt.", job.results.single().message)
            assertTrue(rollback.wasReached)
            assertEquals("The worker is still blocked", 1L, exited.count)
        }
    }

    @Test fun crashAfterTheDurableIntentEndsCancelledAndNamesTheBackup() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            val gate = Gate()
            server.renamed = { _, to, closed -> if (".fx-backup-" in to) gate.hold(closed) }
            val crashed = temp.newFolder()
            val journal = Journal(temp.newFolder(), crashed)
            val q = queue(journal, transfer())
            val id = q.submit(listOf(source()), server.dir)
            q.replaceWhenAsked(id)
            gate.awaitReached()
            val backup = server.names.hidden(".fx-backup-").single()
            q.cancel(id)
            journal.cancelled.await()
            val before = runs.get()
            repeat(2) { // the second load must neither lose nor repeat the names
                val restarted = queue(JobJournal(crashed), transfer { _, _ -> error("A cancelled job must not run") })
                restarted.loaded.first { it }
                val job = restarted.jobs.value.single()
                assertEquals(JobStatus.CANCELLED, job.status)
                job.assertNames("a.txt", backup)
                assertEquals(1, job.results.size)
            }
            assertEquals(before, runs.get())
            gate.open()
            q.cancelled(id)
            Unit
        }
    }

    /** A foreground timeout still closes every connection at once, and a later Cancel names what it left. */
    @Test fun interruptedReplacementStillPausesAndCancellingItNamesTheBackup() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            val gate = Gate()
            server.renamed = { _, to, closed -> if (".fx-backup-" in to) gate.hold(closed) }
            val dir = temp.newFolder()
            val q = queue(Journal(dir), transfer())
            val id = q.submit(listOf(source()), server.dir)
            q.replaceWhenAsked(id)
            gate.awaitReached()
            promoted!!.unavailable("Timeout")
            // The gate never opens. Only the closed connection can end this step.
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            val paused = q.jobs.first { list -> list.any { it.id == id && it.status == JobStatus.PAUSED } }.single { it.id == id }
            assertEquals("Timeout", paused.current)
            assertEquals(emptyList<ItemResult>(), paused.results.toList())
            val backup = server.names.hidden(".fx-backup-").single()
            q.cancel(id)
            q.settled(id, dir).assertNames("a.txt", backup)
        }
    }

    @Test fun interruptedArchivePublicationIsNamedFromItsSavedState() {
        val pending = JSONObject().put("name", "photos.zip").put("temp", ".fxpart-1").put("backup", ".fx-backup-1")
            .put("directory", Location.Local("/folder").toJson())
        val state = JSONObject().put("pending", pending)
        fun find(results: List<ItemResult> = emptyList(), lookup: Leftovers.Lookup = Leftovers.UNKNOWN) =
            Leftovers.find(JSONObject(), state, results, lookup)
        // Before publication only the partial file can exist.
        assertEquals("Stopped before it finished. Check stage .fxpart-1 in /folder. It may be unfinished and is hidden. " +
            "To see it, turn on Show hidden entries in Settings. photos.zip was not replaced.", find().single().message)
        assertEquals(emptyList<ItemResult>(), find(lookup = { _, _ -> false }))
        pending.put("sealed", JSONObject())
        val named = find().single()
        for (name in listOf("photos.zip", ".fxpart-1", ".fx-backup-1")) assertTrue(name in named.message!!)
        assertEquals("Names are not repeated", emptyList<ItemResult>(), find(results = listOf(named)))
        // The original is back under its own name, so only the stage is left.
        assertEquals("Stopped before it finished. Check stage .fxpart-1 in /folder.",
            find(lookup = { _, name -> name != ".fx-backup-1" }).single().message)
        // A provider's address is unreadable, but Android's own storage uses paths as document IDs.
        pending.put("directory", Location.Document("content://com.android.externalstorage.documents/tree/primary%3ADownload",
            "primary:Download/Photos").toJson())
        assertTrue(find().single().message!!, " in the folder Download/Photos." in find().single().message!!)
    }

    /** Two files with one name from different folders. The first one's failure doesn't tell about the second. */
    @Test fun aDirectMoveIsNamedOnceAlsoAfterAnotherItemWithItsNameFailed() {
        val planned = { JSONObject().put("name", "a.txt").put("parent", -1) }
        val state = JSONObject().put("plan", JSONArray().put(planned()).put(planned()))
            .put("destination", JSONObject().put("name", "folder").put("location", Location.Local("/folder").toJson()))
            .put("outcomes", JSONObject().put("0", "FAILED"))
            .put("item1", JSONObject().put("name", "a.txt").put("phase", "moving"))
        val failed = ItemResult("a.txt", ItemOutcome.FAILED, "Permission denied: a.txt")
        fun find(vararg results: ItemResult) = Leftovers.find(JSONObject(), state, results.toList(), Leftovers.UNKNOWN)
        val named = find(failed).single()
        assertTrue(named.message!!, "Check a.txt in /folder." in named.message!!)
        assertEquals("Names are not repeated", emptyList<ItemResult>(), find(failed, named))
    }

    @Test fun cancelledUploadLeavesNoUnnamedStageAndStartsNoFurtherItem() = runBlocking {
        withTimeout(120_000) {
            val server = Server()
            val gate = Gate()
            server.wrote = { _, closed -> gate.hold(closed) }
            val first = source("a.txt")
            val second = source("b.txt")
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val q = queue(journal, transfer())
            val id = q.submit(listOf(first, second), server.dir)
            gate.awaitReached()
            q.cancel(id)
            // The blocked write ends because Cancel closes its connection, not because the test opens the gate.
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            val job = q.settled(id, dir)
            assertTrue(server.aborted.get() >= 1)
            assertFalse(server.names.any { it == "a.txt" || it == "b.txt" })
            job.assertNames(*server.names.hidden(".fx-stage-").toTypedArray())
            assertTrue(server.names.size <= 1)
        }
    }

    /** Cancel unwinds. A foreground time limit aborts. Both end the scope, called from a shelter or not. */
    @Test fun interruptibleCallsEndWithTheJobAndWorkWithoutOne() {
        assertEquals("plain", RemoteCancellation.interruptible { "plain" })
        val failure = FsException(FsError.NOT_FOUND, "missing")
        for (stop in listOf(RemoteCancellation::unwind, RemoteCancellation::abort)) for (sheltered in listOf(false, true)) {
            val job = RemoteCancellation()
            val scope = if (sheltered) job.shelter() else job
            scope.run {
                assertEquals("Other failures pass through", failure,
                    runCatching { RemoteCancellation.interruptible<Unit> { throw failure } }.exceptionOrNull())
                val stopped = runCatching { RemoteCancellation.interruptible<Unit> { stop(job); throw failure } }
                assertTrue(stopped.exceptionOrNull() is CancellationException)
                val later = runCatching { RemoteCancellation.interruptible<Unit> { error("Must not start") } }
                assertTrue(later.exceptionOrNull() is CancellationException)
                assertEquals(scope, RemoteCancellation.current)
            }
        }
    }

    /** Another program created a.txt during the upload. It is complete and not this job's file. */
    @Test fun refusedUploadNamesItsStageButNotSomeoneElsesFile() = runBlocking {
        withTimeout(120_000) {
            val server = Server()
            val gate = Gate()
            server.renaming = { _, to, _ ->
                if (to == "/dest/a.txt") {
                    server.put("a.txt", "from another program")
                    gate.hold()
                }
            }
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val q = queue(journal, transfer())
            val id = q.submit(listOf(source()), server.dir)
            gate.awaitReached()
            q.cancel(id)
            journal.cancelled.await()
            gate.open()
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            val job = q.settled(id, dir)
            assertEquals("from another program", server.text("a.txt"))
            job.assertNames(server.names.hidden(".fx-stage-").single())
            assertFalse("Points at another program's file: ${job.results}", job.results.any { "Check a.txt" in it.message.orEmpty() })
        }
    }

    // ------------------------------------------------------------------ archives and folder deletion

    @Test fun cancelledArchiveReplacementPutsTheOriginalBackAndSavesItsNames() = runBlocking {
        withTimeout(120_000) {
            val source = source()
            val dest = temp.newFolder().toPath()
            Files.writeString(dest.resolve("saved.zip"), "original")
            val gate = Gate()
            FileSystems.register(object : TransferTestFs(dest) {
                override fun rename(location: Location, newName: String) = super.rename(location, newName).also {
                    if (newName.startsWith(".fx-backup-")) gate.hold()
                }
            })
            val dir = temp.newFolder()
            val crashed = temp.newFolder()
            val journal = Journal(dir, crashed)
            val q = queue(journal, transfer(CreateJob.kind, CreateJob::run))
            val id = q.submit(CreateJob.kind, "Create",
                CreateJob.spec(listOf(source.loc()), dest.loc(), "saved.zip", ArchiveFormat.ZIP, null))
            q.replaceWhenAsked(id)
            gate.awaitReached()
            val backup = dest.names().hidden(".fx-backup-").single()
            val stage = dest.names().hidden(".fxpart-").single()
            q.cancel(id)
            journal.cancelled.await()
            // A crash at this point leaves only what the archive job itself has saved.
            val restarted = queue(JobJournal(crashed), transfer(CreateJob.kind) { _, _ -> error("A cancelled job must not run") })
            restarted.loaded.first { it }
            restarted.jobs.value.single().assertNames("saved.zip", backup, stage)
            gate.open()
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            q.settled(id, dir, CreateJob.kind).assertNames(stage)
            assertEquals("original", Files.readString(dest.resolve("saved.zip")))
            assertEquals(setOf("saved.zip", stage), dest.names())
        }
    }

    @Test fun cancelledFolderDeletionNamesTheHiddenFolder() = stoppedFolderDeletion { q, journal, id ->
        q.cancel(id)
        journal.cancelled.await()
    }

    @Test fun folderDeletionThatCannotBeSavedNamesTheHiddenFolder() = stoppedFolderDeletion { q, journal, id ->
        journal.full = true
        q.pause(id)
        journal.setAside.await()
    }

    /** A WebDAV server has moved the folder to its hidden name, but the deletion was not confirmed. */
    private fun stoppedFolderDeletion(stop: suspend (JobQueue, Journal, String) -> Unit) = runBlocking {
        withTimeout(120_000) {
            val folder = Location.Remote("cancel-${UUID.randomUUID()}", "/folder")
            val folders = java.util.concurrent.ConcurrentSkipListSet(listOf("/", folder.path))
            val gate = Gate()
            val dav = object : FileSystem by JavaIoFileSystem, WebDavCollections {
                override fun handles(location: Location) = location is Location.Remote && location.connectionId == folder.connectionId
                override fun isWebDav(location: Location.Remote) = handles(location)
                override fun restoreCollection(original: Location.Remote, isolationName: String): Unit = error("Unexpected restore")
                override fun capabilities(location: Location) = Capabilities()
                override fun parent(location: Location): Location? = null
                override fun child(dir: Location, name: String): Location = folder.copy(path = "/$name")
                override fun list(dir: Location) = Listing(emptyList())
                override fun stat(location: Location): Entry {
                    if ((location as Location.Remote).path !in folders) throw FsException(FsError.NOT_FOUND, "missing")
                    return Entry(location, location.name, EntryType.DIRECTORY, etag = "\"confirmed\"")
                }
                override fun delete(location: Location, isolationName: String, expected: Entry) {
                    folders.add("/$isolationName")
                    folders.remove(folder.path)
                    gate.hold()
                    throw CancellationException("Connection closed")
                }
            }
            FileSystems.register(dav)
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val q = queue(journal, transfer(DeleteJob.kind, DeleteJob::run))
            val id = q.submit(DeleteJob.kind, "Delete", Operations.prepareDelete(listOf(dav.stat(folder))))
            gate.awaitReached()
            val hidden = folders.single { it != "/" }.removePrefix("/")
            stop(q, journal, id)
            gate.open()
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            val job = if (journal.full) q.failed(id) else q.settled(id, dir, DeleteJob.kind)
            job.assertNames(folder.path, hidden)
        }
    }

    // ------------------------------------------------------------------ full storage

    /** A folder with the original a.txt, on storage where [step] decides what each rename does. */
    private fun folder(
        name: String = "a.txt", looked: (String) -> Unit = {},
        step: (from: String, to: String, rename: () -> Location) -> Location = { _, _, rename -> rename() },
    ): Path {
        val dest = temp.newFolder().toPath()
        Files.writeString(dest.resolve(name), "original")
        FileSystems.register(object : TransferTestFs(dest) {
            override fun rename(location: Location, newName: String) =
                step(location.name, newName) { super.rename(location, newName) }
            override fun stat(location: Location) = super.stat(location).also { looked(location.name) }
        })
        return dest
    }

    private fun noSpace(): Nothing = throw FsException(FsError.IO, "No space left")

    private suspend fun JobQueue.replace(dest: Location): String = submit(listOf(source()), dest).also { replaceWhenAsked(it) }

    /** What a new start of the app shows for the only job in [dir]. It must not run anything. */
    private suspend fun restarted(dir: File, kind: String = TransferJob.kind, full: Boolean = false, status: JobStatus = JobStatus.FAILED): JobSnapshot {
        val before = runs.get()
        val q = queue(Journal(dir).also { it.full = full }, transfer(kind) { _, _ -> error("A stopped job must not run") })
        q.loaded.first { it }
        val job = q.jobs.value.single()
        assertEquals(status, job.status)
        assertEquals(before, runs.get())
        return job
    }

    private fun File.records() = list()!!.toList()

    @Test fun fullStorageDuringReplacePutsTheOriginalBack() = runBlocking {
        withTimeout(120_000) {
            val journal = Journal(temp.newFolder())
            val dest = folder { from, _, rename ->
                if (from.startsWith(".fx-stage-")) { journal.full = true; noSpace() } else rename()
            }
            val q = queue(journal, transfer())
            val job = q.failed(q.replace(dest.loc()))
            assertEquals("original", Files.readString(dest.resolve("a.txt")))
            assertEquals(emptyList<String>(), dest.names().hidden(".fx-backup-"))
            job.assertNames("No space left", dest.names().hidden(".fx-stage-").single(), "The original is back in place.")
            assertTrue(job.error!!, "Could not save" in job.error)
        }
    }

    @Test fun fullStorageAndAFailedRollbackNameTheBackupAndItsFolder() = runBlocking {
        withTimeout(120_000) {
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val dest = folder { from, _, rename ->
                if (from.startsWith(".fx-")) { journal.full = true; noSpace() } else rename()
            }
            val q = queue(journal, transfer())
            val id = q.replace(dest.loc())
            val job = q.failed(id)
            val backup = dest.names().hidden(".fx-backup-").single()
            assertEquals("original", Files.readString(dest.resolve(backup)))
            job.assertNames("a.txt", backup, dest.toString())
            // The app is killed. The last good record was set aside, but it can still be read.
            assertEquals(listOf("$id.bad"), dir.records())
            val stillFull = restarted(dir, full = true)
            assertEquals("Copy", stillFull.title)
            assertEquals(TransferJob.kind, stillFull.kind)
            stillFull.assertNames("a.txt", backup, dest.toString())
            assertEquals(listOf("$id.bad"), dir.records())
            val freed = restarted(dir)
            freed.assertNames("a.txt", backup, dest.toString())
            assertEquals(listOf("$id.json"), dir.records())
            assertEquals("The next start repeats or loses names", freed.results.toList(), restarted(dir).results.toList())
        }
    }

    /** The new file is complete and in place, but the job can't record that, so the backup stays. */
    @Test fun fullStorageAfterTheReplacementNamesTheKeptBackup() = runBlocking {
        withTimeout(120_000) {
            val journal = Journal(temp.newFolder())
            val dest = folder { _, _, rename -> rename() }
            val q = queue(journal, transfer { spec, ctx -> TransferJob.runWithSync(spec, ctx) { _, _ -> journal.full = true } })
            val job = q.failed(q.replace(dest.loc()))
            val backup = dest.names().hidden(".fx-backup-").single()
            assertEquals("new contents", Files.readString(dest.resolve("a.txt")))
            assertEquals("original", Files.readString(dest.resolve(backup)))
            job.assertNames("a.txt", backup, dest.toString())
        }
    }

    @Test fun remoteRollbackRunsWhenItCannotBeRecorded() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            val journal = Journal(temp.newFolder())
            server.renaming = { from, _, _ -> if (".fx-stage-" in from) { journal.full = true; noSpace() } }
            val q = queue(journal, transfer())
            val job = q.failed(q.replace(server.dir))
            assertEquals("original", server.text("a.txt"))
            assertEquals(emptyList<String>(), server.names.hidden(".fx-backup-"))
            job.assertNames(server.names.hidden(".fx-stage-").single(), server.dir.display)
        }
    }

    @Test fun remoteRollbackInFlightSurvivesAFailedSave() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            val rollback = Gate()
            server.renaming = { from, _, closed ->
                if (".fx-stage-" in from) noSpace()
                if (".fx-backup-" in from) rollback.hold(closed)
            }
            val journal = Journal(temp.newFolder())
            val q = queue(journal, transfer())
            val id = q.replace(server.dir)
            rollback.awaitReached()
            journal.full = true
            q.pause(id)
            journal.setAside.await()
            delay(100) // a closed connection would end the rollback now
            rollback.open()
            val job = q.failed(id)
            assertEquals("original", server.text("a.txt"))
            job.assertNames(server.names.hidden(".fx-stage-").single())
        }
    }

    @Test fun rollbackThatNeverReturnsAfterAFailedSaveNamesTheBackup() = runBlocking {
        withTimeout(120_000) {
            val rollback = Gate()
            val journal = Journal(temp.newFolder())
            val dest = folder { from, _, rename ->
                if (from.startsWith(".fx-stage-")) { journal.full = true; noSpace() }
                if (from.startsWith(".fx-backup-")) rollback.hold()
                rename()
            }
            val q = queue(journal, transfer(), abortMillis = 200) { while (!rollback.wasReached) delay(5) }
            val id = q.replace(dest.loc())
            val job = q.jobs.first { list -> list.any { it.id == id && it.status == JobStatus.FAILED } }.single()
            job.assertNames("a.txt", dest.names().hidden(".fx-backup-").single(), dest.toString())
            assertEquals("The worker is still blocked", 1L, exited.count)
        }
    }

    @Test fun storageFreedBeforeTheLastSaveLeavesOneRecordWithTheNames() = runBlocking {
        withTimeout(120_000) {
            val dir = temp.newFolder()
            val journal = Journal(dir).also { it.freedOnceSetAside = true }
            val dest = folder { from, _, rename ->
                if (from.startsWith(".fx-stage-")) journal.full = true
                if (from.startsWith(".fx-")) noSpace() else rename()
            }
            val q = queue(journal, transfer())
            val id = q.replace(dest.loc())
            val job = q.failed(id)
            job.assertNames("a.txt", dest.names().hidden(".fx-backup-").single(), dest.toString())
            assertEquals(listOf("$id.json"), dir.records())
            assertEquals(job.results.toList(), restarted(dir).results.toList())
        }
    }

    @Test fun fullStorageAfterAnArchiveReplacementNamesTheKeptBackup() = runBlocking {
        withTimeout(120_000) {
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val dest = folder("saved.zip") { from, _, rename ->
                rename().also { if (from.startsWith(".fxpart-")) journal.full = true }
            }
            val q = queue(journal, transfer(CreateJob.kind, CreateJob::run))
            val id = q.submit(CreateJob.kind, "Create",
                CreateJob.spec(listOf(source().loc()), dest.loc(), "saved.zip", ArchiveFormat.ZIP, null))
            q.replaceWhenAsked(id)
            val job = q.failed(id)
            val backup = dest.names().hidden(".fx-backup-").single()
            assertEquals("original", Files.readString(dest.resolve(backup)))
            job.assertNames("saved.zip", backup, dest.toString())
            restarted(dir, CreateJob.kind).assertNames("saved.zip", backup, dest.toString())
        }
    }

    /** The paused job has no worker, so nothing but its saved state can name the backup. */
    @Test fun resumeThatCannotBeSavedNamesTheBackup() = runBlocking {
        withTimeout(120_000) {
            val server = Server().apply { put("a.txt", "original") }
            val gate = Gate()
            server.renamed = { _, to, closed -> if (".fx-backup-" in to) gate.hold(closed) }
            val journal = Journal(temp.newFolder())
            val q = queue(journal, transfer())
            val id = q.replace(server.dir)
            gate.awaitReached()
            promoted!!.unavailable("Timeout")
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            q.jobs.first { list -> list.any { it.id == id && it.status == JobStatus.PAUSED } }
            journal.full = true
            q.resume(id)
            q.failed(id).assertNames("a.txt", server.names.hidden(".fx-backup-").single(), server.dir.display)
        }
    }

    /** After a foreground time limit nothing more can be saved, so the record still says "publishing". */
    @Test fun rollbackThatCouldNotBeRecordedCanBeResumed() = runBlocking {
        withTimeout(120_000) {
            val gate = Gate()
            val dest = folder { from, _, rename ->
                if (from.startsWith(".fx-stage-") && !gate.wasReached) { gate.hold(); noSpace() }
                rename()
            }
            val q = queue(Journal(temp.newFolder()), transfer())
            val id = q.replace(dest.loc())
            gate.awaitReached()
            promoted!!.unavailable("Timeout")
            q.jobs.first { list -> list.any { it.id == id && it.status == JobStatus.PAUSED } }
            gate.open()
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            assertEquals("original", Files.readString(dest.resolve("a.txt")))
            assertEquals(emptyList<String>(), dest.names().hidden(".fx-backup-"))
            q.resume(id)
            q.jobs.first { list -> list.any { it.id == id && it.status == JobStatus.COMPLETED } }
            assertEquals("new contents", Files.readString(dest.resolve("a.txt")))
            assertEquals(setOf("a.txt"), dest.names())
        }
    }

    /**
     * The queue fails to save a job whose worker is at [last], its last look at storage before
     * it saves that it is about to change a file. Nothing in between asks whether to go on.
     */
    private suspend fun failSaveAt(last: Gate, journal: Journal, stop: () -> Unit) {
        last.awaitReached()
        journal.full = true
        stop()
        journal.setAside.await()
        last.open()
    }

    private fun calledFrom(method: String) = Thread.currentThread().stackTrace.any { it.methodName == method }

    @Test fun replaceDoesNotStartOnceATimeLimitCouldNotBeSaved() = runBlocking {
        withTimeout(120_000) {
            val last = Gate()
            var verified = false
            val moved = java.util.concurrent.CopyOnWriteArrayList<String>()
            val journal = Journal(temp.newFolder())
            journal.wrote = { if ("\"phase\":\"verified\"" in it.toString()) verified = true }
            val dest = folder(looked = { if (verified && it.startsWith(".fx-stage-") && !last.wasReached) last.hold() }) { _, to, rename ->
                moved.add(to)
                rename()
            }
            val q = queue(journal, transfer())
            val id = q.replace(dest.loc())
            failSaveAt(last, journal) { promoted!!.unavailable("Timeout") }
            q.failed(id)
            assertEquals("original", Files.readString(dest.resolve("a.txt")))
            assertEquals("The original was moved", emptyList<String>(), moved.toList())
            assertEquals(emptyList<String>(), dest.names().hidden(".fx-backup-"))
        }
    }

    @Test fun archiveReplaceDoesNotStartOnceATimeLimitCouldNotBeSaved() = runBlocking {
        withTimeout(120_000) {
            val last = Gate()
            val journal = Journal(temp.newFolder())
            val dest = folder("saved.zip", { if (it.startsWith(".fxpart-") && calledFrom("publish") && !last.wasReached) last.hold() })
            val q = queue(journal, transfer(CreateJob.kind, CreateJob::run))
            val id = q.submit(CreateJob.kind, "Create",
                CreateJob.spec(listOf(source().loc()), dest.loc(), "saved.zip", ArchiveFormat.ZIP, null))
            q.replaceWhenAsked(id)
            failSaveAt(last, journal) { promoted!!.unavailable("Timeout") }
            val job = q.failed(id)
            assertEquals("original", Files.readString(dest.resolve("saved.zip")))
            job.assertNames(dest.names().hidden(".fxpart-").single(), dest.toString())
        }
    }

    @Test fun moveKeepsItsSourceOnceAPauseCouldNotBeSaved() = runBlocking {
        withTimeout(120_000) {
            val last = Gate()
            val journal = Journal(temp.newFolder())
            val from = folder(looked = { if (it == "a.txt" && calledFrom("checkRemoval") && !last.wasReached) last.hold() })
            val dest = temp.newFolder().toPath()
            FileSystems.register(TransferTestFs(dest))
            val q = queue(journal, transfer())
            val id = q.submit(TransferJob.kind, "Move", JSONObject()
                .put("sources", JSONArray().put(from.resolve("a.txt").loc().toJson()))
                .put("dest", dest.loc().toJson()).put("move", true))
            failSaveAt(last, journal) { q.pause(id) }
            q.failed(id)
            assertEquals("original", Files.readString(from.resolve("a.txt")))
            assertEquals("original", Files.readString(dest.resolve("a.txt")))
        }
    }

    /** The install fails after the queue could not save the job. The refused save must not stop the rollback. */
    @Test fun rollbackAfterAPauseThatCouldNotBeSavedPutsTheOriginalBack() = runBlocking {
        withTimeout(120_000) {
            val install = Gate()
            val journal = Journal(temp.newFolder())
            val dest = folder { from, _, rename ->
                if (from.startsWith(".fx-stage-")) { install.hold(); noSpace() } else rename()
            }
            val q = queue(journal, transfer())
            val id = q.replace(dest.loc())
            failSaveAt(install, journal) { q.pause(id) }
            val job = q.failed(id)
            assertEquals("original", Files.readString(dest.resolve("a.txt")))
            assertEquals(emptyList<String>(), dest.names().hidden(".fx-backup-"))
            job.assertNames(dest.names().hidden(".fx-stage-").single(), "The original is back in place.")
        }
    }

    // ------------------------------------------------------------------ document provider

    @Test fun cancelDuringADocumentPublishCopyNamesTheDocumentAndItsStage() = runBlocking {
        withTimeout(120_000) {
            val folder = Location.Document("content://test/tree/${UUID.randomUUID()}", "folder")
            val documents = java.util.concurrent.ConcurrentHashMap<Location, ByteArray>()
            val gate = Gate()
            FileSystems.register(object : FileSystem by JavaIoFileSystem {
                override fun handles(location: Location) = location is Location.Document && location.treeUri == folder.treeUri
                override fun parent(location: Location): Location? = if (location == folder) null else folder
                override fun list(dir: Location) = Listing(documents.keys.map { stat(it) })
                override fun child(dir: Location, name: String): Location = folder.copy(documentId = "folder/$name").also { stat(it) }
                override fun stat(location: Location): Entry = if (location == folder) Entry(folder, "folder", EntryType.DIRECTORY)
                    else documents[location]?.let {
                        Entry(location, location.name, EntryType.FILE, it.size.toLong(), synthetic = setOf("deletable"))
                    } ?: throw FsException(FsError.NOT_FOUND, "missing")
                override fun capabilities(location: Location) = Capabilities(write = true, publishNoReplace = true, publishByCopy = true)
                override fun createFile(dir: Location, name: String): Location =
                    folder.copy(documentId = "folder/$name").also { documents[it] = byteArrayOf() }
                override fun openInput(location: Location, offset: Long) = documents.getValue(location).inputStream()
                override fun openOutput(location: Location) = object : ByteArrayOutputStream() {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        super.write(b, off, len / 2) // a provider that has stored only part of the file so far
                        documents[location] = toByteArray()
                        if (location.name == "a.txt") gate.hold()
                        super.write(b, off + len / 2, len - len / 2)
                        documents[location] = toByteArray()
                    }
                }
                override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit) =
                    super<FileSystem>.writeWithReceipt(location, write)
                override fun delete(location: Location) { documents.remove(location) }
                override fun deleteObserved(expected: Entry) = super<FileSystem>.deleteObserved(expected)
            })
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val q = queue(journal, transfer())
            val id = q.submit(listOf(source()), folder)
            gate.awaitReached()
            q.cancel(id)
            journal.cancelled.await()
            gate.open()
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            val job = q.settled(id, dir)
            val names = documents.keys.map { it.name }
            assertEquals(2, names.size)
            job.assertNames("a.txt", names.hidden(".fx-stage-").single(), "in the folder folder")
        }
    }

    // ------------------------------------------------------------------ queue

    @Test fun aWorkerThatDoesNotReturnBlocksNoOtherJobAndIsNotOver() = runBlocking {
        withTimeout(120_000) {
            val stuck = Gate()
            val entered = CountDownLatch(2)
            val returned = CountDownLatch(2)
            val done = CompletableDeferred<Unit>()
            val kind = object : JobKind {
                override val kind = "test"
                override suspend fun run(spec: JSONObject, ctx: JobContext) {
                    if (!spec.optBoolean("stuck")) { done.complete(Unit); return }
                    entered.countDown()
                    try { stuck.hold() } finally { returned.countDown() }
                }
            }
            val dir = temp.newFolder()
            val q = queue(Journal(dir), kind, abortMillis = 100) { delay(300) }
            val blocked = List(2) { q.submit("test", "Stuck", JSONObject().put("stuck", true)) }
            assertTrue(entered.await(30, TimeUnit.SECONDS))
            val waiting = q.submit("test", "Next", JSONObject())
            val answers = blocked.map { q.cancel(it) }
            assertTrue("Stuck workers block the next job", withTimeoutOrNull(20_000) { done.await() } != null)
            q.jobs.first { list -> list.any { it.id == waiting && it.status == JobStatus.COMPLETED } }
            assertEquals(2L, returned.count)
            for (id in blocked) {
                assertTrue(q.outOfTime(id).cancelling)
                // A restart from here on can't run it again.
                assertEquals(JobStatus.CANCELLED, JobRecord.decode(File(dir, "$id.json")).snapshot.status)
            }
            for (answer in answers) assertEquals(CancelStatus.CANCELLING, answer.value)
            stuck.open()
            assertTrue(returned.await(30, TimeUnit.SECONDS))
            for (answer in answers) assertEquals(CancelStatus.CANCELLED, answer.first { it != CancelStatus.CANCELLING })
            for (id in blocked) assertEquals(null, q.cancelled(id).current)
        }
    }

    @Test fun theUnwindingWorkerCanSaveStateAndResultsButNotContinue() = runBlocking {
        withTimeout(120_000) {
            val gate = Gate()
            val refused = CompletableDeferred<Boolean>()
            val dir = temp.newFolder()
            val journal = Journal(dir)
            val q = queue(journal, transfer { _, ctx ->
                gate.hold()
                refused.complete(runCatching { ctx.checkpoint() }.exceptionOrNull() is CancellationException)
                ctx.state.put("cleanup", "done")
                ctx.saveState()
                ctx.result(ItemResult("kept", ItemOutcome.FAILED, "Check kept"))
            })
            val id = q.submit(emptyList(), Location.Local("/"))
            gate.awaitReached()
            val answer = q.cancel(id)
            journal.cancelled.await()
            gate.open()
            assertTrue(refused.await())
            assertEquals(CancelStatus.CANCELLED, answer.first { it != CancelStatus.CANCELLING })
            assertEquals(listOf("kept"), q.settled(id, dir).results.map { it.name })
            assertEquals("done", JobRecord.decode(File(dir, "$id.json")).state.getString("cleanup"))
        }
    }
}
