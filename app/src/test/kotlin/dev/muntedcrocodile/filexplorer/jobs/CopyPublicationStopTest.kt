// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.archive.ArchiveFormat
import dev.muntedcrocodile.filexplorer.archive.CreateJob
import dev.muntedcrocodile.filexplorer.archive.ExtractJob
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.LocalMoveOps
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.fs.Reservation
import dev.muntedcrocodile.filexplorer.fs.ReservedNames
import dev.muntedcrocodile.filexplorer.fs.RollbackMetadata
import dev.muntedcrocodile.filexplorer.fs.installExclusive
import dev.muntedcrocodile.filexplorer.fs.movePublic
import dev.muntedcrocodile.filexplorer.fs.publisher
import dev.muntedcrocodile.filexplorer.ops.NotedItems
import dev.muntedcrocodile.filexplorer.ops.Operations
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Some storage has neither an exclusive rename nor links. There the app copies a finished stage to its
 * final name, so an incomplete file can be seen under that name (ADR-0013). These tests stop real jobs at
 * every step on such storage. Whatever is left incomplete must be named in the result (ADR-0025).
 */
class CopyPublicationStopTest {
    @get:Rule val temp = TemporaryFolder()
    private val owners = mutableListOf<ExecutorService>()
    private val content = ByteArray(3000).also { Random(1).nextBytes(it) }
    /** What a second job writes. */
    private val other = ByteArray(3000).also { Random(2).nextBytes(it) }

    @After fun shutdown() {
        owners.forEach { it.shutdown() }
        owners.forEach { assertTrue(it.awaitTermination(30, TimeUnit.SECONDS)) }
    }

    /** What a killed process does next: nothing. */
    private class Killed : Error("The app was killed")

    /** Holds the job at one step. Once [killed], it can change nothing any more. */
    private class Gate(private val holdAt: (count: Int, step: String) -> Boolean) {
        private val opened = CountDownLatch(1)
        private var count = 0
        private var done = false
        @Volatile var killed = false
        @Volatile var held: String? = null
        /** Makes a step fail, as on a full or broken card. */
        @Volatile var failAt: (count: Int, step: String) -> Boolean = { _, _ -> false }
        fun step(name: String) {
            if (killed) throw Killed()
            count++
            if (failAt(count, name)) {
                held = name
                throw if ("write" in name) java.io.IOException("No space left") else FsException(FsError.IO, "No space left")
            }
            if (done || !holdAt(count, name)) return
            done = true
            held = name
            assertTrue(opened.await(60, TimeUnit.SECONDS))
            if (killed) throw Killed()
        }
        fun open() = opened.countDown()
    }

    /** Uses the app's own code for storage without exclusive rename and links. Stops before and after each change. */
    private open class Storage(
        root: Path, private val direct: Boolean, private val gate: Gate, private val exclusive: Boolean = false,
    ) : TransferTestFs(root) {
        private fun path(location: Location) = (location as Location.Local).path
        private fun <T> change(what: String, name: String, action: () -> T): T {
            gate.step("before $what $name")
            return action().also { gate.step("after $what $name") }
        }
        override fun capabilities(location: Location) = super.capabilities(location).copy(publishByCopy = !exclusive, nativeMove = direct)
        override fun createDirectory(dir: Location, name: String) = change("mkdir", name) { super.createDirectory(dir, name) }
        override fun createFile(dir: Location, name: String) = change("create", name) { super.createFile(dir, name) }
        override fun delete(location: Location) = change("delete", location.name) { super.delete(location) }
        override fun openOutput(location: Location): OutputStream = object : FilterOutputStream(super.openOutput(location)) {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len / 2)
                gate.step("inside write ${location.name}")
                out.write(b, off + len / 2, len - len / 2)
                gate.step("after write ${location.name}")
            }
        }
        private val ops = object : LocalMoveOps {
            override fun stat(name: String) = this@Storage.stat(Location.Local(name))
            override fun noReplace(from: String, to: String): Int {
                if (!exclusive) return 38 // ENOSYS
                if (Files.exists(Path.of(to))) return 17 // EEXIST
                rename(from, to)
                return 0
            }
            override fun link(from: String, to: String) = 1 // EPERM
            override fun names(dir: String) = File(dir).list().orEmpty().toSet()
            override fun ignoresCase(dir: String) = false
            override fun fail(path: String, code: Int): Nothing = throw FsException(FsError.IO, "$path: $code")
            override fun reserve(name: String, directory: Boolean): Reservation {
                val file = File(name)
                val existed = file.exists()
                val created = try { createFile(Location.Local(file.parent), file.name) } catch (e: FsException) {
                    // As the app does when it can't identify the file that it has just made.
                    throw if (!existed && file.exists()) FsException(FsError.IO, "Ambiguous destination. Check $name", e) else e
                }
                return stat(path(created)).let { Reservation(it.device!!, it.inode!!, false) }
            }
            override fun writeExclusive(name: String, restore: RollbackMetadata?, write: (Reservation, OutputStream) -> Unit) {
                val created = reserve(name, false)
                try {
                    openOutput(Location.Local(name)).use { write(created, it) }
                    if (restore != null) change("set time", File(name).name) {
                        Files.setLastModifiedTime(Path.of(name), FileTime.fromMillis(restore.modified))
                    }
                } catch (e: Exception) {
                    throw FsException(FsError.IO, "Ambiguous destination. Check $name", e) // as the app does
                }
            }
            override fun open(name: String, expected: Entry?) = openInput(Location.Local(name), 0)
            override fun rename(from: String, to: String) = change("rename to", File(to).name) {
                Files.move(Path.of(from), Path.of(to), StandardCopyOption.ATOMIC_MOVE)
                Unit
            }
            override fun unlink(name: String, directory: Boolean) = delete(Location.Local(name))
        }
        private fun publisher(staged: Location, onCreated: ((Entry) -> Unit)? = null) =
            ops.publisher(capabilities(staged), File(path(staged)).parent, onCreated)
        override fun publishNoReplace(staged: Location, newName: String) = publisher(staged).publish(staged, newName)
        override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit) =
            publisher(staged, onCreated).publish(staged, newName)
        override fun replaceRecoverably(
            staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
            verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
            beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
        ) = publisher(staged).replace(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback, onCommitted)
        override fun restoreBackupExclusive(backup: Entry, name: String) {
            val dir = File(path(backup.location)).parentFile
            ops.installExclusive(backup, File(dir, name).path, rollback = capabilities(backup.location))
        }
        override fun move(location: Location, newParent: Location, newName: String): Location? {
            if (!direct) return null
            val target = child(newParent, newName)
            ops.movePublic(path(location), path(target))
            return target
        }
    }

    private val foreground = object : JobForeground {
        override fun start(session: ForegroundSession) = session.promoted()
        override fun stop(session: ForegroundSession) = Unit
    }

    private fun queue(journal: File, kind: JobKind, patience: Long = 60_000): JobQueue {
        // A worker's completion handler can post just after the test has shut its owner down.
        val owner = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
        owners.add(owner)
        return JobQueue({ JobJournal(journal) }, mapOf(kind.kind to kind), foreground, { error("No Android context") }, owner,
            { delay(patience) }, abortMillis = 0) { true }.also { it.start() }
    }

    /** One folder with a source, a ZIP of it and a destination. */
    private inner class Place {
        val root: Path = temp.newFolder().toPath()
        // Older than the job, or a move would wait before it removes the file.
        val source: Path = Files.write(root.resolve("a.txt"), content).also { Files.setLastModifiedTime(it, FileTime.fromMillis(1_700_000_000_000)) }
        val out: Path = Files.createDirectory(root.resolve("out"))
        val journal: File = Files.createDirectory(root.resolve("jobs")).toFile()
        val zip = zip("in.zip", content)
        fun zip(name: String, bytes: ByteArray): Path = root.resolve(name).also { file ->
            ZipOutputStream(Files.newOutputStream(file)).use {
                it.putNextEntry(ZipEntry("a.txt"))
                it.write(bytes)
                it.closeEntry()
            }
        }
        private fun whole(file: Path) = if (file.toString().endsWith(".zip")) {
            runCatching { ZipFile(file.toFile()).use { zip -> zip.getInputStream(zip.getEntry("a.txt")).readBytes() } }
                .getOrNull()?.contentEquals(content) == true
        } else Files.readAllBytes(file).let { it.contentEquals(content) || it.contentEquals(other) }

        /** Incomplete files under their final names, and every hidden file. */
        fun unfinished() = out.toFile().list()!!.filter { it.startsWith(".fx") || !whole(out.resolve(it)) }
        fun checkContent(where: String) = assertTrue("$where: neither the original nor its copy is complete",
            listOf(source, out.resolve("a.txt")).any { Files.exists(it) && whole(it) })
        /** A copy of the saved jobs, as the next start of the app finds them. */
        fun savedJobs(): File = File(journal.path + "-restart").also { journal.copyRecursively(it) }
    }

    private class Case(val name: String, val kind: JobKind, val direct: Boolean = false, val spec: Place.() -> JSONObject)

    private fun transfer(place: Place, move: Boolean) = JSONObject().put("sources", JSONArray().put(place.source.loc().toJson()))
        .put("dest", place.out.loc().toJson()).put("move", move)

    /** What Paste gives the queue after Copy or Cut. */
    private fun pasted(place: Place, move: Boolean): JSONObject = runBlocking {
        lateinit var saved: JSONObject
        val submit = Operations.submit
        Operations.submit = { _, _, spec, id -> saved = spec; id }
        try {
            val folder = place.root.loc()
            val item = FileSystems.of(folder).list(folder).entries.single { it.location == place.source.loc() }
            NotedItems.note(move, listOf(item), folder, "tab")
            NotedItems.paste(NotedItems.check(NotedItems.noted.value!!), place.out.loc())
        } finally {
            Operations.submit = submit
            NotedItems.drop()
        }
        saved.also { assertTrue(it.has("accepted")) }
    }

    private val cases = listOf(
        Case("extract", ExtractJob) { ExtractJob.spec(zip.loc(), null, out.loc(), null, null) },
        Case("create", CreateJob) { CreateJob.spec(listOf(source.loc()), out.loc(), "saved.zip", ArchiveFormat.ZIP, null) },
        Case("copy", TransferJob) { transfer(this, move = false) },
        Case("move", TransferJob) { transfer(this, move = true) },
        Case("direct move", TransferJob, direct = true) { transfer(this, move = true) },
        Case("paste after copy", TransferJob) { pasted(this, move = false) },
        Case("paste after cut", TransferJob) { pasted(this, move = true) },
        Case("direct paste after cut", TransferJob, direct = true) { pasted(this, move = true) },
    )

    private enum class Stop { CANCEL, CANCEL_THEN_KILL, KILL }

    private fun List<JobSnapshot>.names(file: String) = flatMap { it.results }.any {
        it.outcome == ItemOutcome.FAILED && Regex("(^|[ ,/])" + Regex.escape(file) + "([ ,.]|$)").containsMatchIn(it.message.orEmpty())
    }
    private suspend fun JobQueue.await(id: String, ready: (JobSnapshot) -> Boolean) =
        jobs.first { all -> all.any { it.id == id && ready(it) } }.single { it.id == id }

    /** Returns the step at which the job stopped, or null when it has fewer steps. */
    private fun stop(case: Case, step: Int, stop: Stop): String? = runBlocking {
        withTimeout(60_000) {
            val place = Place()
            val gate = Gate { count, _ -> count == step }
            FileSystems.register(Storage(place.root, case.direct, gate))
            val exited = CountDownLatch(1)
            val kind = object : JobKind by case.kind {
                override suspend fun run(spec: JSONObject, ctx: JobContext) =
                    try { case.kind.run(spec, ctx) } finally { exited.countDown() }
            }
            val queue = queue(place.journal, kind)
            val id = queue.submit(kind.kind, "Job", case.spec(place))
            while (gate.held == null) {
                delay(1) // so that the time limit also ends this loop
                if (exited.count == 0L) {
                    assertEquals(JobStatus.COMPLETED, queue.await(id) { it.status.finished }.status)
                    assertEquals(emptyList<String>(), place.unfinished())
                    return@withTimeout null
                }
            }
            val where = "${case.name}, $stop ${gate.held}"
            place.checkContent(where)
            if (stop != Stop.KILL) {
                queue.cancel(id)
                queue.await(id) { it.cancelling }
            }
            val job = if (stop == Stop.CANCEL) {
                gate.open()
                queue.await(id) { it.status.finished }
            } else {
                val saved = place.savedJobs()
                gate.killed = true
                gate.open()
                assertTrue(exited.await(30, TimeUnit.SECONDS))
                FileSystems.register(Storage(place.root, case.direct, Gate { _, _ -> false }))
                queue(saved, case.kind).await(id) { it.status.finished }
            }
            place.checkContent(where)
            for (file in place.unfinished()) assertTrue("$where: $file is not named in ${job.results}", listOf(job).names(file))
            where
        }
    }

    private fun stopEverywhere(name: String) {
        val case = cases.single { it.name == name }
        for (stop in Stop.entries) {
            val steps = generateSequence(1) { it + 1 }.map { stop(case, it, stop) }.takeWhile { it != null }.toList()
            assertTrue("$steps", steps.any { "after create" in it!! } && steps.size >= 4)
        }
    }

    @Test fun anExtractNamesWhatItLeaves() = stopEverywhere("extract")
    @Test fun aNewArchiveIsNamedWhenItIsIncomplete() = stopEverywhere("create")
    @Test fun aCopyNamesWhatItLeaves() = stopEverywhere("copy")
    @Test fun aMoveKeepsTheOriginalUntilTheNewFileIsComplete() = stopEverywhere("move")
    @Test fun aDirectMoveNamesItsPlaceholder() = stopEverywhere("direct move")
    @Test fun aPasteAfterCopyNamesWhatItLeaves() = stopEverywhere("paste after copy")
    @Test fun aPasteAfterCutKeepsTheOriginalUntilTheNewFileIsComplete() = stopEverywhere("paste after cut")
    @Test fun aDirectPasteAfterCutNamesItsPlaceholder() = stopEverywhere("direct paste after cut")

    /** Storage fails at step [step], or from there on. Returns the step, or null when the job has fewer steps. */
    private fun fail(case: Case, step: Int, onwards: Boolean): String? = runBlocking {
        withTimeout(60_000) {
            val place = Place()
            val gate = Gate { _, _ -> false }
            gate.failAt = { count, _ -> if (onwards) count >= step else count == step }
            FileSystems.register(Storage(place.root, case.direct, gate))
            val queue = queue(place.journal, case.kind)
            val id = queue.submit(case.kind.kind, "Job", case.spec(place))
            val job = queue.await(id) { it.status.finished }
            val where = "${case.name}, failed${if (onwards) " from" else ""} ${gate.held}"
            place.checkContent(where)
            for (file in place.unfinished()) assertTrue("$where: $file is not named in ${job.results}", listOf(job).names(file))
            gate.held?.let { where }
        }
    }

    /** An incomplete file has its final name here, so only the result can say that it is incomplete. */
    @Test fun aFailedJobNamesEveryUnfinishedFile() {
        for (case in cases) for (onwards in listOf(false, true)) {
            val steps = generateSequence(1) { it + 1 }.map { fail(case, it, onwards) }.takeWhile { it != null }.toList()
            assertTrue("$steps", steps.size >= 4)
        }
    }

    /** Runs a copy or move of [sources] and stops it at [step]. [meanwhile] happens while it is stopped. */
    private fun stopped(place: Place, sources: List<Path>, step: String, move: Boolean = false, kill: Boolean = false, meanwhile: () -> Unit = {}) =
        runBlocking {
            withTimeout(60_000) {
                val gate = Gate { _, name -> Regex(step).containsMatchIn(name) }
                FileSystems.register(Storage(place.root, false, gate))
                val queue = queue(place.journal, TransferJob)
                val id = queue.submit(TransferJob.kind, "Job", transfer(place, move)
                    .put("sources", JSONArray().apply { sources.forEach { put(it.loc().toJson()) } }))
                while (gate.held == null) delay(1)
                meanwhile()
                queue.cancel(id)
                queue.await(id) { it.cancelling }
                if (kill) {
                    val saved = place.savedJobs()
                    gate.killed = true
                    gate.open()
                    queue(saved, TransferJob).await(id) { it.status.finished }
                } else {
                    gate.open()
                    queue.await(id) { it.status.finished }
                }
            }
        }

    /** The stage is in the renamed folder. The new folder with the old name says nothing about it. */
    @Test fun aStageInARenamedFolderIsNamed() {
        for (step in listOf("inside write .fx-stage-", "after write .fx-stage-", "before create a.txt")) {
            val place = Place()
            val renamed = place.root.resolve("renamed")
            val job = stopped(place, listOf(place.source), step) {
                Files.move(place.out, renamed)
                Files.createDirectory(place.out)
            }
            val left = renamed.toFile().list()!!.toList()
            assertTrue("$step: $left", left.any { it.startsWith(".fx-stage-") })
            for (file in left) assertTrue("$step: $file is not named in ${job.results}", listOf(job).names(file))
        }
    }

    @Test fun aNewFolderIsNamedWhenTheAppDiesBeforeItIsSaved() {
        for (move in listOf(false, true)) for (kill in listOf(false, true)) for (step in listOf("before mkdir", "after mkdir")) {
            val place = Place()
            val job = stopped(place, listOf(Files.createDirectory(place.root.resolve("folder"))), "$step folder", move, kill)
            val where = "$step, move: $move, killed: $kill: ${job.results}"
            if (kill) assertTrue(where, listOf(job).names("folder"))
            // A worker that returns looks for itself.
            else if (step == "before mkdir") assertEquals(where, emptyList<ItemResult>(), job.results.toList())
            assertTrue(where, Files.isDirectory(place.root.resolve("folder")))
        }
    }

    /**
     * The first job hangs in the last rename of a direct move, after Cancel and after its time is up.
     * A second job with the same name must not put a file there, because that rename would replace it.
     */
    private fun heldRename(secondKind: String, move: Boolean, emptied: Boolean, spelling: String) = runBlocking {
        withTimeout(60_000) {
            val place = Place()
            var holding = true
            val gate = Gate { _, step -> holding && step == "before rename to a.txt" }
            try {
                FileSystems.register(Storage(place.root, true, gate))
                val both = object : JobKind {
                    override val kind = "either"
                    private fun of(spec: JSONObject) = if (spec.has("dest") && spec.has("sources")) TransferJob else ExtractJob
                    override suspend fun run(spec: JSONObject, ctx: JobContext) = of(spec).run(spec, ctx)
                    override fun onEnded(id: String) { TransferJob.onEnded(id); ExtractJob.onEnded(id) }
                }
                val queue = queue(place.journal, both, patience = 0)
                val first = queue.submit(both.kind, "First", transfer(place, move = true))
                while (gate.held == null) delay(1)
                holding = false
                val cancel = queue.cancel(first)
                queue.await(first) { it.current == "Waiting for storage to answer. Other jobs can start." }
                if (emptied) Files.delete(place.out.resolve("a.txt"))

                val source = Files.write(Files.createDirectory(place.root.resolve("two")).resolve(spelling), other)
                val answers = launch { queue.jobs.collect { all -> all.forEach { it.question?.answer?.complete(ConflictDecision(ConflictChoice.REPLACE)) } } }
                val second = queue.submit(both.kind, "Second",
                    if (secondKind == "transfer") transfer(place, move).put("sources", JSONArray().put(source.loc().toJson()))
                    else ExtractJob.spec(place.zip("second.zip", other).loc(), null, place.out.loc(), null, null))
                val next = queue.await(second) { it.status.finished }
                answers.cancel()
                gate.open()
                assertEquals(CancelStatus.CANCELLED, cancel.first { it != CancelStatus.CANCELLING })

                val where = "$secondKind, move: $move, emptied: $emptied, $spelling: ${next.results}"
                assertArrayEquals(where, content, Files.readAllBytes(place.out.resolve("a.txt")))
                assertTrue(where, Files.exists(source))
                assertTrue(where, next.results.any { it.outcome == ItemOutcome.FAILED && "Another job is still moving an item to this name" in it.message.orEmpty() })
                for (file in place.unfinished()) assertTrue("$where: $file is not named", listOf(next).names(file))
            } finally {
                gate.open() // or a failed check would leave the first job waiting
            }
        }
    }

    @Test fun noJobTakesANameThatAHangingMoveHasReserved() {
        for (emptied in listOf(false, true)) {
            for (move in listOf(false, true)) heldRename("transfer", move, emptied, "a.txt")
            heldRename("extract", false, emptied, "a.txt")
        }
        // On shared storage this is the same name.
        heldRename("transfer", true, true, "A.TXT")
    }

    /** Storage on which a Replace must put the original back: the source looks edited while the original is away. */
    private fun rollbackStorage(place: Place, gate: Gate, exclusive: Boolean) = object : Storage(place.root, false, gate, exclusive) {
        override fun stat(location: Location) = super.stat(location).let { entry ->
            val away = location == place.source.loc() && place.out.toFile().list()!!.any { it.startsWith(".fx-backup-") }
            if (away) entry.copy(modified = entry.modified!! + 5000) else entry
        }
    }

    /**
     * Ends the app at step [first] of a Replace that rolls back, and again at step [second] of the
     * recovery. The app then starts once more. Returns how often the app was ended: a run can have fewer steps.
     */
    private fun killedReplace(exclusive: Boolean, first: Int, second: Int, seen: MutableSet<String>): Int = runBlocking {
        withTimeout(60_000) {
            var kills = 0
            val place = Place()
            val target = Files.write(place.out.resolve("a.txt"), other)
            var journal = place.journal
            var id: String? = null
            var where = "exclusive $exclusive"
            fun safe() {
                assertArrayEquals("$where: the source changed", content, Files.readAllBytes(place.source))
                val names = place.out.toFile().list()!!.filter { it == "a.txt" || it.startsWith(".fx-backup-") }
                assertTrue("$where: the original is gone, left: $names",
                    names.any { Files.readAllBytes(place.out.resolve(it)).contentEquals(other) })
            }
            for (stop in listOf(first, second, null)) {
                val gate = Gate { count, _ -> count == stop }
                FileSystems.register(rollbackStorage(place, gate, exclusive))
                val exited = CountDownLatch(1)
                val kind = object : JobKind by TransferJob {
                    override suspend fun run(spec: JSONObject, ctx: JobContext) =
                        try { TransferJob.run(spec, ctx) } finally { exited.countDown() }
                }
                val queue = queue(journal, kind)
                val answers = launch {
                    queue.jobs.collect { all -> all.forEach { it.question?.answer?.complete(ConflictDecision(ConflictChoice.REPLACE)) } }
                }
                val job = id ?: queue.submit(kind.kind, "Job", transfer(place, move = false)).also { id = it }
                while (stop != null && gate.held == null && exited.count > 0) delay(1)
                val held = gate.held
                if (held != null) {
                    kills++
                    where += ", killed $held"
                    seen.add(held)
                    safe()
                    val saved = File(place.journal.path + "-$where".hashCode()).also { journal.copyRecursively(it) }
                    gate.killed = true
                    gate.open()
                    assertTrue(exited.await(30, TimeUnit.SECONDS))
                    journal = saved
                } else {
                    val done = queue.await(job) { it.status.finished }
                    safe()
                    assertEquals("$where: ${done.results}", ItemOutcome.FAILED, done.results.single().outcome)
                    val hidden = place.out.toFile().list()!!.filter { it.startsWith(".fx") }
                    for (file in hidden) assertTrue("$where: $file is not named in ${done.results}", listOf(done).names(file))
                    // Without an exclusive rename an unfinished copy can hold the name. Then only the user can decide.
                    if (exclusive) {
                        assertArrayEquals("$where: ${done.results}", other, Files.readAllBytes(target))
                        assertEquals(where, emptyList<String>(), hidden.filter { it.startsWith(".fx-backup-") })
                    }
                }
                answers.cancel()
                if (held == null) break
            }
            kills
        }
    }

    private fun killReplaceEverywhere(exclusive: Boolean) {
        val seen = HashSet<String>()
        var first = 0
        do {
            first++
            var second = 1
            var kills: Int
            do kills = killedReplace(exclusive, first, second++, seen) while (kills == 2)
        } while (kills > 0)
        val restore = if (exclusive) "rename to a.txt" else "create a.txt"
        for (step in listOf("before rename to .fx-backup-", "after rename to .fx-backup-", "before $restore", "after $restore"))
            assertTrue("$first $seen", seen.any { step in it })
    }

    @Test fun aReplaceKilledTwiceWhileItRollsBackPutsTheOriginalBack() = killReplaceEverywhere(exclusive = true)
    @Test fun aReplaceKilledTwiceNeverLosesTheOriginalWhereFilesAreCopied() = killReplaceEverywhere(exclusive = false)

    /**
     * The app ends at step [killAt] of a Replace. After the restart, look number [look] at a file in the
     * destination fails, and with [onwards] every later one too. Returns whether the app was ended and
     * whether there were that many looks.
     */
    private fun resumedOffline(exclusive: Boolean, killAt: Int, look: Int, onwards: Boolean, phases: MutableSet<String>, direct: Boolean = false): Pair<Boolean, Boolean> = runBlocking {
        withTimeout(60_000) {
            val place = Place()
            if (!direct) Files.write(place.out.resolve("a.txt"), other)
            val gate = Gate { count, _ -> count == killAt }
            FileSystems.register(if (direct) Storage(place.root, true, gate, exclusive) else rollbackStorage(place, gate, exclusive))
            val exited = CountDownLatch(1)
            val kind = object : JobKind by TransferJob {
                override suspend fun run(spec: JSONObject, ctx: JobContext) = try { TransferJob.run(spec, ctx) } finally { exited.countDown() }
            }
            val queue = queue(place.journal, kind)
            val answers = launch {
                queue.jobs.collect { all -> all.forEach { it.question?.answer?.complete(ConflictDecision(ConflictChoice.REPLACE)) } }
            }
            val id = queue.submit(kind.kind, "Job", transfer(place, move = direct))
            while (gate.held == null && exited.count > 0) delay(1)
            answers.cancel()
            if (gate.held == null) return@withTimeout false to false
            val saved = place.savedJobs()
            gate.killed = true
            gate.open()
            assertTrue(exited.await(30, TimeUnit.SECONDS))

            val looks = AtomicInteger()
            FileSystems.register(object : Storage(place.root, direct, Gate { _, _ -> false }, exclusive) {
                override fun stat(location: Location): Entry {
                    if (File((location as Location.Local).path).parentFile == place.out.toFile()) {
                        val n = looks.incrementAndGet()
                        if (n == look || (onwards && n > look)) throw FsException(FsError.DISCONNECTED, "Connection lost")
                    }
                    return super.stat(location)
                }
            })
            val spy = object : JobKind by TransferJob {
                override suspend fun run(spec: JSONObject, ctx: JobContext) {
                    ctx.state.optJSONObject("item0")?.optString("phase")?.let(phases::add)
                    TransferJob.run(spec, ctx)
                }
            }
            val resumed = queue(saved, spy)
            val again = launch {
                resumed.jobs.collect { all -> all.forEach { it.question?.answer?.complete(ConflictDecision(ConflictChoice.REPLACE)) } }
            }
            val done = resumed.await(id) { it.status.finished }
            again.cancel()
            val where = "exclusive $exclusive, killed ${gate.held}, look $look failed, onwards: $onwards"
            for (file in place.unfinished()) assertTrue("$where: $file is not named in ${done.results}", listOf(done).names(file))
            if (!Files.exists(place.source)) for (result in done.results.filter { it.outcome == ItemOutcome.FAILED }) {
                val message = result.message.orEmpty()
                assertTrue("$where: $message", "Source kept" !in message && "a.txt" in message && "before you delete" in message)
            }
            true to (looks.get() >= look)
        }
    }

    /** The rename may have happened. Then the file at the new place is the only one. */
    @Test fun aDirectMoveResumedWithoutAConnectionDoesNotCallTheSourceKept() {
        for (exclusive in listOf(true, false)) for (onwards in listOf(true, false)) {
            val phases = HashSet<String>()
            var killAt = 0
            do {
                killAt++
                var look = 1
                var ran: Pair<Boolean, Boolean>
                do ran = resumedOffline(exclusive, killAt, look++, onwards, phases, direct = true) while (ran.second)
            } while (ran.first)
            assertTrue("$phases", "moving" in phases && killAt > 2)
        }
    }

    /** The resumed job fails before it looks at its items, with an error that names the files or doesn't. */
    @Test fun aResumedJobThatFailsAtOnceNamesWhatItLeft() {
        for (case in cases) for (named in listOf(false, true)) {
            var killAt = 0
            do {
                killAt++
                val ran = runBlocking {
                    withTimeout(60_000) {
                        val place = Place()
                        val gate = Gate { count, _ -> count == killAt }
                        FileSystems.register(Storage(place.root, case.direct, gate))
                        val exited = CountDownLatch(1)
                        val kind = object : JobKind by case.kind {
                            override suspend fun run(spec: JSONObject, ctx: JobContext) = try { case.kind.run(spec, ctx) } finally { exited.countDown() }
                        }
                        val id = queue(place.journal, kind).let { queue ->
                            queue.submit(kind.kind, "Job", case.spec(place)).also { while (gate.held == null && exited.count > 0) delay(1) }
                        }
                        if (gate.held == null) return@withTimeout false
                        val saved = place.savedJobs()
                        gate.killed = true
                        gate.open()
                        assertTrue(exited.await(30, TimeUnit.SECONDS))
                        FileSystems.register(Storage(place.root, case.direct, Gate { _, _ -> false }))
                        val left = place.unfinished()
                        val error = "Provider failed" + if (named) ". Check ${left.joinToString()}" else ""
                        val done = queue(saved, object : JobKind by case.kind {
                            override suspend fun run(spec: JSONObject, ctx: JobContext) = throw FsException(FsError.IO, error)
                        }).await(id) { it.status.finished }
                        val where = "${case.name}, killed ${gate.held}, named: $named"
                        val told = done.error.orEmpty()
                        assertEquals(where, JobStatus.FAILED, done.status)
                        assertTrue("$where: $told", told.startsWith(error))
                        // Never as a result, which the job's checkpoint would not match.
                        assertTrue("$where: ${done.results}", done.results.none { it.outcome == ItemOutcome.FAILED })
                        for (file in left) assertTrue("$where: $file is not named in $told", file in told)
                        for (file in left.filter { it.startsWith(".fx-") })
                            assertEquals("$where: $told", 2, told.split(file).size)
                        true
                    }
                }
            } while (ran)
            assertTrue("${case.name} $killAt", killAt > 2)
        }
    }

    /** Ends the queues that [round] made. Their threads would otherwise stay until the end of the test. */
    private fun <T> withQueues(round: suspend () -> T): T {
        val before = owners.size
        try {
            return runBlocking { withTimeout(60_000) { round() } }
        } finally {
            val ended = owners.drop(before)
            ended.forEach { it.shutdown() }
            ended.forEach { assertTrue(it.awaitTermination(30, TimeUnit.SECONDS)) }
            owners.removeAll(ended)
        }
    }

    /** The app ended at a step of a job. [saved] is its journal, and [left] the unfinished files. */
    private class Interrupted(val id: String, val place: Place, val saved: File, val left: List<String>, val where: String)

    /** Null when the job has fewer than [killAt] steps. */
    private suspend fun interrupted(case: Case, killAt: Int): Interrupted? {
        val place = Place()
        val gate = Gate { count, _ -> count == killAt }
        FileSystems.register(Storage(place.root, case.direct, gate))
        val exited = CountDownLatch(1)
        val kind = object : JobKind by case.kind {
            override suspend fun run(spec: JSONObject, ctx: JobContext) = try { case.kind.run(spec, ctx) } finally { exited.countDown() }
        }
        val id = queue(place.journal, kind).submit(kind.kind, "Job", case.spec(place))
        while (gate.held == null && exited.count > 0) delay(1)
        if (gate.held == null) return null
        val saved = place.savedJobs()
        gate.killed = true
        gate.open()
        assertTrue(exited.await(30, TimeUnit.SECONDS))
        FileSystems.register(Storage(place.root, case.direct, Gate { _, _ -> false }))
        return Interrupted(id, place, saved, place.unfinished(), "${case.name}, killed ${gate.held}")
    }

    /** Resumes [job] with a worker that fails at once. [write] stands between the queue and its journal. */
    private suspend fun failResumed(case: Case, job: Interrupted, write: (JobRecord, save: () -> Unit) -> Unit): JobSnapshot {
        val owner = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
        owners.add(owner)
        return JobQueue({
            object : JobJournal(job.saved) {
                override fun write(record: JobRecord) = write(record) { super.write(record) }
            }
        }, mapOf(case.kind.kind to object : JobKind by case.kind {
            override suspend fun run(spec: JSONObject, ctx: JobContext) = throw FsException(FsError.IO, "Provider failed")
        }), foreground, { error("No Android context") }, owner).also { it.start() }.await(job.id) { it.status.finished }
    }

    /**
     * The app ends at step [killAt] of a job, the resumed job fails at once, and the app ends again after
     * that queue's journal write number [write]. The next start must be able to go on, or show the names.
     * Returns whether there were that many steps, and that many writes.
     */
    private fun endedWhileFailing(case: Case, killAt: Int, write: Int): Pair<Boolean, Boolean> = withQueues {
        val old = interrupted(case, killAt) ?: return@withQueues false to false
        val ended = File(old.place.root.toFile(), "ended")
        val writes = AtomicInteger()
        failResumed(case, old) { _, save ->
            save()
            if (writes.incrementAndGet() == write) old.saved.copyRecursively(ended)
        }
        if (!ended.exists()) return@withQueues true to false

        val job = queue(ended, case.kind).await(old.id) { it.status.finished || it.status == JobStatus.PAUSED }
        val where = "${old.where}, ended after write $write: ${job.status}, ${job.current}, ${job.error}, ${job.results}"
        assertTrue(where, job.status.finished)
        if (job.status == JobStatus.FAILED) for (file in old.left) assertTrue(where, file in job.error.orEmpty())
        else for (file in old.place.unfinished()) assertTrue("$where: $file is not named", listOf(job).names(file))
        true to true
    }

    /** The storage for the job's record is full when it ends, for one write or for good. */
    @Test fun namesStayInTheErrorWhenTheLastSaveFails() {
        for (case in cases.filter { it.kind === TransferJob }) for (forGood in listOf(false, true)) {
            var killAt = 0
            do {
                killAt++
                val ran = withQueues {
                    val old = interrupted(case, killAt) ?: return@withQueues false
                    var failures = 0
                    val job = failResumed(case, old) { record, save ->
                        if (record.snapshot.status == JobStatus.FAILED && (forGood || failures == 0)) {
                            failures++
                            throw java.io.IOException("No space left")
                        }
                        save()
                    }
                    assertTrue(old.where, failures > 0)
                    val shown = if (forGood) listOf(job) else listOf(job, queue(old.saved, case.kind).await(old.id) { it.status.finished })
                    for (one in shown) for (file in old.left) {
                        assertEquals(old.where, JobStatus.FAILED, one.status)
                        assertTrue("${old.where}, for good: $forGood: $file is not named in ${one.error}", file in one.error.orEmpty())
                    }
                    true
                }
            } while (ran)
            assertTrue("${case.name} $killAt", killAt > 2)
        }
    }

    @Test fun aFailingResumedJobCanEndAtEveryWrite() {
        for (case in cases.filter { it.kind === TransferJob }) {
            var killAt = 0
            var most = 0
            do {
                killAt++
                var write = 1
                var ran: Pair<Boolean, Boolean>
                do ran = endedWhileFailing(case, killAt, write++) while (ran.second)
                most = maxOf(most, write - 2)
            } while (ran.first)
            assertTrue("${case.name}: $killAt steps, $most writes", killAt > 2 && most >= 2)
        }
    }

    @Test fun aReplaceResumedWithoutAConnectionNamesTheHiddenOriginal() {
        for (exclusive in listOf(true, false)) {
            val phases = HashSet<String>()
            for (onwards in listOf(true, false)) {
                var killAt = 0
                do {
                    killAt++
                    var look = 1
                    var ran: Pair<Boolean, Boolean>
                    do ran = resumedOffline(exclusive, killAt, look++, onwards, phases) while (ran.second)
                } while (ran.first)
            }
            for (phase in listOf("writing", "publishing", "restoring")) assertTrue("$phases", phase in phases)
        }
    }

    /** Not only the last part of a path can be spelled differently on shared storage. */
    @Test fun aReservedNameIsKnownInEverySpellingOfItsPath() {
        val path = temp.newFolder("Reserved").path
        ReservedNames.hold("$path/Sub/a.txt") {
            for (other in listOf("Sub/a.txt", "Sub/A.TXT", "sub/a.txt"))
                assertThrows(other, FsException::class.java) { ReservedNames.check("$path/$other") }
            ReservedNames.check("$path/Sub/b.txt")
        }
        ReservedNames.check("$path/Sub/a.txt")
    }

    /**
     * The app ends after the new file is checked and recorded, but before the backup is removed. Then
     * the new file disappears. The app ends once more at step [second] of putting the original back.
     */
    private fun killedAfterCommit(exclusive: Boolean, second: Int): String? = runBlocking {
        withTimeout(60_000) {
            val place = Place()
            val target = Files.write(place.out.resolve("a.txt"), other)
            var journal = place.journal
            var id: String? = null
            var where: String? = "exclusive $exclusive"
            for (run in 0..2) {
                val gate = Gate { count, step -> if (run == 0) step.startsWith("before delete .fx-backup-") else run == 1 && count == second }
                FileSystems.register(Storage(place.root, false, gate, exclusive))
                val exited = CountDownLatch(1)
                val kind = object : JobKind by TransferJob {
                    override suspend fun run(spec: JSONObject, ctx: JobContext) =
                        try { TransferJob.run(spec, ctx) } finally { exited.countDown() }
                }
                val queue = queue(journal, kind)
                val answers = launch {
                    queue.jobs.collect { all -> all.forEach { it.question?.answer?.complete(ConflictDecision(ConflictChoice.REPLACE)) } }
                }
                val job = id ?: queue.submit(kind.kind, "Job", transfer(place, move = false)).also { id = it }
                while (run < 2 && gate.held == null && exited.count > 0) delay(1)
                answers.cancel()
                val held = gate.held
                if (held != null) {
                    where += ", killed $held"
                    val saved = File(place.journal.path + "-$run").also { journal.copyRecursively(it) }
                    gate.killed = true
                    gate.open()
                    assertTrue(exited.await(30, TimeUnit.SECONDS))
                    journal = saved
                    if (run == 0) Files.delete(target)
                } else {
                    val done = queue.await(job) { it.status.finished || it.status == JobStatus.PAUSED }
                    assertEquals("$where: ${done.current}", JobStatus.COMPLETED_WITH_ISSUES, done.status)
                    assertArrayEquals(where, content, Files.readAllBytes(place.source))
                    val left = place.out.toFile().list()!!.toList()
                    assertTrue("$where: the original is gone, left: $left", left.any { Files.readAllBytes(place.out.resolve(it)).contentEquals(other) })
                    for (file in place.unfinished()) assertTrue("$where: $file is not named in ${done.results}", listOf(done).names(file))
                    if (exclusive) assertEquals(where, listOf("a.txt"), left)
                    if (run == 1) return@withTimeout null
                }
            }
            where
        }
    }

    @Test fun aReplaceStoppedAfterItsCommitAndAgainWhileRestoringGoesOn() {
        for (exclusive in listOf(true, false)) {
            val steps = generateSequence(1) { it + 1 }.map { killedAfterCommit(exclusive, it) }.takeWhile { it != null }.toList()
            assertTrue("$steps", steps.any { (if (exclusive) "after rename to a.txt" else "after create a.txt") in it!! })
        }
    }

    /** Stops a direct move at [step] and ends the app, as Android can after a Cancel. Returns the job after the restart. */
    private fun killedMove(place: Place, sources: List<Path>, step: String, refused: Path? = null) = runBlocking {
        withTimeout(60_000) {
            val gate = Gate { _, name -> name == step }
            FileSystems.register(object : Storage(place.root, true, gate) {
                override fun move(location: Location, newParent: Location, newName: String) =
                    if (location == refused?.loc()) throw FsException(FsError.ACCESS_DENIED, "Permission denied: $newName")
                    else super.move(location, newParent, newName)
            })
            val exited = CountDownLatch(1)
            val kind = object : JobKind by TransferJob {
                override suspend fun run(spec: JSONObject, ctx: JobContext) =
                    try { TransferJob.run(spec, ctx) } finally { exited.countDown() }
            }
            val queue = queue(place.journal, kind)
            val id = queue.submit(kind.kind, "Job", transfer(place, move = true)
                .put("sources", JSONArray().apply { sources.forEach { put(it.loc().toJson()) } }))
            while (gate.held == null) delay(1)
            queue.cancel(id)
            queue.await(id) { it.cancelling }
            val saved = place.savedJobs()
            gate.killed = true
            gate.open()
            assertTrue(exited.await(30, TimeUnit.SECONDS))
            queue(saved, TransferJob).await(id) { it.status.finished }
        }
    }

    /** Both files are called a.txt. The failure of the first says nothing about the second one's placeholder. */
    @Test fun aPlaceholderIsNamedAlsoAfterAnotherFileWithItsNameFailed() {
        val place = Place()
        val sources = listOf("one", "two").map { Files.write(Files.createDirectory(place.root.resolve(it)).resolve("a.txt"), content) }
        val job = killedMove(place, sources, "after create a.txt", refused = sources[0])
        assertEquals(listOf("a.txt"), place.unfinished())
        assertTrue(sources.all { Files.exists(it) })
        assertEquals("${job.results}", 2, job.results.size)
        assertEquals("${job.results}", 1, job.results.count { "Check a.txt in " in it.message.orEmpty() })
    }

    /** An empty file at the new place can be the only copy. The result must not call it a placeholder. */
    @Test fun anEmptyFileThatWasMovedIsNotCalledAPlaceholder() {
        val place = Place()
        Files.write(place.source, ByteArray(0))
        val job = killedMove(place, listOf(place.source), "after rename to a.txt")
        assertTrue(!Files.exists(place.source) && Files.size(place.out.resolve("a.txt")) == 0L)
        val message = job.results.single().message.orEmpty()
        assertTrue(message, "Check a.txt in " in message)
        assertTrue(message, message.endsWith("If it is empty, check that the original is still in its old place before you delete it."))
    }

    /** The first job hangs inside the file it is writing under the final name. The second one has other contents. */
    private fun extractAgain(choice: ConflictChoice, kill: Boolean) = runBlocking {
        withTimeout(60_000) {
            val place = Place()
            val gate = Gate { _, step -> step == "inside write a.txt" }
            FileSystems.register(Storage(place.root, false, gate))
            val queue = queue(place.journal, ExtractJob, patience = 0)
            val spec = cases.first().spec(place)
            val first = queue.submit(ExtractJob.kind, "First", spec)
            while (gate.held == null) delay(1)
            val cancel = queue.cancel(first)
            queue.await(first) { it.current == "Waiting for storage to answer. Other jobs can start." }
            assertEquals(listOf("a.txt"), place.unfinished().filterNot { it.startsWith(".fx") })

            val answers = launch { queue.jobs.collect { all -> all.forEach { it.question?.answer?.complete(ConflictDecision(choice)) } } }
            val second = queue.submit(ExtractJob.kind, "Second",
                ExtractJob.spec(place.zip("second.zip", other).loc(), null, place.out.loc(), null, null))
            val next = queue.await(second) { it.status.finished }
            answers.cancel()
            // The first job still writes, so it isn't shown as cancelled.
            assertEquals(CancelStatus.CANCELLING, cancel.value)
            assertTrue(queue.await(first) { true }.cancelling)
            val finished = when (choice) {
                ConflictChoice.KEEP_BOTH -> place.out.resolve("a (1).txt")
                ConflictChoice.REPLACE -> place.out.resolve("a.txt")
                else -> null
            }
            if (finished != null) {
                assertEquals("$choice: ${next.results}", JobStatus.COMPLETED, next.status)
                assertArrayEquals(other, Files.readAllBytes(finished))
            }

            val jobs = if (kill) {
                val saved = place.savedJobs()
                gate.killed = true
                gate.open()
                val restarted = queue(saved, ExtractJob)
                restarted.loaded.first { it }
                restarted.jobs.value
            } else {
                gate.open()
                assertEquals(CancelStatus.CANCELLED, cancel.first { it != CancelStatus.CANCELLING })
                queue.jobs.value
            }
            assertEquals(JobStatus.CANCELLED, jobs.single { it.id == first }.status)
            val where = "$choice, killed: $kill"
            // The first job wakes up last. It must not touch what the second one has finished.
            if (finished != null) assertArrayEquals(where, other, Files.readAllBytes(finished))
            for (file in place.unfinished()) {
                val bytes = Files.readAllBytes(place.out.resolve(file))
                fun startOf(whole: ByteArray) = bytes.isNotEmpty() && bytes.contentEquals(whole.copyOf(bytes.size))
                val owner = when {
                    file.startsWith(".fx-backup-") -> second // only the second job replaces a file
                    startOf(content) -> first
                    startOf(other) -> second
                    else -> error("$where: nobody's file $file")
                }
                val job = jobs.single { it.id == owner }
                assertTrue("$where: ${job.title} doesn't name $file: ${job.results}", listOf(job).names(file))
            }
        }
    }

    @Test fun anExtractThatStillWritesAfterCancelIsNotOverAndLeavesNothingUnnamed() {
        for (choice in listOf(ConflictChoice.SKIP, ConflictChoice.KEEP_BOTH, ConflictChoice.REPLACE)) {
            for (kill in listOf(false, true)) extractAgain(choice, kill)
        }
    }
}
