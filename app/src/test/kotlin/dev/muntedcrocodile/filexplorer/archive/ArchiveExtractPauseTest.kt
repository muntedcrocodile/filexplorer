// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.*
import org.junit.Test
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.random.Random

/** A server drops the idle output stream while extraction is paused. */
class ArchiveExtractPauseTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))
    /** Only "big" is long enough for a pause while it is written. */
    private val members = linkedMapOf(
        "small" to byteArrayOf(1), "big" to Random(1).nextBytes(6 shl 20), "last" to byteArrayOf(2),
    )
    private var answers = listOf(ConflictChoice.REPLACE)
    private val fake: FakeJobContext = FakeJobContext(onConflict = { _, _ ->
        ConflictDecision(answers.first()).also { answers = answers.drop(1) }
    })
    private var hardLinks = true
    /** Which output, counted from 1, loses its connection first. */
    private var dropFrom = 1
    private var cancelled = false
    private var opens = 0
    private var writing = false
    /** Streams from before the last drop fail on their next write. */
    private var connection = 0

    private fun tar(): Path = root.resolve("a.tar").also { path ->
        TarFixtures.write(path) { tar -> members.forEach { (name, data) -> tar.file(name, data) } }
    }

    private fun encryptedZip(): Path = root.resolve("a.zip").also { path ->
        net.lingala.zip4j.io.outputstream.ZipOutputStream(Files.newOutputStream(path), "pw".toCharArray()).use { zip ->
            for ((name, data) in members) {
                zip.putNextEntry(ZipParameters().apply {
                    fileNameInZip = name
                    isEncryptFiles = true
                    encryptionMethod = EncryptionMethod.AES
                })
                zip.write(data)
                zip.closeEntry()
            }
        }
    }

    /** Drops the connection [drops] times while "big" is written, each after a pause of [pauseMs]. */
    private fun extract(
        archive: Path, drops: Int, pauseMs: Long, passwordRef: String? = null, whilePaused: () -> Unit = {},
    ): Throwable? = runBlocking {
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == out.loc()
            override fun capabilities(location: Location) = JavaIoFileSystem.capabilities(location).copy(hardlink = hardLinks)
            override fun openOutput(location: Location): OutputStream {
                opens++
                writing = true
                val opened = connection
                return object : FilterOutputStream(JavaIoFileSystem.openOutput(location)) {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (connection != opened) throw IOException("Broken pipe")
                        out.write(b, off, len)
                    }
                    override fun close() {
                        writing = false
                        super.close()
                    }
                }
            }
        })
        var left = drops
        val ctx = object : JobContext by fake {
            override suspend fun checkpoint() {
                if (cancelled) throw CancellationException("Cancelled")
                if (!writing || left == 0 || opens < dropFrom) return
                left--
                delay(pauseMs)
                whilePaused()
                connection++
            }
        }
        runCatching { ExtractJob.run(ExtractJob.spec(archive.loc(), null, out.loc(), null, passwordRef), ctx) }
            .exceptionOrNull()
    }

    private fun assertExtracted() {
        assertEquals(members.keys, out.toFile().list()!!.toSet())
        for ((name, data) in members) assertArrayEquals(data, Files.readAllBytes(out.resolve(name)))
        val result = fake.results.single()
        assertEquals(ItemOutcome.DONE, result.outcome)
        assertTrue(result.message, result.message.orEmpty().startsWith("3 extracted ("))
        assertEquals(members.values.sumOf { it.size.toLong() }, fake.state.getLong("bytes"))
        assertEquals(3, fake.state.getInt("entries"))
    }

    @Test fun fileDroppedDuringAPauseIsExtractedAgain() {
        assertNull(extract(tar(), drops = 1, pauseMs = 1100))
        assertEquals(4, opens)
        assertExtracted()
    }

    @Test fun everyPauseMayDropTheFile() {
        assertNull(extract(tar(), drops = 2, pauseMs = 1100))
        assertEquals(5, opens)
        assertExtracted()
    }

    @Test fun encryptedArchiveKeepsItsPasswordForTheSecondAttempt() {
        val ref = ArchivePasswords.remember("pw".toCharArray())
        assertNull(extract(encryptedZip(), drops = 1, pauseMs = 1100, passwordRef = ref))
        assertEquals(4, opens)
        assertExtracted()
    }

    @Test fun replacementIsConfirmedOnlyOnce() {
        Files.writeString(out.resolve("big"), "old")
        assertNull(extract(tar(), drops = 1, pauseMs = 1100))
        assertEquals(listOf("big"), fake.conflicts)
        assertExtracted()
    }

    @Test fun aFileThatAppearsDuringThePauseGetsItsOwnQuestion() {
        Files.writeString(out.resolve("big"), "old")
        answers = listOf(ConflictChoice.REPLACE, ConflictChoice.SKIP)
        assertNull(extract(tar(), drops = 1, pauseMs = 1100) {
            val other = Files.writeString(root.resolve("other"), "the user's new file")
            Files.move(other, out.resolve("big"), StandardCopyOption.REPLACE_EXISTING)
        })
        assertEquals(listOf("big", "big"), fake.conflicts)
        assertEquals("the user's new file", Files.readString(out.resolve("big")))
        assertEquals(members.keys, out.toFile().list()!!.toSet())
        assertEquals(2L, fake.state.getLong("bytes"))
        assertEquals("big" to ItemOutcome.SKIPPED, fake.results.first().let { it.name to it.outcome })
    }

    @Test fun cancelAfterThePauseStartsNoSecondAttempt() {
        val failure = extract(tar(), drops = 1, pauseMs = 1100) { cancelled = true }
        assertTrue(failure.toString(), failure is CancellationException)
        assertEquals(2, opens)
        assertEquals(listOf("small"), out.toFile().list()!!.toList())
        assertFalse(fake.state.has("pending"))
    }

    @Test fun copyOfAHardLinkIsMadeAgainAndCountedOnce() {
        hardLinks = false
        dropFrom = 2
        val big = members.getValue("big")
        val archive = root.resolve("links.tar")
        TarArchiveOutputStream(Files.newOutputStream(archive)).use { stream ->
            stream.putArchiveEntry(TarArchiveEntry("big").apply { size = big.size.toLong() })
            stream.write(big)
            stream.closeArchiveEntry()
            stream.putArchiveEntry(TarArchiveEntry("link", TarConstants.LF_LINK).apply { linkName = "big" })
            stream.closeArchiveEntry()
        }
        assertNull(extract(archive, drops = 1, pauseMs = 1100))
        assertEquals(3, opens)
        assertEquals(setOf("big", "link"), out.toFile().list()!!.toSet())
        assertArrayEquals(big, Files.readAllBytes(out.resolve("link")))
        assertEquals(2L * big.size, fake.state.getLong("bytes"))
        assertEquals(ItemOutcome.DONE, fake.results.single().outcome)
    }

    @Test fun fileDroppedWithoutAPauseIsReportedAndTheRestExtracted() {
        assertNull(extract(tar(), drops = 1, pauseMs = 0))
        assertEquals(3, opens)
        assertEquals(setOf("small", "last"), out.toFile().list()!!.toSet())
        val failed = fake.results.first()
        assertEquals("big", failed.name)
        assertEquals(ItemOutcome.FAILED, failed.outcome)
    }

    @Test fun changedPartialFileIsKeptAndNotRetried() {
        val failure = extract(tar(), drops = 1, pauseMs = 1100) {
            val stage = out.toFile().listFiles()!!.single { it.name.startsWith(".fxpart-") }
            // Made first, so that it can't get the inode of the partial file.
            val other = Files.writeString(root.resolve("other"), "someone else's")
            Files.move(other, stage.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        assertEquals("Broken pipe", failure?.message)
        assertEquals(2, opens)
        assertEquals("someone else's",
            out.toFile().listFiles()!!.single { it.name.startsWith(".fxpart-") }.readText())
        assertFalse(Files.exists(out.resolve("big")))
    }
}
