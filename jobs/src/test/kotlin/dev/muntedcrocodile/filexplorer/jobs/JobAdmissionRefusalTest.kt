package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.*

class JobAdmissionRefusalTest {
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private inner class Fixture {
        val root = Files.createTempDirectory("actual-admission-refusal-")
        val disk = DiskBackend(); val source = Files.writeString(root.resolve("source"), "original")
        val input = Files.writeString(root.resolve("input"), "new bytes")
        val journal = FileJobJournal(root.resolve("journal")); var fail = false; var after = false
        val port = object : JobJournal {
            override fun load() = journal.load()
            override fun save(bytes: ByteArray) { if (fail && !after) throw IOException("Before save"); journal.save(bytes); if (fail) throw IOException("After save") }
            override fun close() = journal.close()
        }
        lateinit var engine: DurableJobEngine
        fun location(path: Path) = disk.location(path)
        suspend fun refused() = OperationRequest.ReplaceContent(SourceObject(location(source), disk.inspect(location(source)).ok().evidence), location(input), true)
        suspend fun create(): OperationRequest.Create { val parent = disk.inspect(location(root)).ok(); return OperationRequest.Create(parent.location, "created", CreationKind.EMPTY_FILE, DirectoryBinding(DirectoryIdentity(parent.location, parent.evidence.objectToken!!))) }
        suspend fun close() { engine.shutdown(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private suspend fun fixture(action: suspend (Fixture) -> Unit) { val f = Fixture(); try { f.engine = DurableJobEngine.open(BackendRegistry(listOf(f.disk)), f.port); action(f) } finally { f.close() } }
    @Test fun actualPreRecordRefusalIsBoundToEngineRequestAndOneInvocation() = runBlocking { fixture { f ->
        val request = f.refused(); var token: JobAdmissionRefusal? = null
        withContext(JobAdmissionCapture { token = it }) {
            val result = f.engine.submit(request) as Outcome.Failed; assertEquals(FailureCode.UNSUPPORTED, result.failure.code)
            assertTrue(f.engine.submit(f.create()) is Outcome.Failed)
        }
        val actual = token!!; assertEquals(request, f.engine.inspectAdmissionRefusal(actual).ok().request)
        assertEquals(FailureCode.UNSUPPORTED, f.engine.inspectAdmissionRefusal(actual).ok().code)
        assertTrue(f.engine.inspectAdmissionRefusal(JobAdmissionRefusal()) is Outcome.Failed)
        fixture { other -> assertTrue(other.engine.inspectAdmissionRefusal(actual) is Outcome.Failed) }
        assertTrue(f.engine.jobs().ok().isEmpty()); assertFalse(Files.exists(f.root.resolve("created")))
        assertEquals("original", Files.readString(f.source)); assertEquals("new bytes", Files.readString(f.input))
        f.engine.retireAdmissionRefusal(actual); assertTrue(f.engine.inspectAdmissionRefusal(actual) is Outcome.Failed)
    } }
    @Test fun actualAttemptExposesOnlyConfirmedIdAndRequiresActualEngineMembership() = runBlocking {
        for (failSave in listOf(false, true)) fixture { f ->
            val request = f.create(); f.fail = failSave; var token: JobAdmissionAttempt? = null
            val result = withContext(JobAdmissionCapture(attempted = { token = it }) { fail("A record attempt is not a pre-record refusal") }) { f.engine.submit(request) }
            val actual = token!!; val facts = f.engine.inspectAdmissionAttempt(actual).ok(); assertEquals(request, facts.request)
            if (failSave) { assertTrue(result is Outcome.Failed); assertNull(facts.committedJob) }
            else assertEquals((result as Outcome.Success).value, facts.committedJob)
            assertTrue(f.engine.recognizesAdmissionAttempt(actual, request)); assertTrue(f.engine.inspectAdmissionAttempt(JobAdmissionAttempt()) is Outcome.Failed)
            fixture { other -> assertTrue(other.engine.inspectAdmissionAttempt(actual) is Outcome.Failed) }
            f.engine.retireAdmissionAttempt(actual); assertTrue(f.engine.inspectAdmissionAttempt(actual) is Outcome.Failed)
        }
    }
    @Test fun beforeOrAfterSaveFailureNeverIssuesARefusalEvenWithZeroConfirmedMatches() = runBlocking {
        for (after in listOf(false, true)) fixture { f ->
            val request = f.create(); f.after = after; f.fail = true; var token: JobAdmissionRefusal? = null
            assertTrue(withContext(JobAdmissionCapture { token = it }) { f.engine.submit(request) } is Outcome.Failed)
            assertNull(token); assertTrue(f.engine.inspectCommittedAdmissions(request).ok().ids.isEmpty())
            assertTrue(f.engine.jobs() is Outcome.Failed); assertFalse(Files.exists(f.root.resolve("created")))
            f.engine.shutdown(); if (after) { val reopened = FileJobJournal(f.root.resolve("journal")); try { assertEquals(1, JournalCodec.decode(reopened.load()!!).size) } finally { reopened.close() } }
        }
    }
}
