// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Remote
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Another program edits a file right after the job's last look at its contents. The size stays the
 * same, and the storage reports times in steps of two seconds, so within one step nothing shows.
 */
class LateEditTest {
    private val root = TestEnv.init()
    private val from = Files.createDirectory(root.resolve("from"))
    private val to = Files.createDirectory(root.resolve("to"))
    private val edited = "EDITED"

    init { Remote.init(ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null)) }

    @After fun cleanup() { root.toFile().deleteRecursively() }

    private fun Entry.coarse() = copy(modified = modified?.let { it / STEP * STEP }, changed = null)

    /** Edits [file] once, after the read number [reads] of it. */
    private inner class Editor(val file: Path, val reads: Int) {
        private var seen = 0
        var done = false
        fun reading(path: Path, input: InputStream): InputStream = if (path != file) input else object : FilterInputStream(input) {
            override fun read(b: ByteArray, off: Int, len: Int) = `in`.read(b, off, len)
            override fun close() {
                super.close()
                if (++seen != reads) return
                Files.writeString(file, edited)
                done = true
            }
        }
    }

    private inner class Server(val editor: Editor?) : SftpLikeFs() {
        private fun path(l: Location) = Path.of((l as Location.Remote).path)
        override fun stat(location: Location) = super.stat(location).coarse()
        override fun list(dir: Location) = super.list(dir).let { l -> l.copy(entries = l.entries.map { it.coarse() }) }
        override fun openInput(location: Location, offset: Long) =
            super.openInput(location, offset).let { editor?.reading(path(location), it) ?: it }
        override fun deleteObserved(expected: Entry) {
            // As RemoteFileSystem does for SFTP.
            assertEquals("deleted another version", expected, stat(expected.location))
            delete(expected.location)
        }
    }

    private inner class Card(val editor: Editor?) : TransferTestFs(root) {
        override fun stat(location: Location) = super.stat(location).coarse()
        override fun openInput(location: Location, offset: Long) =
            super.openInput(location, offset).let { editor?.reading(Path.of((location as Location.Local).path), it) ?: it }
        override fun move(location: Location, newParent: Location, newName: String): Location? = null
    }

    private fun spec(sources: List<Location>, dest: Location, move: Boolean = true) = JSONObject()
        .put("sources", JSONArray().apply { sources.forEach { put(it.toJson()) } }).put("dest", dest.toJson()).put("move", move)

    /** Really waits, unlike [FakeJobContext] alone. */
    private fun patient(job: FakeJobContext) = object : JobContext by job {
        override suspend fun waitFor(millis: Long) { job.waitFor(millis); delay(millis) }
    }

    /** Only [waitFor] moves its clocks, so a slow machine changes nothing. */
    private class Clocked(private val job: FakeJobContext) : JobContext by job {
        private var passed = 0L
        override fun nanoTime() = passed * 1_000_000
        override fun currentTimeMillis() = START + passed
        override suspend fun waitFor(millis: Long) { job.waitFor(millis); passed += millis }
        companion object { const val START = 1_700_000_000_000L } // at the beginning of a STEP
    }

    /** Begins just after a new step, so that a job without a wait ends within it. */
    private fun atNewStep() = Thread.sleep(STEP - System.currentTimeMillis() % STEP + 20)

    @Test fun aMoveKeepsASourceThatWasEditedAfterItsLastCheck() {
        for (remote in listOf(true, false)) {
            val file = from.resolve("file-$remote")
            // Read for the copy, then to compare it with the copy before it is removed.
            val editor = Editor(file, reads = 2)
            val fs: FileSystem = if (remote) Server(editor) else Card(editor)
            FileSystems.register(Card(null))
            FileSystems.register(fs)
            atNewStep()
            Files.writeString(file, "source")
            val job = FakeJobContext()
            runBlocking { TransferJob.run(spec(listOf((fs as? Server)?.at(file) ?: file.loc()), to.loc()), patient(job)) }
            assertTrue(editor.done)
            assertTrue("remote: $remote, ${job.results}", Files.exists(file))
            assertEquals(edited, Files.readString(file))
            assertEquals("source", Files.readString(to.resolve(file.fileName)))
            assertEquals("${job.results}", ItemOutcome.FAILED, job.results.last().outcome)
        }
    }

    /** The file being replaced is the job's second source, which only shows by its size and time. */
    @Test fun aFileThatIsAlsoASourceIsNotReplacedAfterAnEdit() {
        for (move in listOf(true, false)) {
            val target = to.resolve("x")
            val editor = Editor(target, reads = 1)
            val one = Server(editor).also(FileSystems::register)
            val two = Server(null).also(FileSystems::register)
            atNewStep()
            val source = Files.writeString(from.resolve("x"), "source")
            Files.writeString(target, "source")
            val job = FakeJobContext()
            val sources = listOf(one.at(source), two.at(target))
            runBlocking { TransferJob.run(spec(sources, one.at(to), move), patient(job)) }
            assertTrue("move: $move, ${job.results}", editor.done)
            val left = to.toFile().listFiles()!!.map { it.readText() }
            assertTrue("move: $move, left $left, ${job.results}", edited in left)
            assertEquals("source", Files.readString(source))
            to.toFile().listFiles()!!.forEach { it.delete() }
        }
    }

    @Test fun onlyAFileThatCouldChangeUnseenIsWaitedFor() {
        fun waits(remote: Boolean, age: Long, move: Boolean = true, files: Int = 1): List<Long> {
            val names = (1..files).map { "$remote-$age-$move-$files-$it" }
            val sources = names.map { Files.writeString(from.resolve(it), "source") }
            sources.forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(Clocked.START - age)) }
            FileSystems.register(Card(null))
            val server = Server(null).also(FileSystems::register)
            val job = FakeJobContext()
            runBlocking { TransferJob.run(spec(sources.map { if (remote) server.at(it) else it.loc() }, to.loc(), move), Clocked(job)) }
            assertTrue("${job.results}", job.results.all { it.outcome == ItemOutcome.DONE })
            assertEquals(!move, sources.all { Files.exists(it) })
            return job.waits
        }
        assertEquals(emptyList<Long>(), waits(remote = false, age = 60_000))
        assertEquals(emptyList<Long>(), waits(remote = false, age = 0, move = false))
        assertEquals(emptyList<Long>(), waits(remote = true, age = 0, move = false))
        // The clock of a server can differ, so the age of its files says nothing. One wait serves the whole job.
        for (waited in listOf(waits(remote = false, age = 0, files = 3), waits(remote = true, age = 60_000, files = 3)))
            assertEquals(listOf(3_000L), waited)
    }

    @Test fun aMoveStoppedWhileItWaitsKeepsTheSourceAndGoesOnLater() {
        val file = Files.writeString(from.resolve("file"), "source")
        val server = Server(null).also(FileSystems::register)
        FileSystems.register(Card(null))
        val job = FakeJobContext()
        val spec = spec(listOf(server.at(file)), to.loc())
        assertThrows(CancellationException::class.java) {
            runBlocking {
                TransferJob.run(spec, object : JobContext by Clocked(job) {
                    override suspend fun waitFor(millis: Long) = throw CancellationException("Stopped")
                })
            }
        }
        assertEquals("source", Files.readString(file))
        assertEquals("source", Files.readString(to.resolve("file")))
        val next = FakeJobContext(recovered = true, state = JSONObject(job.state.toString())).also { it.results.addAll(job.results) }
        runBlocking { TransferJob.run(spec, Clocked(next)) }
        assertEquals(listOf(3_000L), next.waits)
        assertFalse(Files.exists(file))
        assertEquals("source", Files.readString(to.resolve("file")))
    }

    private companion object { const val STEP = 2_000L }
}
