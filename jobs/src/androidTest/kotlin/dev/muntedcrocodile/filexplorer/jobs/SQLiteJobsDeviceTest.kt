package dev.muntedcrocodile.filexplorer.jobs

import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.io.File
import java.security.MessageDigest

/** Compiled in this slice, NOT executed. Parent owns any later leased Android acceptance. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class SQLiteJobsDeviceTest : InstrumentationTestCase() {
    private fun <T> value(result: Outcome<T>): T = when (result) { is Outcome.Success -> result.value; is Outcome.Failed -> error(result.failure.toString()) }
    private fun location(file: File) = Location.Local(AbsolutePath(file.absolutePath))
    private suspend fun completed(workspace: FileWorkspace, id: JobId): JobSnapshot = withTimeout(15_000) {
        var snapshot: JobSnapshot
        do { delay(10); snapshot = value(workspace.jobs()).single { it.id == id } } while (snapshot.state in setOf(JobState.QUEUED, JobState.RUNNING))
        snapshot
    }
    fun testSQLiteReopensCompletedCreateChecksumAndMoveReceipts() = runBlocking {
        val root = File(instrumentation.targetContext.cacheDir, "jobs-device-${System.nanoTime()}").apply { mkdirs() }
        val backend = LocalStorageBackend(); val registry = BackendRegistry(listOf(backend)); val database = File(root, "jobs.sqlite")
        var engine = DurableJobEngine.open(registry, SQLiteJobJournal(database), JobPolicy(MutationGuarantee.CHECKED))
        var workspace: FileWorkspace = BackendFileWorkspace(registry, engine)
        try {
            val destination = File(root, "destination").apply { mkdir() }
            val create = value(workspace.submit(OperationRequest.Create(location(destination), "empty", CreationKind.EMPTY_FILE)))
            assertEquals(JobState.COMPLETED, completed(workspace, create).state)
            val bytes = ByteArray(180_000) { (it % 251).toByte() }
            val file = File(root, "source").apply { writeBytes(bytes) }
            val source = SourceObject(location(file), value(workspace.inspect(location(file))).evidence)
            val checksum = value(workspace.submit(OperationRequest.Checksum(listOf(source), ChecksumAlgorithm.SHA256)))
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(expected, completed(workspace, checksum).items.single().checksum!!.hex)
            val move = value(workspace.submit(OperationRequest.Move(listOf(source), location(destination))))
            assertEquals(JobState.COMPLETED, completed(workspace, move).state)
            assertFalse(file.exists()); assertTrue(bytes.contentEquals(File(destination, "source").readBytes()))
            engine.shutdown()
            engine = DurableJobEngine.open(registry, SQLiteJobJournal(database))
            workspace = BackendFileWorkspace(registry, engine)
            assertEquals(3, value(workspace.jobs()).size)
            val receipt = value(workspace.jobs()).single { it.id == move }.items.single().checkpoint!!
            assertEquals(expected, receipt.verification!!.digest.hex); assertTrue(receipt.sourceDeletionConfirmed)
        } finally { engine.shutdown(); root.deleteRecursively() }
    }
}
