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
        fun step(name: String) {
            if (killed) throw Killed()
            count++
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
            override fun fail(path: String, code: Int): Nothing = throw FsException(FsError.IO, "$path: $code")
            override fun reserve(name: String, directory: Boolean): Reservation {
                val file = File(name)
                return stat(path(createFile(Location.Local(file.parent), file.name))).let { Reservation(it.device!!, it.inode!!, false) }
            }
            override fun writeExclusive(name: String, restore: RollbackMetadata?, write: (Reservation, OutputStream) -> Unit) {
                val created = reserve(name, false)
                openOutput(Location.Local(name)).use { write(created, it) }
                if (restore != null) change("set time", File(name).name) {
                    Files.setLastModifiedTime(Path.of(name), FileTime.fromMillis(restore.modified))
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
        val source: Path = Files.write(root.resolve("a.txt"), content)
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
                if (exited.await(1, TimeUnit.MILLISECONDS)) {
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
