package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant

/** Faults wrap real disk readers; the job, output, writer and reopened journal are real. */
class ObservedReaderContractTest {
    private fun <T> Outcome<T>.ok(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failed -> error("Unexpected ${failure.code}: ${failure.message}")
    }
    private enum class At { SOURCE, READBACK, IMMUTABLE_INPUT }
    private suspend fun scenario(at: At, invalid: (Int) -> Int) {
        val root = Files.createTempDirectory("observed-reader-contract-")
        val user = Files.createDirectory(root.resolve("user"))
        val sourceDir = Files.createDirectory(user.resolve("source"))
        val outputDir = Files.createDirectory(user.resolve("output"))
        val privateDir = Files.createDirectory(root.resolve("private"))
        val disk = ObservedDiskBackend(user)
        val strong = DiskBackend()
        var badReads = 0
        var badReaderCloses = 0
        var lastRequested = 0
        fun faulty(reader: ContentReader) = object : ContentReader {
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                badReads++
                lastRequested = length
                return invalid(length)
            }
            override fun close() { badReaderCloses++; reader.close() }
        }
        val weak = object : StorageBackend by disk {
            override suspend fun openReadObserved(source: ObservedPathSource, offset: Long): Outcome<ContentReader> {
                val result = disk.openReadObserved(source, offset)
                val here = Paths.get((source.location as Location.Local).navigationPath.value)
                val inject = at == At.SOURCE && here.startsWith(sourceDir) || at == At.READBACK && here.startsWith(outputDir)
                return if (inject && result is Outcome.Success) Outcome.Success(faulty(result.value)) else result
            }
        }
        val immutable = object : StorageBackend by strong {
            override fun accepts(location: Location) = location is Location.Local && Paths.get(location.navigationPath.value).startsWith(privateDir)
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> {
                val result = strong.openRead(location, expected, offset)
                return if (at == At.IMMUTABLE_INPUT && result is Outcome.Success) Outcome.Success(faulty(result.value)) else result
            }
        }
        val registry = BackendRegistry(listOf(weak, immutable))
        val journalPath = root.resolve("journal")
        var engine: DurableJobEngine? = null
        try {
            val sourceBytes = if (at == At.READBACK) byteArrayOf() else "actual source bytes".toByteArray()
            val source = Files.write(sourceDir.resolve("file"), sourceBytes)
            val target = outputDir.resolve("file")
            val originalTarget = "original target must remain".toByteArray()
            if (at == At.IMMUTABLE_INPUT) Files.write(target, originalTarget)
            engine = DurableJobEngine.open(registry, FileJobJournal(journalPath))
            val files = BackendFileWorkspace(registry, engine)
            fun observation(path: Path) = disk.entry(disk.location(path)).let { ObservedPathSource(it.location, PathObservation.from(it)) }
            val parent = observation(outputDir).let { ObservedPathDirectory(it.location, it.expected) }
            val chosen = observation(if (at == At.IMMUTABLE_INPUT) target else source)
            val consent = ObservedPathConsent(listOf(chosen), parent, Instant.now())
            val request = if (at == At.IMMUTABLE_INPUT) {
                val input = Files.write(privateDir.resolve("immutable-input"), "new immutable bytes".toByteArray())
                OperationRequest.ReplaceContent(SourceObject(chosen.location, chosen.expected.evidence), strong.location(input), false, consent)
            } else OperationRequest.Copy(listOf(SourceObject(chosen.location, chosen.expected.evidence)), parent.location,
                TransferOptions(CopyVerification.SHA256_READ_BACK, false, false), observedPath = consent)
            val id = files.submit(request).ok()
            val result = withTimeout(10_000) {
                while (true) {
                    val job = files.jobs().ok().single { it.id == id }
                    if (job.state !in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING)) return@withTimeout job
                    delay(2)
                }
                error("unreachable")
            }
            assertEquals("Invalid read count must never establish EOF/completion", JobState.NEEDS_ATTENTION, result.state)
            assertEquals(1, badReads)
            assertEquals(1, badReaderCloses)
            assertTrue(lastRequested > 0)
            assertNull(result.items.single().observedPathResult?.verification)
            assertEquals(0L, result.items.single().observedPathResult?.observedReadBytes ?: 0L)
            assertArrayEquals(sourceBytes, Files.readAllBytes(source))
            if (at == At.IMMUTABLE_INPUT) {
                assertEquals("Invalid prehash must refuse before truncate", 0, disk.writerOpens)
                assertArrayEquals(originalTarget, Files.readAllBytes(target))
            } else assertEquals(0L, Files.size(target))
            engine.shutdown()
            engine = DurableJobEngine.open(registry, FileJobJournal(journalPath))
            assertEquals(JobState.NEEDS_ATTENTION, BackendFileWorkspace(registry, engine).jobs().ok().single().state)
            assertEquals("Reopen must not replay a faulty read/mutation", 1, badReads)
        } finally {
            engine?.shutdown()
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test fun sourceCountContractRefusesBeforeAccountingWritingOrFalseEof() = runBlocking {
        for (bad in listOf<(Int) -> Int>({ -2 }, { 0 }, { it + 1 }, { Int.MAX_VALUE })) scenario(At.SOURCE, bad)
    }
    @Test fun emptyOutputReadbackCannotClaimEofFromInvalidCount() = runBlocking {
        for (bad in listOf<(Int) -> Int>({ -2 }, { 0 }, { it + 1 }, { Int.MAX_VALUE })) scenario(At.READBACK, bad)
    }
    @Test fun immutableInputPrehashContractRefusesBeforeNonAtomicTruncate() = runBlocking {
        for (bad in listOf<(Int) -> Int>({ -2 }, { 0 }, { it + 1 }, { Int.MAX_VALUE })) scenario(At.IMMUTABLE_INPUT, bad)
    }
}
