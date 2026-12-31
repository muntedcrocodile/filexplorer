// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path

/** A server closes an idle stream while the job is paused, so the next read or write fails. */
class PausedTransferTest {
    private val root = TestEnv.init()
    private val dest = Files.createDirectory(root.resolve("dest"))
    private val content = "a line of the file\n".repeat(40_000) // more than one buffer
    private val source = Files.writeString(root.resolve("film"), content)
    private var pauseNext = false
    private var closed = false

    @After fun cleanup() { root.toFile().deleteRecursively() }

    /** Pauses once after the stream numbered in [drops] has moved some bytes, and loses the connection. */
    private inner class Server(private val drops: Set<Int>, private val pauses: Boolean = true) : SftpLikeFs() {
        var reads = 0
        var writes = 0
        var onDrop = {}
        private fun moved(number: Int, bytes: Int) {
            if (number !in drops || bytes <= 0) return
            closed = true
            pauseNext = pauses
        }
        private fun live() {
            if (!closed) return
            closed = false
            onDrop()
            throw IOException("Connection reset")
        }
        override fun openInput(location: Location, offset: Long): InputStream {
            val number = ++reads
            return object : FilterInputStream(super.openInput(location, offset)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    live()
                    return super.read(b, off, len).also { moved(number, it) }
                }
            }
        }
        override fun openOutput(location: Location): OutputStream {
            val number = ++writes
            return object : FilterOutputStream(super.openOutput(location)) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    live()
                    out.write(b, off, len)
                    moved(-number, len)
                }
            }
        }
    }

    private fun run(from: Location, to: Location, move: Boolean = false): FakeJobContext {
        val worker = FakeJobContext()
        val job = object : JobContext by worker {
            override suspend fun checkpoint() {
                if (!pauseNext) return
                pauseNext = false
                Thread.sleep(1_100)
            }
        }
        val spec = JSONObject().put("sources", JSONArray().put(from.toJson())).put("dest", to.toJson()).put("move", move)
        runBlocking { TransferJob.run(spec, job) }
        return worker
    }

    private fun names() = Files.list(dest).use { it.toList() }.map { it.fileName.toString() }

    private fun server(vararg drops: Int, pauses: Boolean = true): Server {
        FileSystems.register(TransferTestFs(root))
        return Server(drops.toSet(), pauses).also { FileSystems.register(it) }
    }

    @Test fun aDownloadCutOffByAPauseStartsAgain() {
        val server = server(1)
        val job = run(server.at(source), dest.loc())
        assertEquals(job.results.toString(), ItemOutcome.DONE, job.results.single().outcome)
        assertEquals(2, server.reads)
        assertEquals(content, Files.readString(dest.resolve("film")))
        assertEquals(listOf("film"), names())
    }

    @Test fun aDownloadCutOffWithoutAPauseFails() {
        val server = server(1, pauses = false)
        val job = run(server.at(source), dest.loc())
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertEquals(1, server.reads)
        assertEquals(emptyList<String>(), names())
    }

    @Test fun aFullDownloadDestinationIsNotReportedAsAFullServer() {
        val server = server()
        FileSystems.register(object : TransferTestFs(root) {
            override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? =
                throw IOException("No space left on device")
        })
        val result = run(server.at(source), dest.loc()).results.single()
        assertEquals(ItemOutcome.FAILED, result.outcome)
        assertEquals("There is not enough free space for \"film\". Free up space and try again.", result.message)
        assertEquals(emptyList<String>(), names())
    }

    @Test fun aSecondCutOffIsTheResult() {
        val server = server(1, 2)
        val job = run(server.at(source), dest.loc())
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertEquals(2, server.reads)
        assertEquals(emptyList<String>(), names())
    }

    @Test fun aStageThatIsNoLongerOursIsKeptAndTheCopyIsNotRepeated() {
        val server = server(1)
        server.onDrop = {
            val stage = dest.resolve(names().single())
            Files.move(stage, root.resolve("moved away"))
            Files.writeString(stage, "someone else's")
        }
        val job = run(server.at(source), dest.loc())
        val left = names().single()
        assertTrue(left, left.startsWith(".fx-stage-"))
        assertEquals("someone else's", Files.readString(dest.resolve(left)))
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertTrue(job.results.single().message!!.contains(left))
        assertEquals(1, server.reads)
    }

    @Test fun anUploadCutOffByAPauseIsReportedAndNeverRepeated() {
        val server = server(-1)
        val job = run(source.loc(), server.at(dest))
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertEquals(1, server.writes)
        assertTrue(job.results.single().message!!.contains(names().single()))
    }

    @Test fun theLastCheckOfAMovedSourceSurvivesAPause() {
        val server = server(2) // the first read copies, the second checks the source before it is removed
        val job = run(server.at(source), dest.loc(), move = true)
        assertEquals(job.results.toString(), ItemOutcome.DONE, job.results.last().outcome)
        assertEquals(3, server.reads)
        assertFalse(Files.exists(source))
        assertEquals(content, Files.readString(dest.resolve("film")))
    }
}
