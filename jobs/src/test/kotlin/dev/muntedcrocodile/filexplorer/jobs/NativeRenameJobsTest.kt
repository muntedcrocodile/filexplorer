package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*

/** Real FileWorkspace/job/journal + NIO host backend using the SAME production C no-replace
 * primitive. Not execution of Android Os/PFD or its LocalStorageBackend orchestration. */
class NativeRenameJobsTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Unexpected ${failure.code}") }
    private inner class Fixture {
        val helper = Paths.get(System.getenv("FILEXPLORER_NOREPLACE_HOST") ?: "../storage/build/native-host/rename-noreplace-host").toAbsolutePath()
            .also { require(Files.isExecutable(it)) { "Prepare storage:compileNoReplaceHost before native jobs tests" } }
        val root = Files.createTempDirectory("jobs-native-rename-")
        val files = Files.createDirectory(root.resolve("files"))
        val disk = DiskBackend().apply {
            nativeNoReplaceHelper = helper
        }
        val journal = root.resolve("journal")
        val registry = BackendRegistry(listOf(disk))
        var engine: DurableJobEngine? = null
        val workspace get() = BackendFileWorkspace(registry, engine!!)
        suspend fun open(policy: MutationGuarantee = MutationGuarantee.CHECKED) { engine?.shutdown(); engine = DurableJobEngine.open(registry, FileJobJournal(journal), JobPolicy(policy)) }
        suspend fun source(path: Path) = disk.inspect(disk.location(path)).ok().let { SourceObject(it.location, it.evidence) }
        suspend fun rename(source: SourceObject, name: String) = workspace.submit(OperationRequest.Rename(source, name)).ok()
        suspend fun done(id: JobId): JobSnapshot = withTimeout(10_000) {
            while (true) {
                val snapshot = workspace.jobs().ok().single { it.id == id }
                if (snapshot.state !in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING)) return@withTimeout snapshot
                delay(2)
            }
            error("unreachable")
        }
    }
    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        val f = Fixture(); try { f.open(); withTimeout(20_000) { block(f) } }
        finally { f.engine?.shutdown(); Files.walk(f.root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    @Test fun nativeAbsentRenameMovesExternalBytesAndCompletedReceiptReopensWithoutReplay() = runBlocking { fixture { f ->
        val original = Files.writeString(f.files.resolve("source β🙂"), "actual rename bytes")
        val source = f.source(original); val id = f.rename(source, "renamed β🙂")
        assertEquals(JobState.COMPLETED, f.done(id).state); assertFalse(Files.exists(original))
        assertEquals("actual rename bytes", Files.readString(f.files.resolve("renamed β🙂")))
        f.open(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(1, f.disk.renames)
        val record = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin"))).single()
        assertNotNull((record.request as OperationRequest.Rename).expectedParent)
        assertEquals(source.expected.objectToken, record.items.single().result!!.evidence.objectToken)
        assertEquals(MutationGuarantee.CHECKED, record.guarantee)
    } }
    @Test fun actualKeepBothPreservesPriorDestinationAndRenamesLinkAsLink() = runBlocking { fixture { f ->
        val outside = Files.writeString(f.files.resolve("target"), "target retained")
        val link = Files.createSymbolicLink(f.files.resolve("link"), Paths.get("target"))
        val prior = Files.writeString(f.files.resolve("destination"), "prior destination")
        val id = f.rename(f.source(link), "destination"); val conflict = f.done(id).conflicts.single()
        f.workspace.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.KeepBoth("kept-link"))).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state)
        assertEquals("prior destination", Files.readString(prior)); assertEquals("target retained", Files.readString(outside))
        assertEquals(Paths.get("target"), Files.readSymbolicLink(f.files.resolve("kept-link"))); assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
        f.open(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(1, f.disk.renames)
    } }
    @Test fun arrivalAfterWorkerAbsenceObservationIsARealConflictWithNoOverwrite() = runBlocking { fixture { f ->
        val original = Files.writeString(f.files.resolve("source"), "source")
        val destination = f.files.resolve("arrival")
        f.disk.beforeNoReplace = { assertFalse(Files.exists(destination)); Files.writeString(destination, "late external arrival") }
        val id = f.rename(f.source(original), "arrival")
        val job = f.done(id)
        assertEquals(JobState.NEEDS_ATTENTION, job.state); assertEquals(FailureCode.CONFLICT, job.items.single().failures.last().code)
        assertEquals("source", Files.readString(original)); assertEquals("late external arrival", Files.readString(destination)); assertEquals(0, f.disk.renames)
    } }
    @Test fun sourceReplacementAtBoundaryIsAmbiguousAndRecoveryCannotReplayAgainstNewOccupant() = runBlocking { fixture { f ->
        val original = Files.writeString(f.files.resolve("source"), "original retained")
        val expected = f.source(original)
        f.disk.beforeNoReplace = { Files.move(original, f.files.resolve("original-retained")); Files.writeString(original, "boundary replacement") }
        val id = f.rename(expected, "renamed")
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(FailureCode.AMBIGUOUS_OUTCOME, f.done(id).items.single().failures.last().code)
        Files.writeString(original, "new pathname occupant after mutation")
        f.disk.beforeNoReplace = null; f.open()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(1, f.disk.renames)
        assertEquals("original retained", Files.readString(f.files.resolve("original-retained")))
        assertEquals("boundary replacement", Files.readString(f.files.resolve("renamed")))
        assertEquals("new pathname occupant after mutation", Files.readString(original))
    } }
    @Test fun crashAfterNativeEffectKeepsCompletedOtherJobAndNeverRetriesUnsettledRename() = runBlocking { fixture { f ->
        val first = Files.writeString(f.files.resolve("first"), "completed")
        val completed = f.rename(f.source(first), "completed"); assertEquals(JobState.COMPLETED, f.done(completed).state)
        val second = Files.writeString(f.files.resolve("second"), "interrupted")
        val effected = CompletableDeferred<Unit>()
        f.disk.afterDirect = { if (it == "RENAME") { effected.complete(Unit); awaitCancellation() } }
        val interrupted = f.rename(f.source(second), "interrupted"); effected.await(); f.engine!!.shutdown()
        Files.writeString(second, "new occupant"); f.disk.afterDirect = null; f.open()
        assertEquals(JobState.COMPLETED, f.done(completed).state); assertEquals(JobState.NEEDS_ATTENTION, f.done(interrupted).state)
        assertEquals("new occupant", Files.readString(second)); assertEquals("interrupted", Files.readString(f.files.resolve("interrupted")))
        assertEquals(2, f.disk.renames)
    } }
    @Test fun conditionalPolicyRefusesWithoutCallingPrimitiveOrMovingBytes() = runBlocking { fixture { f ->
        f.open(MutationGuarantee.CONDITIONAL)
        var calls = 0; f.disk.beforeNoReplace = { calls++ }
        val original = Files.writeString(f.files.resolve("source"), "strict")
        val id = f.rename(f.source(original), "refused")
        assertEquals(FailureCode.UNSUPPORTED, f.done(id).items.single().failures.last().code)
        assertEquals(0, calls); assertEquals(0, f.disk.renames); assertEquals("strict", Files.readString(original))
        assertFalse(Files.exists(f.files.resolve("refused")))
    } }
}
