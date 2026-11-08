package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Facade behavior tests: external backends must fit this seam without UI protocol knowledge. */
class WorkspaceContractTest {
    private val root = Location.Local(AbsolutePath("/fixture"))
    private val evidence = ObjectEvidence("fixture:inode-7", "revision-1")
    private val entry = DirectoryEntry(root, "raw\nname", EntryMetadata(), evidence)
    private fun fixture() = object : StorageBackend by LocalStorageBackend() {
        override val id = "fixture"
        override fun accepts(location: Location) = location == root
        override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = Outcome.Success(entry)
    }
    @Test fun missingAndAmbiguousRoutesNeverChooseAnArbitraryBackend() = runBlocking {
        assertEquals(FailureCode.UNSUPPORTED, (BackendRegistry(emptyList()).resolve(root) as Outcome.Failed).failure.code)
        val second = object : StorageBackend by fixture() { override val id = "fixture-2" }
        val workspace = BackendFileWorkspace(BackendRegistry(listOf(fixture(), second)))
        assertEquals(FailureCode.INVALID_INPUT, (workspace.inspect(root) as Outcome.Failed).failure.code)
    }
    @Test fun rawIdentityAndEvidenceSurviveTheFacade() = runBlocking {
        val result = BackendFileWorkspace(BackendRegistry(listOf(fixture()))).inspect(root) as Outcome.Success
        assertEquals(root, result.value.location)
        assertEquals("raw\nname", result.value.rawName)
        assertEquals(evidence, result.value.evidence)
    }
    @Test fun callbacksApplyBackpressureAndPartialEnumerationIsNotSuccess() = runBlocking {
        val events = mutableListOf<String>()
        val backend = object : StorageBackend by fixture() {
            override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
                emit(ListingEvent.Entries(listOf(entry)))
                events += "after-callback"
                val failure = Failure(FailureCode.DENIED, "Fixture lost access", root)
                emit(ListingEvent.Incomplete(failure))
                return Outcome.Failed(failure)
            }
        }
        val workspace = BackendFileWorkspace(BackendRegistry(listOf(backend)))
        val result = workspace.list(root) {
            if (it is ListingEvent.Entries) { yield(); events += "entries-consumed" }
            else events += "incomplete"
        }
        assertTrue(result is Outcome.Failed)
        assertEquals(listOf("entries-consumed", "after-callback", "incomplete"), events)
    }
    @Test fun returnedReadersAlsoDispatchOffTheCallingThread() = runBlocking {
        val ioThread = AtomicReference<Thread>()
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "storage-contract-io").also { ioThread.set(it) } }.asCoroutineDispatcher().use { io ->
            val backend = object : StorageBackend by fixture() {
                override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> {
                    assertEquals(evidence, expected); assertEquals(4L, offset)
                    return Outcome.Success(object : ContentReader {
                        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            assertSame(ioThread.get(), Thread.currentThread())
                            buffer[offset] = 42
                            return 1
                        }
                        override fun close() = Unit
                    })
                }
            }
            val workspace = BackendFileWorkspace(BackendRegistry(listOf(backend)), io = io)
            (workspace.openRead(root, evidence, 4) as Outcome.Success).value.use { reader ->
                val bytes = ByteArray(5); assertEquals(1, reader.read(bytes, 2, 1)); assertEquals(42, bytes[2].toInt())
            }
        }
    }
    @Test fun cancellationReachesTheBackendAndStopsObservation() = runBlocking {
        val entered = CompletableDeferred<Unit>(); var exited = false
        val backend = object : StorageBackend by fixture() {
            override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
                try { entered.complete(Unit); awaitCancellation() } finally { exited = true }
            }
        }
        val workspace = BackendFileWorkspace(BackendRegistry(listOf(backend)))
        val job = launch { workspace.list(root) { fail("No callback after cancellation") } }
        entered.await(); job.cancelAndJoin(); assertTrue(exited)
    }
    @Test fun absentJobEngineCannotReportWorkingSubmitOrControls() = runBlocking {
        val workspace = BackendFileWorkspace(BackendRegistry(listOf(fixture())))
        assertEquals(FailureCode.UNSUPPORTED, (workspace.submit(OperationRequest.Create(root, "new", CreationKind.EMPTY_FILE)) as Outcome.Failed).failure.code)
        assertTrue(workspace.jobs() is Outcome.Failed)
        assertTrue(workspace.observeJob(JobId("unknown")) { fail("No fabricated snapshot") } is Outcome.Failed)
        assertTrue(workspace.controlJob(JobId("unknown"), JobControl.Cancel) is Outcome.Failed)
    }
    @Test fun identityAndRevisionAreBothRequiredForDestruction() {
        fun rejected(actual: ObjectEvidence, expected: ObjectEvidence, code: FailureCode) {
            try { validateEvidence(actual, expected); fail("Evidence should be rejected") }
            catch (e: StorageFailure) { assertEquals(code, e.failure.code) }
        }
        rejected(evidence.copy(objectToken = "reused-path"), evidence, FailureCode.CHANGED)
        rejected(evidence.copy(revisionToken = "revision-2"), evidence, FailureCode.CHANGED)
        rejected(evidence.copy(objectToken = null), evidence, FailureCode.UNSUPPORTED)
        rejected(evidence.copy(revisionToken = null), evidence.copy(revisionToken = null), FailureCode.UNSUPPORTED)
    }
}
