// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.remote.SignInGivenUp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.UUID
import kotlin.random.Random

/** A server drops the source's idle stream while archive creation is paused. */
class ArchiveCreatePauseTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))
    private val bytes = Random(1).nextBytes(1 shl 20)
    private var opens = 0
    /** Streams from before the last drop fail on their next read. */
    private var connection = 0
    private var read = 0
    private var breaks = true
    private var cancelled = false
    private val fake = FakeJobContext()

    /** Drops the connection [drops] times, each after the first bytes of a stream, for [pauseMs]. */
    private fun create(drops: Int, pauseMs: Long, before: List<Location> = emptyList(), whilePaused: () -> Unit = {}): Throwable? = runBlocking {
        val file = Files.write(root.resolve("source"), bytes)
        val source = Location.Remote(UUID.randomUUID().toString(), file.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == source
            override fun openInput(location: Location, offset: Long): InputStream {
                opens++
                read = 0
                val opened = connection
                val input = FakeProviderFileSystem.openInput(location, offset)
                return object : InputStream() {
                    override fun read(): Int = throw UnsupportedOperationException()
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (connection != opened) throw IOException("Connection reset")
                        return input.read(b, off, len).also { read += it }
                    }
                    override fun close() = input.close()
                }
            }
        })
        var left = drops
        val ctx = object : JobContext by fake {
            override suspend fun checkpoint() {
                if (cancelled) throw CancellationException("Cancelled")
                if (read == 0 || left == 0) return
                left--
                read = 0 // One drop per stream: the copy has several checkpoints between two reads.
                delay(pauseMs)
                whilePaused()
                if (breaks) connection++
            }
        }
        runCatching { CreateJob.run(CreateJob.spec(before + source, out.loc(), "a.zip", ArchiveFormat.ZIP, null), ctx) }
            .exceptionOrNull()
    }

    private fun assertCreated() {
        assertEquals(listOf("a.zip"), out.toFile().list()!!.toList())
        assertArrayEquals(bytes, ArchiveFileSystem.openInput(Location.Archive(out.resolve("a.zip").loc(), "source"))
            .use { it.readBytes() })
        assertEquals(ItemOutcome.DONE, fake.results.single().outcome)
    }

    @Test fun cancelStopsATarInsideAFile() = runBlocking {
        val file = Files.write(root.resolve("source"), bytes)
        val source = Location.Remote(UUID.randomUUID().toString(), file.toString())
        var reads = 0
        var afterRead = {}
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == source
            override fun openInput(location: Location, offset: Long): InputStream =
                object : java.io.FilterInputStream(FakeProviderFileSystem.openInput(location, offset)) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        reads++
                        return super.read(b, off, minOf(len, 1024)).also { afterRead() }
                    }
                }
        })
        val job = launch(kotlinx.coroutines.Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            CreateJob.run(CreateJob.spec(listOf(source), out.loc(), "a.tar", ArchiveFormat.TAR, null), fake)
        }
        afterRead = { if (reads == 3) job.cancel() }
        job.join()
        assertEquals(3, reads)
        assertEquals(emptyList<String>(), out.toFile().list()!!.toList())
        assertTrue(Files.exists(file))
    }

    @Test fun aSignInThatWasGivenUpPausesInsteadOfLeavingTheFileOut() = runBlocking {
        val file = Files.write(root.resolve("source"), bytes)
        val source = Location.Remote(UUID.randomUUID().toString(), file.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == source
            override fun openInput(location: Location, offset: Long): InputStream {
                if (++opens == 1) throw SignInGivenUp("Sign-in was cancelled", cancelled = true).toError()
                return FakeProviderFileSystem.openInput(location, offset)
            }
        })
        val spec = CreateJob.spec(listOf(source), out.loc(), "a.zip", ArchiveFormat.ZIP, null)
        val pause = runCatching { CreateJob.run(spec, fake) }.exceptionOrNull()
        assertTrue("$pause", pause?.cause is SignInGivenUp)
        assertTrue(fake.results.isEmpty())
        assertTrue(out.toFile().list()!!.isEmpty())
        CreateJob.run(spec, fake)
        assertCreated()
    }

    /** A file stored before the one whose stream breaks. Only its [failing]th opening fails. */
    private fun other(failing: Int): Location {
        val file = Location.Remote(UUID.randomUUID().toString(), Files.writeString(root.resolve("other"), "other").toString())
        var opened = 0
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == file
            override fun openInput(location: Location, offset: Long): InputStream {
                if (++opened == failing) throw FsException(FsError.ACCESS_DENIED, "Not allowed")
                return FakeProviderFileSystem.openInput(location, offset)
            }
        })
        return file
    }

    @Test fun whatTheFirstAttemptLeftOutStaysOut() {
        assertNull(create(drops = 1, pauseMs = 1100, before = listOf(other(failing = 1))))
        assertEquals(listOf("source"), ArchiveFileSystem.list(archiveRootOf(out.resolve("a.zip").loc())).entries.map { it.name })
        assertEquals(listOf("other" to ItemOutcome.FAILED), fake.results.dropLast(1).map { it.name to it.outcome })
        assertTrue(fake.results.last().message, fake.results.last().message.orEmpty().startsWith("1 items"))
    }

    @Test fun aFileThatTheFirstAttemptStoredIsNotLeftOutLater() {
        assertEquals("Not allowed", create(drops = 1, pauseMs = 1100, before = listOf(other(failing = 2)))?.message)
        assertTrue(out.toFile().list()!!.isEmpty())
        assertTrue(fake.results.toString(), fake.results.isEmpty())
    }

    @Test fun sourceDroppedDuringAPauseIsReadAgain() {
        assertNull(create(drops = 1, pauseMs = 1100))
        assertEquals(2, opens)
        assertCreated()
    }

    @Test fun everyPauseMayDropTheSource() {
        assertNull(create(drops = 2, pauseMs = 1100))
        assertEquals(3, opens)
        assertCreated()
    }

    @Test fun sourceDroppedWithoutAPauseFailsTheJob() {
        assertEquals("Connection reset", create(drops = 1, pauseMs = 0)?.message)
        assertEquals(1, opens)
        assertTrue(out.toFile().list()!!.isEmpty())
    }

    /** Same size, so only the time of the change tells. */
    private fun changeSource() {
        val file = root.resolve("source")
        Files.write(file, Random(2).nextBytes(bytes.size))
        Files.setLastModifiedTime(file, FileTime.fromMillis(1_000_000))
    }

    private fun assertRefused(failure: Throwable?) {
        assertEquals("source was changed or removed while the job was paused. No archive was created. Start again.", failure?.message)
        assertEquals("keep", Files.readString(out.resolve("a.zip")))
        assertEquals(listOf("a.zip"), out.toFile().list()!!.toList())
        assertTrue(fake.results.isEmpty())
        assertFalse(fake.state.has("pending"))
    }

    @Test fun sourceChangedDuringAPauseIsNotArchived() {
        Files.writeString(out.resolve("a.zip"), "keep")
        assertRefused(create(drops = 1, pauseMs = 1100, whilePaused = ::changeSource))
        assertEquals("The changed source is not read again", 1, opens)
    }

    @Test fun sourceRemovedDuringAPauseIsNotLeftOutSilently() {
        Files.writeString(out.resolve("a.zip"), "keep")
        assertRefused(create(drops = 1, pauseMs = 1100) { Files.delete(root.resolve("source")) })
    }

    @Test fun sourceChangedWhileItsStreamStayedOpenIsNotMixed() {
        breaks = false
        Files.writeString(out.resolve("a.zip"), "keep")
        assertRefused(create(drops = 1, pauseMs = 1100, whilePaused = ::changeSource))
    }

    @Test fun cancelAfterThePauseStartsNoSecondAttempt() {
        val failure = create(drops = 1, pauseMs = 1100) { cancelled = true }
        assertTrue(failure.toString(), failure is CancellationException)
        assertEquals(1, opens)
        assertTrue(out.toFile().list()!!.isEmpty())
    }

    @Test fun changedPartialFileIsKeptAndNotRetried() {
        val failure = create(drops = 1, pauseMs = 1100) {
            val stage = out.toFile().listFiles()!!.single()
            // Made first, so that it can't get the inode of the partial file.
            val other = Files.writeString(root.resolve("other"), "someone else's")
            Files.move(other, stage.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        assertEquals("Connection reset", failure?.message)
        assertEquals(1, opens)
        assertEquals("someone else's", out.toFile().listFiles()!!.single().readText())
    }
}
