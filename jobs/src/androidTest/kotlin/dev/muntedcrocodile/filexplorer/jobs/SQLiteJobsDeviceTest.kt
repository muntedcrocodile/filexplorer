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
    fun testDirectLocalOperationsPersistAndNeverFollowDeletedLink() = runBlocking {
        val root = File(instrumentation.targetContext.cacheDir, "jobs-direct-${System.nanoTime()}").apply { mkdirs() }
        val database = File(root, "jobs.sqlite")
        val registry = BackendRegistry(listOf(LocalStorageBackend()))
        var engine = DurableJobEngine.open(registry, SQLiteJobJournal(database), JobPolicy(MutationGuarantee.CHECKED))
        var workspace: FileWorkspace = BackendFileWorkspace(registry, engine)
        try {
            val target = File(root, "target").apply { writeText("retain target bytes") }
            suspend fun source(file: File) = SourceObject(location(file), value(workspace.inspect(location(file))).evidence)
            val mode = value(workspace.submit(OperationRequest.SetMode(source(target), PosixMode(0x180))))
            assertEquals(JobState.COMPLETED, completed(workspace, mode).state)
            assertEquals(PosixMode(0x180), value(workspace.inspect(location(target))).metadata.mode.valueOrNull())
            val metadata = value(workspace.inspect(location(target))).metadata
            val owner = value(workspace.submit(OperationRequest.SetOwner(source(target), metadata.owner.valueOrNull(), metadata.group.valueOrNull())))
            assertEquals(JobState.COMPLETED, completed(workspace, owner).state)
            val link = File(root, "link")
            val createLink = value(workspace.submit(OperationRequest.CreateLink(location(root), link.name, LinkTarget.Symbolic(target.name))))
            assertEquals(JobState.COMPLETED, completed(workspace, createLink).state)
            val destination = File(root, "renamed-link").apply { writeText("prior destination") }
            val rename = value(workspace.submit(OperationRequest.Rename(source(link), destination.name)))
            val conflict = completed(workspace, rename).conflicts.single()
            value(workspace.controlJob(rename, JobControl.Resolve(conflict.id, ConflictResolution.Replace)))
            assertEquals(JobState.COMPLETED, completed(workspace, rename).state)
            val renamed = value(workspace.inspect(location(destination)))
            assertEquals(EntryType.SYMBOLIC_LINK, renamed.metadata.type.valueOrNull())
            val deletion = value(workspace.submit(OperationRequest.Delete(PermanentDeletionConsent(listOf(
                SourceObject(renamed.location, renamed.evidence)), java.time.Instant.now()))))
            assertEquals(JobState.COMPLETED, completed(workspace, deletion).state)
            assertEquals("retain target bytes", target.readText())
            engine.shutdown()
            engine = DurableJobEngine.open(registry, SQLiteJobJournal(database))
            workspace = BackendFileWorkspace(registry, engine)
            for (id in listOf(mode, owner, createLink, rename, deletion)) assertEquals(JobState.COMPLETED, completed(workspace, id).state)
            assertEquals("retain target bytes", target.readText())
        } finally { engine.shutdown(); root.deleteRecursively() }
    }
    fun testCheckedNonAtomicEditorReplaceCopiesBytesWithoutConsumingEditorInput() = runBlocking {
        val root = File(instrumentation.targetContext.cacheDir, "jobs-editor-${System.nanoTime()}").apply { mkdirs() }
        val registry = BackendRegistry(listOf(LocalStorageBackend())); val database = File(root, "jobs.sqlite")
        var engine = DurableJobEngine.open(registry, SQLiteJobJournal(database), JobPolicy(MutationGuarantee.CHECKED))
        var workspace: FileWorkspace = BackendFileWorkspace(registry, engine)
        try {
            val target = File(root, "target").apply { writeText("old") }
            android.system.Os.chmod(target.path, 0x120)
            val bytes = byteArrayOf(0, 1, 42, 10, -1)
            val input = File(root, "editor-input").apply { writeBytes(bytes) }
            val original = SourceObject(location(target), value(workspace.inspect(location(target))).evidence)
            assertTrue(workspace.submit(OperationRequest.ReplaceContent(original, location(input), true)) is Outcome.Failed)
            val id = value(workspace.submit(OperationRequest.ReplaceContent(original, location(input), false)))
            assertEquals(JobState.COMPLETED, completed(workspace, id).state)
            assertTrue(bytes.contentEquals(target.readBytes())); assertTrue(bytes.contentEquals(input.readBytes()))
            assertEquals(PosixMode(0x120), value(workspace.inspect(location(target))).metadata.mode.valueOrNull())
            engine.shutdown()
            engine = DurableJobEngine.open(registry, SQLiteJobJournal(database))
            workspace = BackendFileWorkspace(registry, engine)
            assertEquals(JobState.COMPLETED, completed(workspace, id).state)
            assertTrue(bytes.contentEquals(target.readBytes())); assertTrue(bytes.contentEquals(input.readBytes()))
        } finally { engine.shutdown(); root.deleteRecursively() }
    }
}
