package dev.muntedcrocodile.filexplorer.jobs

import android.test.InstrumentationTestCase
import android.system.Os
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.io.File
import java.time.Instant

/** Compiled only; neither local descriptor/fsync nor SQLite behavior is proved on Android. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class RecursiveJobsDeviceTest : InstrumentationTestCase() {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Recursive operation failed: ${failure.code}") }
    fun testBoundTreeCopyReopenedSQLiteAndExactRecursiveDelete() = runBlocking {
        val root = File(instrumentation.targetContext.cacheDir, "recursive-${System.nanoTime()}").apply { mkdirs() }
        val source = File(root, "tree").apply { mkdirs() }; val sub = File(source, "sub").apply { mkdirs() }
        File(sub, "file").writeText("actual bytes"); Os.symlink("..", File(sub, "cycle").path)
        val target = File(root, "destination").apply { mkdirs() }
        fun loc(file: File) = Location.Local(AbsolutePath(file.absolutePath))
        val registry = BackendRegistry(listOf(LocalStorageBackend()))
        var engine = DurableJobEngine.open(registry, SQLiteJobJournal(File(root, "jobs.sqlite")), JobPolicy(MutationGuarantee.CHECKED))
        var files: FileWorkspace = BackendFileWorkspace(registry, engine)
        suspend fun done(id: JobId): JobSnapshot = withTimeout(15_000) {
            var snapshot: JobSnapshot
            do { delay(10); snapshot = files.jobs().ok().first { it.id == id } } while (snapshot.state in setOf(JobState.QUEUED, JobState.RUNNING))
            snapshot
        }
        try {
            val observed = files.inspect(loc(source)).ok(); val chosen = files.inspect(loc(target)).ok()
            val id = files.submit(OperationRequest.Copy(listOf(SourceObject(observed.location, observed.evidence)), loc(target),
                expectedDestinationDirectory = DirectoryBinding(DirectoryIdentity(chosen.location, chosen.evidence.objectToken!!)))).ok()
            assertEquals(JobState.COMPLETED, done(id).state)
            assertEquals("actual bytes", File(target, "tree/sub/file").readText()); assertEquals("..", Os.readlink(File(target, "tree/sub/cycle").path))
            engine.shutdown(); engine = DurableJobEngine.open(registry, SQLiteJobJournal(File(root, "jobs.sqlite")))
            files = BackendFileWorkspace(registry, engine)
            assertEquals(JobState.COMPLETED, done(id).state)
            // Reopened default policy cannot retroactively choose CHECKED for new work.
            engine.shutdown(); engine = DurableJobEngine.open(registry, SQLiteJobJournal(File(root, "jobs.sqlite")), JobPolicy(MutationGuarantee.CHECKED))
            files = BackendFileWorkspace(registry, engine)
            val fresh = files.inspect(loc(source)).ok()
            val preview = RecursiveDeletePreviewer(files).prepare(listOf(SourceObject(fresh.location, fresh.evidence))).ok()
            val deletion = files.submit(OperationRequest.Delete(PermanentDeletionConsent(preview.roots, Instant.now(), preview.scope))).ok()
            assertEquals(JobState.COMPLETED, done(deletion).state); assertFalse(source.exists())
            assertEquals("actual bytes", File(target, "tree/sub/file").readText())
        } finally { engine.shutdown(); root.deleteRecursively() }
    }
    fun testLocalChosenAnchorSyncAndCheckedOnlyDirectoryAssociationPolicy() = runBlocking {
        val root = File(instrumentation.targetContext.cacheDir, "bound-sync-${System.nanoTime()}").apply { mkdirs() }
        val backend = LocalStorageBackend(); val location = Location.Local(AbsolutePath(root.absolutePath))
        try {
            val observed = backend.inspect(location).ok(); val binding = DirectoryBinding(DirectoryIdentity(location, observed.evidence.objectToken!!))
            assertTrue(backend.create(binding, "conditional", CreationKind.DIRECTORY, MutationGuarantee.CONDITIONAL) is Outcome.Failed)
            assertFalse(File(root, "conditional").exists())
            val created = backend.create(binding, "checked", CreationKind.DIRECTORY, MutationGuarantee.CHECKED).ok()
            assertEquals(MutationGuarantee.CHECKED, created.guarantee)
            val synced = backend.syncDirectory(binding).ok()
            assertEquals(observed.evidence.objectToken, synced.observed!!.evidence.objectToken)
            assertEquals(PublicationDurability.DATA_AND_NAMESPACE_SYNCED, synced.durability)
        } finally { root.deleteRecursively() }
    }
}
