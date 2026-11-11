package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.security.MessageDigest

class DurableJobsTest {
    private fun <T> value(result: Outcome<T>): T = when (result) { is Outcome.Success -> result.value; is Outcome.Failed -> error(result.failure.toString()) }
    private class Fixture : AutoCloseable {
        val root = Files.createTempDirectory("filexplorer-jobs-")
        val sourceDir = Files.createDirectory(root.resolve("source"))
        val destination = Files.createDirectory(root.resolve("destination"))
        val journalDir = root.resolve("journal")
        val disk = DiskBackend()
        val registry = BackendRegistry(listOf(disk))
        val dest get() = disk.location(destination)
        suspend fun source(name: String = "raw\nfile", bytes: ByteArray = ByteArray(180_000) { (it % 251).toByte() }): SourceObject {
            val location = disk.location(Files.write(sourceDir.resolve(name), bytes))
            return SourceObject(location, (disk.inspect(location) as Outcome.Success).value.evidence)
        }
        suspend fun open(policy: MutationGuarantee = MutationGuarantee.CHECKED) = DurableJobEngine.open(registry, FileJobJournal(journalDir), JobPolicy(policy))
        fun workspace(engine: DurableJobEngine) = BackendFileWorkspace(registry, engine)
        override fun close() { root.toFile().deleteRecursively() }
    }
    private suspend fun snapshot(workspace: FileWorkspace, id: JobId, predicate: (JobSnapshot) -> Boolean): JobSnapshot = withTimeout(10_000) {
        var found: JobSnapshot
        do { delay(5); found = value(workspace.jobs()).single { it.id == id } } while (!predicate(found))
        found
    }
    private suspend fun done(workspace: FileWorkspace, id: JobId) = snapshot(workspace, id) {
        it.state in setOf(JobState.COMPLETED, JobState.CANCELLED, JobState.NEEDS_ATTENTION, JobState.FAILED)
    }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun createChecksumAndReceiptsSurviveActualJournalReopen() = runBlocking {
        Fixture().use { f ->
            var engine = f.open(); var workspace = f.workspace(engine)
            val create = value(workspace.submit(OperationRequest.Create(f.dest, "created", CreationKind.EMPTY_FILE)))
            assertEquals(JobState.COMPLETED, done(workspace, create).state)
            assertTrue(Files.exists(f.destination.resolve("created")))
            val bytes = "external bytes\u0000\n".toByteArray(); val source = f.source(bytes = bytes)
            val checksum = value(workspace.submit(OperationRequest.Checksum(listOf(source), ChecksumAlgorithm.SHA256)))
            assertEquals(sha(bytes), done(workspace, checksum).items.single().checksum!!.hex)
            engine.shutdown()
            engine = f.open(); workspace = f.workspace(engine)
            try {
                assertEquals(2, value(workspace.jobs()).size)
                assertEquals(sha(bytes), value(workspace.jobs()).single { it.id == checksum }.items.single().checksum!!.hex)
                assertEquals(JobState.COMPLETED, done(workspace, create).state)
            } finally { engine.shutdown() }
        }
    }
    @Test fun copyReadsAndPublishesRealBytesWithoutChangingSource() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val bytes = Files.readAllBytes(f.disk.path(source.location))
            val engine = f.open(); val workspace = f.workspace(engine)
            try {
                val id = value(workspace.submit(OperationRequest.Copy(listOf(source), f.dest, TransferOptions(CopyVerification.SHA256_READ_BACK))))
                val result = done(workspace, id)
                assertEquals(JobState.COMPLETED, result.state)
                assertArrayEquals(bytes, Files.readAllBytes(f.destination.resolve("raw\nfile")))
                assertArrayEquals(bytes, Files.readAllBytes(f.disk.path(source.location)))
                val cp = result.items.single().checkpoint!!
                assertEquals(TransferPhase.FINISHED, cp.phase); assertEquals(sha(bytes), cp.verification!!.digest.hex)
                assertEquals(cp.publishedObject, cp.verification!!.destination)
                assertNotEquals(cp.stagingObject!!.location, cp.verification!!.destination.location)
                assertFalse(cp.sourceDeletionConfirmed); assertTrue(result.items.single().metadataLosses.isNotEmpty())
            } finally { engine.shutdown() }
        }
    }
    @Test fun defaultPolicyDoesNotSilentlyPermitCheckedPublication() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val engine = f.open(MutationGuarantee.CONDITIONAL); val workspace = f.workspace(engine)
            try {
                val id = value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
                assertEquals(JobState.NEEDS_ATTENTION, done(workspace, id).state)
                assertTrue(Files.exists(f.disk.path(source.location))); assertEquals(0, f.disk.publications); assertEquals(0, f.disk.deletions)
            } finally { engine.shutdown() }
        }
    }
    @Test fun conflictChoicesBindEvidenceAndNeverSilentlyOverwrite() = runBlocking {
        Fixture().use { f ->
            val source = f.source(bytes = "new".toByteArray())
            val existing = f.destination.resolve("raw\nfile"); Files.writeString(existing, "old")
            val engine = f.open(); val workspace = f.workspace(engine)
            try {
                val id = value(workspace.submit(OperationRequest.Copy(listOf(source), f.dest)))
                val conflict = done(workspace, id).conflicts.single()
                assertEquals("old", Files.readString(existing))
                value(workspace.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.KeepBoth("other"))))
                assertEquals(JobState.COMPLETED, done(workspace, id).state)
                assertEquals("old", Files.readString(existing)); assertEquals("new", Files.readString(f.destination.resolve("other")))
                assertTrue(workspace.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.Replace)) is Outcome.Failed)
                val skipped = value(workspace.submit(OperationRequest.Copy(listOf(source), f.dest)))
                val skipConflict = done(workspace, skipped).conflicts.single()
                value(workspace.controlJob(skipped, JobControl.Resolve(skipConflict.id, ConflictResolution.Skip)))
                assertEquals(ItemState.SKIPPED, done(workspace, skipped).items.single().state)
                val replaced = value(workspace.submit(OperationRequest.Copy(listOf(source), f.dest)))
                val replaceConflict = done(workspace, replaced).conflicts.single()
                value(workspace.controlJob(replaced, JobControl.Resolve(replaceConflict.id, ConflictResolution.Replace)))
                assertEquals(JobState.COMPLETED, done(workspace, replaced).state); assertEquals("new", Files.readString(existing))
            } finally { engine.shutdown() }
        }
    }
    @Test fun pausedCheckpointReopensWithoutRunningAndResumeValidatesRealPrefix() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.disk.beforeRead = { location, offset -> if (location == source.location && offset == 65536L) { entered.complete(Unit); release.await() } }
            var engine = f.open(); var workspace = f.workspace(engine)
            val id = value(workspace.submit(OperationRequest.Copy(listOf(source), f.dest)))
            withTimeout(10_000) { entered.await() }
            val pause = async { value(workspace.controlJob(id, JobControl.Pause)) }
            snapshot(workspace, id) { it.state == JobState.PAUSED }
            release.complete(Unit); pause.await()
            snapshot(workspace, id) { it.items.single().checkpoint!!.retainedBytes >= 65536 }
            engine.shutdown(); f.disk.beforeRead = null
            engine = f.open(); workspace = f.workspace(engine)
            try {
                assertEquals(JobState.PAUSED, value(workspace.jobs()).single().state)
                assertFalse(Files.exists(f.destination.resolve("raw\nfile")))
                value(workspace.controlJob(id, JobControl.Resume))
                assertEquals(JobState.COMPLETED, done(workspace, id).state)
                assertTrue(f.disk.resumedWrites > 0)
                assertArrayEquals(Files.readAllBytes(f.disk.path(source.location)), Files.readAllBytes(f.destination.resolve("raw\nfile")))
            } finally { engine.shutdown() }
        }
    }
    @Test fun runningRecoveryRetainsCompletedItemsAndPersistedCheckedPolicy() = runBlocking {
        Fixture().use { f ->
            val first = f.source("first"); val second = f.source("second")
            val entered = CompletableDeferred<Unit>()
            f.disk.beforeRead = { location, offset -> if (location == second.location && offset == 65536L) { entered.complete(Unit); awaitCancellation() } }
            var engine = f.open(); var workspace = f.workspace(engine)
            val id = value(workspace.submit(OperationRequest.Move(listOf(first, second), f.dest)))
            withTimeout(10_000) { entered.await() }
            assertEquals(ItemState.COMPLETED, value(workspace.jobs()).single().items.first().state)
            engine.shutdown(); f.disk.beforeRead = null
            engine = f.open(MutationGuarantee.CONDITIONAL); workspace = f.workspace(engine)
            try {
                assertEquals(JobState.COMPLETED, done(workspace, id).state)
                assertEquals(2, f.disk.publications); assertEquals(2, f.disk.deletions)
                assertFalse(Files.exists(f.disk.path(first.location))); assertFalse(Files.exists(f.disk.path(second.location)))
                assertTrue(Files.exists(f.destination.resolve("first"))); assertTrue(Files.exists(f.destination.resolve("second")))
            } finally { engine.shutdown() }
        }
    }
    @Test fun changedSourceAndCorruptPartialNeverDeleteOrPublish() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val entered = CompletableDeferred<Unit>()
            f.disk.beforeRead = { location, offset -> if (location == source.location && offset == 65536L) { entered.complete(Unit); awaitCancellation() } }
            var engine = f.open(); var workspace = f.workspace(engine)
            val id = value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
            withTimeout(10_000) { entered.await() }; engine.shutdown(); f.disk.beforeRead = null
            val record = JournalCodec.decode(Files.readAllBytes(f.journalDir.resolve("jobs.bin"))).single()
            val stage = record.items.single().stage!!
            // Corrupt retained bytes externally; real inode/revision and prefix checks reject the stage.
            Files.write(f.disk.path(stage.location), byteArrayOf(99), StandardOpenOption.WRITE)
            engine = f.open(); workspace = f.workspace(engine)
            try {
                assertEquals(JobState.NEEDS_ATTENTION, done(workspace, id).state)
                assertTrue(Files.exists(f.disk.path(source.location))); assertEquals(0, f.disk.deletions); assertEquals(0, f.disk.publications)
            } finally { engine.shutdown() }
        }
    }
    @Test fun moveRevalidatesPublishedBytesAndChangedSourceBeforeDeleting() = runBlocking {
        Fixture().use { f ->
            val source = f.source()
            f.disk.afterPublish = { Files.writeString(f.disk.path(source.location), "external edit") }
            val engine = f.open(); val workspace = f.workspace(engine)
            try {
                val id = value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
                val result = done(workspace, id)
                assertEquals(JobState.NEEDS_ATTENTION, result.state)
                val checkpoint = result.items.single().checkpoint!!
                // An early changed-source check may stop before final destination readback.
                // Any retained verification must identify the final object, never the stage.
                checkpoint.verification?.let { assertEquals(checkpoint.publishedObject, it.destination) }
                assertFalse(checkpoint.sourceDeletionConfirmed)
                assertEquals("external edit", Files.readString(f.disk.path(source.location))); assertEquals(0, f.disk.deletions)
            } finally { engine.shutdown() }
        }
    }
    @Test fun crashAfterPublicationNeverReplaysOrDeletesSourceOnReopen() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val published = CompletableDeferred<Unit>()
            f.disk.afterPublish = { published.complete(Unit); awaitCancellation() }
            var engine = f.open(); var workspace = f.workspace(engine)
            val id = value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
            withTimeout(10_000) { published.await() }; engine.shutdown(); f.disk.afterPublish = null
            engine = f.open(); workspace = f.workspace(engine)
            try {
                assertEquals(JobState.NEEDS_ATTENTION, done(workspace, id).state)
                assertEquals(1, f.disk.publications); assertEquals(0, f.disk.deletions)
                assertTrue(Files.exists(f.disk.path(source.location))); assertTrue(Files.exists(f.destination.resolve("raw\nfile")))
                assertTrue(workspace.controlJob(id, JobControl.Resume) is Outcome.Failed)
            } finally { engine.shutdown() }
        }
    }
    @Test fun weakEvidenceCannotBecomeMoveAuthorityEvenWithCheckedPolicy() = runBlocking {
        Fixture().use { f ->
            f.disk.weakEvidence = true; val source = f.source(); val engine = f.open(); val workspace = f.workspace(engine)
            try {
                val refused = workspace.submit(OperationRequest.Move(listOf(source), f.dest)) as Outcome.Failed
                assertEquals(FailureCode.UNSUPPORTED, refused.failure.code); assertTrue(value(workspace.jobs()).isEmpty())
                assertTrue(Files.exists(f.disk.path(source.location))); assertEquals(0, f.disk.publications); assertEquals(0, f.disk.deletions)
            } finally { engine.shutdown() }
        }
    }
    @Test fun cancelledQueuedAndActiveWorkNeverReportsCompletion() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.disk.beforeRead = { location, offset -> if (location == source.location && offset == 65536L) { entered.complete(Unit); release.await() } }
            val engine = f.open(); val workspace = f.workspace(engine)
            try {
                val active = value(workspace.submit(OperationRequest.Copy(listOf(source), f.dest)))
                withTimeout(10_000) { entered.await() }
                val queued = value(workspace.submit(OperationRequest.Create(f.dest, "cancelled", CreationKind.EMPTY_FILE)))
                value(workspace.controlJob(queued, JobControl.Cancel))
                val cancel = async { value(workspace.controlJob(active, JobControl.Cancel)) }
                snapshot(workspace, active) { it.state == JobState.CANCELLING }
                release.complete(Unit); cancel.await()
                assertEquals(JobState.CANCELLED, done(workspace, active).state); assertEquals(JobState.CANCELLED, done(workspace, queued).state)
                assertFalse(Files.exists(f.destination.resolve("cancelled"))); assertFalse(Files.exists(f.destination.resolve("raw\nfile")))
            } finally { engine.shutdown() }
        }
    }
    @Test fun corruptJournalAndDuplicateOwnerFailClosed() = runBlocking {
        Fixture().use { f ->
            val engine = f.open()
            try {
                try { FileJobJournal(f.journalDir); fail("Second journal owner must fail") } catch (expected: java.nio.channels.OverlappingFileLockException) { }
            } finally { engine.shutdown() }
            Files.write(f.journalDir.resolve("jobs.bin"), ByteArray(100))
            try { f.open(); fail("Corruption must not become an empty queue") } catch (expected: IllegalArgumentException) { }
        }
    }
    @Test fun backendWithoutResumeRetainsAbandonedStageAndRequiresAttentionForIncompleteNamespace() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val entered = CompletableDeferred<Unit>()
            f.disk.beforeRead = { location, offset -> if (location == source.location && offset == 65536L) { entered.complete(Unit); awaitCancellation() } }
            var engine = f.open(); var workspace = f.workspace(engine)
            val id = value(workspace.submit(OperationRequest.Copy(listOf(source), f.dest)))
            withTimeout(10_000) { entered.await() }; engine.shutdown(); f.disk.beforeRead = null
            val before = JournalCodec.decode(Files.readAllBytes(f.journalDir.resolve("jobs.bin"))).single().items.single().stage!!
            f.disk.refuseResume = true
            engine = f.open(); workspace = f.workspace(engine)
            try {
                assertEquals(JobState.NEEDS_ATTENTION, done(workspace, id).state)
                assertArrayEquals(Files.readAllBytes(f.disk.path(source.location)), Files.readAllBytes(f.destination.resolve("raw\nfile")))
                assertTrue(Files.exists(f.disk.path(before.location))); assertEquals(0, f.disk.resumedWrites)
                val after = JournalCodec.decode(Files.readAllBytes(f.journalDir.resolve("jobs.bin"))).single().items.single()
                assertEquals(listOf(before), after.abandoned)
                assertTrue(before.location != after.stage!!.location)
            } finally { engine.shutdown() }
        }
    }
    @Test fun crashAfterSourceDeletionNeverReplaysPathDeletionAgainstReplacement() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val deleted = CompletableDeferred<Unit>()
            f.disk.afterDelete = { deleted.complete(Unit); awaitCancellation() }
            var engine = f.open(); var workspace = f.workspace(engine)
            val id = value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
            withTimeout(10_000) { deleted.await() }; engine.shutdown(); f.disk.afterDelete = null
            Files.writeString(f.disk.path(source.location), "new occupant")
            engine = f.open(); workspace = f.workspace(engine)
            try {
                assertEquals(JobState.NEEDS_ATTENTION, done(workspace, id).state)
                assertEquals("new occupant", Files.readString(f.disk.path(source.location)))
                assertEquals(1, f.disk.deletions); assertEquals(1, f.disk.publications)
            } finally { engine.shutdown() }
        }
    }
    @Test fun corruptFinalPublicationDoesNotAuthorizeMoveDeletion() = runBlocking {
        Fixture().use { f ->
            val source = f.source()
            f.disk.afterPublish = { published -> Files.writeString(f.disk.path(published), "corrupt") }
            val engine = f.open(); val workspace = f.workspace(engine)
            try {
                val id = value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
                assertEquals(JobState.NEEDS_ATTENTION, done(workspace, id).state)
                assertTrue(Files.exists(f.disk.path(source.location))); assertEquals(0, f.disk.deletions)
            } finally { engine.shutdown() }
        }
    }
    @Test fun requestedCopyReadbackRefusesChangedPublishedBytesAfterValidStage() = runBlocking {
        Fixture().use { f ->
            val source = f.source()
            val original = Files.readAllBytes(f.disk.path(source.location))
            f.disk.afterPublish = { published -> Files.writeString(f.disk.path(published), "corrupt final destination") }
            val engine = f.open(); val workspace = f.workspace(engine)
            try {
                val id = value(workspace.submit(OperationRequest.Copy(listOf(source), f.dest, TransferOptions(CopyVerification.SHA256_READ_BACK))))
                val result = done(workspace, id)
                assertEquals(JobState.NEEDS_ATTENTION, result.state)
                assertNotEquals(TransferPhase.FINISHED, result.items.single().checkpoint!!.phase)
                assertArrayEquals(original, Files.readAllBytes(f.disk.path(source.location)))
                assertEquals(0, f.disk.deletions)
            } finally { engine.shutdown() }
        }
    }
    @Test fun publicationIntentMustBeDurableBeforeAnyBackendPublishCall() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val diskJournal = FileJobJournal(f.journalDir)
            val failed = CompletableDeferred<Unit>()
            val journal = object : JobJournal by diskJournal {
                override fun save(bytes: ByteArray) {
                    if (JournalCodec.decode(bytes).any { job -> job.items.any { it.intent == "PUBLISH" } }) {
                        failed.complete(Unit); throw java.io.IOException("Injected durable write failure")
                    }
                    diskJournal.save(bytes)
                }
            }
            val engine = DurableJobEngine.open(f.registry, journal, JobPolicy(MutationGuarantee.CHECKED))
            val workspace = f.workspace(engine)
            value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
            withTimeout(10_000) { failed.await() }
            engine.shutdown()
            assertEquals(0, f.disk.publications); assertEquals(0, f.disk.deletions)
            assertTrue(Files.exists(f.disk.path(source.location)))
            val persisted = JournalCodec.decode(Files.readAllBytes(f.journalDir.resolve("jobs.bin"))).single()
            assertNull(persisted.items.single().intent)
            assertEquals(TransferPhase.VERIFYING, persisted.items.single().snapshot.checkpoint!!.phase)
        }
    }
    @Test fun concurrentSubmissionJournalFailureStopsActiveFileWrites() = runBlocking {
        Fixture().use { f ->
            val source = f.source()
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val readerClosed = CompletableDeferred<Unit>()
            f.disk.beforeRead = { location, offset ->
                if (location == source.location && offset == 0L) { reading.complete(Unit); release.await() }
            }
            f.disk.afterReadClose = { readerClosed.complete(Unit) }
            val diskJournal = FileJobJournal(f.journalDir)
            val failOnce = java.util.concurrent.atomic.AtomicBoolean(true)
            val journal = object : JobJournal by diskJournal {
                override fun save(bytes: ByteArray) {
                    val failingSubmission = JournalCodec.decode(bytes).any {
                        (it.request as? OperationRequest.Create)?.rawName == "unaccepted"
                    }
                    if (failingSubmission && failOnce.compareAndSet(true, false))
                        throw java.io.IOException("Transient failure during concurrent submission")
                    diskJournal.save(bytes)
                }
            }
            val engine = DurableJobEngine.open(f.registry, journal, JobPolicy(MutationGuarantee.CHECKED))
            val workspace = f.workspace(engine)
            try {
                value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
                withTimeout(10_000) { reading.await() }
                assertTrue(workspace.submit(OperationRequest.Create(f.dest, "unaccepted", CreationKind.EMPTY_FILE)) is Outcome.Failed)
                release.complete(Unit)
                withTimeout(10_000) { readerClosed.await() }
                engine.shutdown()
                assertTrue(Files.exists(f.disk.path(source.location)))
                assertFalse(Files.exists(f.destination.resolve("unaccepted")))
                Files.newDirectoryStream(f.destination).use { entries ->
                    for (path in entries) assertEquals("No data writes after journal failure", 0L, Files.size(path))
                }
                assertEquals(0, f.disk.publications)
                assertEquals(0, f.disk.deletions)
            } finally { release.complete(Unit); engine.shutdown() }
        }
    }
    @Test fun conflictAndItsChoiceSurviveReconstructionWithChangedDestinationRejected() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); val existing = f.destination.resolve("raw\nfile")
            Files.writeString(existing, "old")
            var engine = f.open(); var workspace = f.workspace(engine)
            val id = value(workspace.submit(OperationRequest.Copy(listOf(source), f.dest)))
            val conflict = done(workspace, id).conflicts.single()
            engine.shutdown()
            val replacement = f.destination.resolve("replacement"); Files.writeString(replacement, "new occupant")
            Files.move(replacement, existing, StandardCopyOption.REPLACE_EXISTING)
            engine = f.open(); workspace = f.workspace(engine)
            try {
                assertEquals(conflict, value(workspace.jobs()).single().conflicts.single())
                value(workspace.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.Replace)))
                assertEquals(JobState.NEEDS_ATTENTION, done(workspace, id).state)
                assertEquals("new occupant", Files.readString(existing)); assertEquals(0, f.disk.publications)
            } finally { engine.shutdown() }
        }
    }
    @Test fun missingDurabilityAcknowledgementRetainsMoveSourceDespiteCorrectBytes() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); f.disk.confirmDurability = false
            var engine = f.open(); var workspace = f.workspace(engine)
            val id = value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
            val result = done(workspace, id)
            assertEquals(JobState.NEEDS_ATTENTION, result.state)
            assertTrue(Files.exists(f.disk.path(source.location))); assertEquals(0, f.disk.deletions)
            assertArrayEquals(Files.readAllBytes(f.disk.path(source.location)), Files.readAllBytes(f.destination.resolve("raw\nfile")))
            engine.shutdown()
            engine = f.open(); workspace = f.workspace(engine)
            try {
                assertEquals(JobState.NEEDS_ATTENTION, done(workspace, id).state)
                val item = JournalCodec.decode(Files.readAllBytes(f.journalDir.resolve("jobs.bin"))).single().items.single()
                assertEquals(PublicationDurability.NOT_CONFIRMED, item.durability)
                assertNotNull(item.snapshot.checkpoint!!.publishedObject)
                assertEquals(0, f.disk.deletions)
            } finally { engine.shutdown() }
        }
    }
    @Test fun failedPublicationSyncIsAmbiguousAndNeverReplaysOnReopen() = runBlocking {
        Fixture().use { f ->
            val source = f.source(); f.disk.failPublicationSync = true
            var engine = f.open(); var workspace = f.workspace(engine)
            val id = value(workspace.submit(OperationRequest.Move(listOf(source), f.dest)))
            val result = done(workspace, id)
            assertEquals(JobState.NEEDS_ATTENTION, result.state)
            assertEquals(FailureCode.AMBIGUOUS_OUTCOME, result.items.single().failures.last().code)
            assertTrue(Files.exists(f.disk.path(source.location))); assertEquals(0, f.disk.deletions)
            engine.shutdown(); f.disk.failPublicationSync = false
            engine = f.open(); workspace = f.workspace(engine)
            try {
                assertEquals(JobState.NEEDS_ATTENTION, done(workspace, id).state)
                assertEquals(1, f.disk.publications); assertEquals(0, f.disk.deletions)
                assertTrue(Files.exists(f.disk.path(source.location)))
            } finally { engine.shutdown() }
        }
    }
}
