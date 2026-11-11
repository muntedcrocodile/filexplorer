package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.io.*
import java.security.MessageDigest

class RecursiveJobsTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Unexpected ${failure.code}: ${failure.message}") }
    private inner class Fixture : AutoCloseable {
        val root = Files.createTempDirectory("recursive-engine-")
        val source = Files.createDirectory(root.resolve("source"))
        val target = Files.createDirectory(root.resolve("target"))
        val journal = root.resolve("journal")
        val disk = DiskBackend(); val registry = BackendRegistry(listOf(disk))
        var engine: DurableJobEngine? = null
        lateinit var files: FileWorkspace
        fun loc(path: Path) = disk.location(path)
        suspend fun objectAt(path: Path): SourceObject { val location = loc(path); return SourceObject(location, disk.inspect(location).ok().evidence) }
        suspend fun binding(path: Path = target): DirectoryBinding = DirectoryBinding(DirectoryIdentity(loc(path), disk.inspect(loc(path)).ok().evidence.objectToken!!))
        suspend fun open(limits: RecursiveJobLimits = RecursiveJobLimits()) {
            engine?.shutdown(); engine = DurableJobEngine.open(registry, FileJobJournal(journal), JobPolicy(MutationGuarantee.CHECKED, limits)); files = BackendFileWorkspace(registry, engine!!)
        }
        suspend fun done(id: JobId): JobSnapshot = withTimeout(10_000) {
            var snapshot: JobSnapshot
            do { delay(2); snapshot = files.jobs().ok().first { it.id == id } }
            while (snapshot.state in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING))
            snapshot
        }
        override fun close() { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        val f = Fixture(); try { withTimeout(30_000) { f.open(); block(f) } } finally { f.engine?.shutdown(); f.close() }
    }
    @Test fun recursiveCopyPreservesRealBytesRawLinksAndIndependentHardlinkOutputs() = runBlocking { fixture { f ->
        f.disk.supportModified = true
        val tree = Files.createDirectory(f.source.resolve("tree")); val sub = Files.createDirectory(tree.resolve("sub")); Files.createDirectory(tree.resolve("empty"))
        val bytes = ByteArray(180_000) { (it % 251).toByte() }; val file = Files.write(sub.resolve("raw\nβ"), bytes)
        Files.createLink(tree.resolve("hard"), file); Files.createSymbolicLink(sub.resolve("cycle"), Paths.get("..")); Files.createSymbolicLink(tree.resolve("dangling"), Paths.get("missing/../target"))
        val time = FileTime.from(Instant.parse("2020-01-02T03:04:05Z")); Files.setLastModifiedTime(sub, time)
        val id = f.files.submit(OperationRequest.Copy(listOf(f.objectAt(tree)), f.loc(f.target), expectedDestinationDirectory = f.binding())).ok()
        val result = f.done(id); assertEquals(result.items.flatMap { it.failures }.joinToString { it.message }, JobState.COMPLETED, result.state)
        assertArrayEquals(bytes, Files.readAllBytes(f.target.resolve("tree/sub/raw\nβ"))); assertArrayEquals(bytes, Files.readAllBytes(f.target.resolve("tree/hard")))
        assertFalse(Files.isSameFile(f.target.resolve("tree/hard"), f.target.resolve("tree/sub/raw\nβ")))
        assertEquals(Paths.get(".."), Files.readSymbolicLink(f.target.resolve("tree/sub/cycle")))
        assertEquals(Paths.get("missing/../target"), Files.readSymbolicLink(f.target.resolve("tree/dangling")))
        assertTrue(Files.isDirectory(f.target.resolve("tree/empty"))); assertTrue(Files.exists(file))
        assertEquals(time, Files.getLastModifiedTime(f.target.resolve("tree/sub"))); assertTrue(f.disk.directorySyncs >= 3)
        f.open(); assertEquals(JobState.COMPLETED, f.done(id).state)
    } }
    @Test fun requestedRecursiveCopyHashesFinalPublishedLeavesAndPersistsTheirReceipts() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("tree"))
        val sub = Files.createDirectory(tree.resolve("sub"))
        Files.writeString(tree.resolve("first"), "first actual bytes")
        Files.writeString(sub.resolve("second"), "second actual bytes")
        val id = f.files.submit(OperationRequest.Copy(listOf(f.objectAt(tree)), f.loc(f.target),
            options = TransferOptions(CopyVerification.SHA256_READ_BACK), expectedDestinationDirectory = f.binding())).ok()
        fun verify(result: JobSnapshot) {
            assertEquals(JobState.COMPLETED, result.state)
            val leaves = result.items.mapNotNull { it.checkpoint }
            assertEquals(2, leaves.size)
            for (checkpoint in leaves) {
                assertEquals(checkpoint.publishedObject, checkpoint.verification!!.destination)
                assertNotEquals(checkpoint.stagingObject!!.location, checkpoint.verification!!.destination.location)
            }
        }
        verify(f.done(id)); f.open(); verify(f.done(id))
        assertEquals("first actual bytes", Files.readString(f.target.resolve("tree/first")))
        assertEquals("second actual bytes", Files.readString(f.target.resolve("tree/sub/second")))
    } }
    @Test fun directoryMoveUsesFinalRealDirectoryForceAndPerFileReadbackBeforeRemovingTree() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("tree")); val sub = Files.createDirectory(tree.resolve("sub")); Files.createDirectory(tree.resolve("empty"))
        Files.writeString(sub.resolve("file"), "verified external bytes")
        val id = f.files.submit(OperationRequest.Move(listOf(f.objectAt(tree)), f.loc(f.target), expectedDestinationDirectory = f.binding())).ok()
        val result = f.done(id); assertEquals(result.items.flatMap { it.failures }.joinToString { it.message }, JobState.COMPLETED, result.state)
        assertFalse(Files.exists(tree)); assertEquals("verified external bytes", Files.readString(f.target.resolve("tree/sub/file")))
        val leaf = result.items.first { it.checkpoint != null }; assertTrue(leaf.checkpoint!!.sourceDeletionConfirmed); assertNotNull(leaf.checkpoint!!.verification)
        assertTrue(f.disk.directorySyncs >= 3)
        f.open(); assertEquals(JobState.COMPLETED, f.done(id).state)
        val persisted = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin"))).single()
        assertTrue(persisted.items.filter { it.finalDirectory != null }.all { it.finalDirectoryDurability == PublicationDurability.DATA_AND_NAMESPACE_SYNCED })
    } }
    @Test fun completeReadOnlyPreviewRequiresExplicitExactRecursiveConsentAndNeverFollowsLinks() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("tree")); Files.writeString(tree.resolve("file"), "delete")
        val outside = Files.writeString(f.source.resolve("outside"), "retain"); Files.createSymbolicLink(tree.resolve("link"), Paths.get("../outside"))
        val root = f.objectAt(tree); val preview = RecursiveDeletePreviewer(f.files).prepare(listOf(root)).ok()
        assertEquals(3, preview.scope.size); assertTrue(Files.exists(tree)); assertEquals(0, f.disk.deletions)
        val ordinary = f.files.submit(OperationRequest.Delete(PermanentDeletionConsent(listOf(root), Instant.now()))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(ordinary).state); assertTrue(Files.exists(tree))
        val confirmed = f.files.submit(OperationRequest.Delete(PermanentDeletionConsent(preview.roots, Instant.now(), preview.scope))).ok()
        assertEquals(JobState.COMPLETED, f.done(confirmed).state); assertFalse(Files.exists(tree)); assertEquals("retain", Files.readString(outside))
        f.open(); assertEquals(JobState.COMPLETED, f.done(confirmed).state); assertEquals(3, f.disk.deletions)
    } }
    @Test fun staleMissingDuplicateOrUnrelatedRecursiveScopeCannotMintConsent() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("tree")); val leaf = Files.writeString(tree.resolve("file"), "old")
        val preview = RecursiveDeletePreviewer(f.files).prepare(listOf(f.objectAt(tree))).ok()
        val unrelated = f.objectAt(Files.writeString(f.source.resolve("other"), "retain"))
        for (scope in listOf(preview.scope.drop(1), preview.scope + preview.scope.last(), preview.scope + unrelated)) {
            assertTrue(f.files.submit(OperationRequest.Delete(PermanentDeletionConsent(preview.roots, Instant.now(), scope))) is Outcome.Failed)
        }
        Files.writeString(leaf, "changed leaf")
        assertEquals(FailureCode.CHANGED, (f.files.submit(OperationRequest.Delete(PermanentDeletionConsent(preview.roots, Instant.now(), preview.scope))) as Outcome.Failed).failure.code)
        assertTrue(f.files.jobs().ok().isEmpty()); assertTrue(Files.exists(tree)); assertEquals(0, f.disk.deletions)
    } }
    @Test fun wrongChosenParentAndReplacementBeforeSubmissionLeaveQueueAndOutputUntouched() = runBlocking { fixture { f ->
        val source = f.objectAt(Files.writeString(f.source.resolve("file"), "bytes")); val binding = f.binding()
        assertEquals(FailureCode.CHANGED, (f.files.submit(OperationRequest.Copy(listOf(source), f.loc(f.source), expectedDestinationDirectory = binding)) as Outcome.Failed).failure.code)
        Files.move(f.target, f.root.resolve("old-target")); Files.createDirectory(f.target)
        assertEquals(FailureCode.CHANGED, (f.files.submit(OperationRequest.Copy(listOf(source), f.loc(f.target), expectedDestinationDirectory = binding)) as Outcome.Failed).failure.code)
        assertTrue(f.files.jobs().ok().isEmpty()); assertEquals(0, Files.list(f.target).use { it.count() }.toInt())
        Files.delete(f.target); Files.writeString(f.target, "not a directory")
        assertEquals(FailureCode.CHANGED, (f.files.submit(OperationRequest.Copy(listOf(source), f.loc(f.target), expectedDestinationDirectory = binding)) as Outcome.Failed).failure.code)
        Files.delete(f.target); Files.createDirectory(f.target)
        f.disk.weakDirectoryEvidence = true
        assertEquals(FailureCode.UNSUPPORTED, (f.files.submit(OperationRequest.Copy(listOf(source), f.loc(f.target))) as Outcome.Failed).failure.code)
    } }
    @Test fun explicitOwnedChainSurvivesActualJournalReopenAndLegitimateChildRevisionChanges() = runBlocking { fixture { f ->
        val child = Files.createDirectory(f.target.resolve("child")); val source = f.objectAt(Files.write(f.source.resolve("file"), ByteArray(180_000) { 7 }))
        val descendants = mutableListOf(DirectoryIdentity(f.loc(child), f.disk.inspect(f.loc(child)).ok().evidence.objectToken!!))
        val binding = DirectoryBinding(f.binding().anchor, descendants)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.beforeRead = { location, offset -> if (location == source.location && offset == 65536L) { entered.complete(Unit); release.await() } }
        val id = f.files.submit(OperationRequest.Copy(listOf(source), f.loc(child), expectedDestinationDirectory = binding)).ok(); entered.await()
        descendants.clear() // accepted authority owns its chain, never caller's mutable list
        val paused = async { f.files.controlJob(id, JobControl.Pause).ok() }
        while (f.files.jobs().ok().single().state != JobState.PAUSED) delay(1)
        release.complete(Unit); paused.await(); f.engine!!.shutdown(); f.disk.beforeRead = null
        Files.writeString(f.target.resolve("legitimate-unrelated-child"), "changes root revision")
        f.open(); val persisted = f.files.jobs().ok().single().request as OperationRequest.Copy
        assertEquals(f.loc(child), persisted.expectedDestinationDirectory!!.parent.location)
        assertEquals(1, persisted.expectedDestinationDirectory!!.descendants.size)
        f.files.controlJob(id, JobControl.Resume).ok(); assertEquals(JobState.COMPLETED, f.done(id).state)
        assertArrayEquals(ByteArray(180_000) { 7 }, Files.readAllBytes(child.resolve("file")))
    } }
    @Test fun pinnedBeforeAndAfterEffectRelocationNeverWritesIntoReplacementOccupant() = runBlocking { fixture { f ->
        val source = f.objectAt(Files.writeString(f.source.resolve("file"), "retained"))
        var once = false
        f.disk.beforeBoundEffect = { if (!once) { once = true; Files.move(f.target, f.root.resolve("before")); Files.createDirectory(f.target) } }
        val first = f.files.submit(OperationRequest.Copy(listOf(source), f.loc(f.target))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(first).state); assertEquals(0L, Files.list(f.target).use { it.count() })
        f.disk.beforeBoundEffect = null; once = false
        f.disk.afterBoundEffect = { if (!once) { once = true; Files.move(f.target, f.root.resolve("after")); Files.createDirectory(f.target) } }
        val second = f.files.submit(OperationRequest.Copy(listOf(source), f.loc(f.target))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(second).state); assertEquals(0L, Files.list(f.target).use { it.count() })
        assertTrue(Files.list(f.root.resolve("after")).use { it.count() } > 0)
        f.engine!!.shutdown(); f.disk.afterBoundEffect = null; f.open()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(second).state); assertTrue(Files.exists(f.disk.path(source.location))); assertEquals(0, f.disk.deletions)
    } }
    @Test fun missingOrFailedFinalDirectorySyncRetainsSourceAndNeverUsesStaleCreateAck() = runBlocking { fixture { f ->
        for (failure in listOf(false, true)) {
            val tree = Files.createDirectory(f.source.resolve("empty-$failure"))
            f.disk.refuseDirectorySync = !failure; f.disk.failDirectorySync = failure
            val id = f.files.submit(OperationRequest.Move(listOf(f.objectAt(tree)), f.loc(f.target))).ok()
            assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertTrue(Files.exists(tree)); assertTrue(Files.exists(f.target.resolve("empty-$failure")))
            f.open(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        }
        assertEquals(0, f.disk.deletions); assertTrue(f.disk.directorySyncs > 0)
    } }
    @Test fun changedLineageAfterActualDirectoryForceReturnsAmbiguityAndKeepsSource() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("empty")); var once = false
        f.disk.afterBoundEffect = { if (!once && f.disk.directorySyncs > 0) { once = true; Files.move(f.target, f.root.resolve("relocated")); Files.createDirectory(f.target) } }
        val id = f.files.submit(OperationRequest.Move(listOf(f.objectAt(tree)), f.loc(f.target))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertTrue(Files.exists(tree)); assertEquals(0, f.disk.deletions)
        assertEquals(0L, Files.list(f.target).use { it.count() })
    } }
    @Test fun linkCopyPreservesRawTextButMoveRetainsSourceWithoutDurabilityContract() = runBlocking { fixture { f ->
        val link = Files.createSymbolicLink(f.source.resolve("link"), Paths.get("../missing")); val source = f.objectAt(link)
        val id = f.files.submit(OperationRequest.Move(listOf(source), f.loc(f.target))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(Paths.get("../missing"), Files.readSymbolicLink(link)); assertEquals(Paths.get("../missing"), Files.readSymbolicLink(f.target.resolve("link")))
        assertEquals(0, f.disk.deletions)
    } }
    @Test fun actualByteBudgetEnforcesFalseOrUnknownSizesWithoutDeletingSource() = runBlocking { fixture { f ->
        for (unknown in listOf(false, true)) {
            f.disk.unknownSize = unknown; f.disk.sizeOverride = if (unknown) null else 0
            val source = f.objectAt(Files.write(f.source.resolve("file-$unknown"), ByteArray(128)))
            f.open(RecursiveJobLimits(maxBytes = 32))
            val id = f.files.submit(OperationRequest.Move(listOf(source), f.loc(f.target))).ok()
            val result = f.done(id); assertEquals(JobState.NEEDS_ATTENTION, result.state)
            assertTrue(result.items.single().completedBytes <= 32); assertTrue(Files.exists(f.disk.path(source.location))); assertEquals(0, f.disk.deletions)
        }
    } }
    @Test fun crashAfterDirectoryCreationIsAttentionAndNeverReplaysCreate() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("empty")); val created = CompletableDeferred<Unit>()
        f.disk.afterBoundEffect = { created.complete(Unit); awaitCancellation() }
        val id = f.files.submit(OperationRequest.Copy(listOf(f.objectAt(tree)), f.loc(f.target))).ok(); created.await()
        f.engine!!.shutdown(); f.disk.afterBoundEffect = null; f.open()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertTrue(Files.exists(f.target.resolve("empty"))); assertTrue(Files.exists(tree))
        assertEquals(1L, Files.list(f.target).use { it.count() })
    } }
    @Test fun checkedDirectoryAssociationRaceIsDisclosedWhilePostFdReplacementIsAmbiguous() = runBlocking { fixture { f ->
        val binding = f.binding()
        assertEquals(FailureCode.UNSUPPORTED, (f.disk.create(binding, "conditional", CreationKind.DIRECTORY, MutationGuarantee.CONDITIONAL) as Outcome.Failed).failure.code)
        assertFalse(Files.exists(f.target.resolve("conditional")))
        f.disk.afterMkdirBeforeOpen = { location ->
            val path = f.disk.path(location); Files.move(path, f.target.resolve("original-observed")); Files.createDirectory(path)
        }
        val checked = f.disk.create(binding, "association", CreationKind.DIRECTORY, MutationGuarantee.CHECKED).ok()
        assertEquals(MutationGuarantee.CHECKED, checked.guarantee)
        assertEquals(f.disk.inspect(f.loc(f.target.resolve("association"))).ok().evidence.objectToken, checked.observed!!.evidence.objectToken)
        assertNotEquals(f.disk.inspect(f.loc(f.target.resolve("original-observed"))).ok().evidence.objectToken, checked.observed!!.evidence.objectToken)
        f.disk.afterMkdirBeforeOpen = null
        f.disk.afterCreationFd = { location -> val path = f.disk.path(location); Files.move(path, f.target.resolve("held-old")); Files.createDirectory(path) }
        assertEquals(FailureCode.AMBIGUOUS_OUTCOME, (f.disk.create(binding, "after-fd", CreationKind.DIRECTORY, MutationGuarantee.CHECKED) as Outcome.Failed).failure.code)
    } }
    @Test fun successfulButMissingFinalSyncAcknowledgementCannotAuthorizeDirectoryMoveDeletion() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("empty")); f.disk.confirmDirectoryDurability = false
        val id = f.files.submit(OperationRequest.Move(listOf(f.objectAt(tree)), f.loc(f.target))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertTrue(Files.exists(tree)); assertEquals(0, f.disk.deletions)
        assertTrue(f.disk.directorySyncs > 0)
    } }
    @Test fun completedChildrenAndPausedPartialSurviveActualTreeJournalReopen() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("tree")); repeat(3) { Files.write(tree.resolve("file-$it"), ByteArray(150_000) { it.toByte() }) }
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.beforeRead = { location, offset ->
            if (offset == 65536L && f.disk.publications == 1) { entered.complete(Unit); release.await() }
        }
        val id = f.files.submit(OperationRequest.Copy(listOf(f.objectAt(tree)), f.loc(f.target))).ok(); entered.await()
        val paused = async { f.files.controlJob(id, JobControl.Pause).ok() }
        while (f.files.jobs().ok().single().state != JobState.PAUSED) delay(1)
        release.complete(Unit); paused.await(); val before = f.files.jobs().ok().single(); val completed = before.items.filter { it.state == ItemState.COMPLETED }.map { it.id }
        assertEquals(1, completed.size); f.engine!!.shutdown(); f.disk.beforeRead = null; f.open()
        assertEquals(JobState.PAUSED, f.files.jobs().ok().single().state)
        assertTrue(f.files.jobs().ok().single().items.filter { it.state == ItemState.COMPLETED }.all { it.id in completed })
        f.files.controlJob(id, JobControl.Resume).ok(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(3, f.disk.publications)
        repeat(3) { assertArrayEquals(Files.readAllBytes(tree.resolve("file-$it")), Files.readAllBytes(f.target.resolve("tree/file-$it"))) }
    } }
    @Test fun recursiveDeleteCrashPreservesCompletedLeafAndDoesNotReplayUncertainDeletion() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("tree")); repeat(3) { Files.writeString(tree.resolve("file-$it"), "retained or completed") }
        val preview = RecursiveDeletePreviewer(f.files).prepare(listOf(f.objectAt(tree))).ok(); val entered = CompletableDeferred<Unit>()
        f.disk.beforeDelete = { if (f.disk.deletions == 1) { entered.complete(Unit); awaitCancellation() } }
        val id = f.files.submit(OperationRequest.Delete(PermanentDeletionConsent(preview.roots, Instant.now(), preview.scope))).ok(); entered.await()
        f.engine!!.shutdown(); f.disk.beforeDelete = null; f.open()
        val result = f.done(id); assertEquals(JobState.NEEDS_ATTENTION, result.state)
        assertEquals(1, result.items.count { it.state == ItemState.COMPLETED }); assertEquals(1, f.disk.deletions)
        assertEquals(2L, Files.list(tree).use { it.count() }); assertTrue(f.files.controlJob(id, JobControl.Resume) is Outcome.Failed)
    } }
    @Test fun newChildAfterQueueIsNotAdoptedAndNoOutputIsCreated() = runBlocking { fixture { f ->
        val blockFile = f.objectAt(Files.writeString(f.source.resolve("block"), "bytes"))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.beforeRead = { location, _ -> if (location == blockFile.location) { entered.complete(Unit); release.await() } }
        val first = f.files.submit(OperationRequest.Checksum(listOf(blockFile), ChecksumAlgorithm.SHA256)).ok(); entered.await()
        val tree = Files.createDirectory(f.source.resolve("tree")); Files.createFile(tree.resolve("planned"))
        val id = f.files.submit(OperationRequest.Copy(listOf(f.objectAt(tree)), f.loc(f.target))).ok()
        Files.writeString(tree.resolve("unplanned"), "retain")
        release.complete(Unit); f.done(first)
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertFalse(Files.exists(f.target.resolve("tree"))); assertEquals(0, f.disk.deletions)
    } }
    /** Independent frozen v2 wire writer: intentionally does not use the current encoder. */
    private fun legacyV2(): ByteArray {
        val buffer = ByteArrayOutputStream(); val out = DataOutputStream(buffer)
        fun n(v: Int) = out.writeInt(v)
        fun l(v: Long) = out.writeLong(v)
        fun b(v: Boolean) = out.writeBoolean(v)
        fun text(v: String) { n(v.length); v.forEach { out.writeChar(it.code) } }
        fun location(path: String) { n(0); text(path) }
        fun source() { location("/legacy-private/source"); b(true); text("old-object"); b(true); text("old-revision"); n(2); text("NOT_REPORTED"); n(2); text("NOT_REPORTED") }
        fun item(id: String, completed: Boolean) {
            text(id); b(!completed); if (!completed) location("/legacy-private/source")
            b(completed); if (completed) location("/legacy-private/output/created")
            text(if (completed) "COMPLETED" else "PENDING"); l(0); b(false); b(false)
            n(0); n(0); b(false); b(false); b(false); b(false); b(false); n(0); text("NOT_CONFIRMED"); b(false); b(false)
        }
        n(2); n(2)
        text("v2-completed"); n(0); location("/legacy-private/output"); text("created"); text("EMPTY_FILE"); text("CHECKED"); text("COMPLETED")
        n(1); item("v2-completed-item", true); n(0); n(0)
        text("v2-unfinished"); n(2); n(1); source(); location("/legacy-private/output"); text("BYTE_COUNT"); b(true); b(true); text("CHECKED"); text("QUEUED")
        n(1); item("v2-unfinished-item", false); n(0); n(0)
        val payload = buffer.toByteArray(); return MessageDigest.getInstance("SHA-256").digest(payload) + payload
    }
    @Test fun v2CompletedWorkSurvivesWhileUnboundUnfinishedWorkGetsAttentionWithoutIo() = runBlocking { fixture { f ->
        f.engine!!.shutdown(); Files.write(f.journal.resolve("jobs.bin"), legacyV2()); f.open()
        val snapshots = f.files.jobs().ok()
        assertEquals(JobState.COMPLETED, snapshots.first { it.id.value == "v2-completed" }.state)
        assertEquals(JobState.NEEDS_ATTENTION, snapshots.first { it.id.value == "v2-unfinished" }.state)
        assertNull((snapshots.last().request as OperationRequest.Copy).expectedDestinationDirectory)
        assertEquals(ItemState.NEEDS_ATTENTION, snapshots.last().items.single().state)
        assertEquals(0, f.disk.inspections); assertEquals(0, f.disk.listedDirectories); assertEquals(0, f.disk.publications); assertEquals(0, f.disk.deletions)
        f.open(); assertEquals(JobState.NEEDS_ATTENTION, f.files.jobs().ok().last().state)
    } }

    @Test fun missingCommittedJournalCannotResetDurableQueueOrAcquireNewAuthority() = runBlocking { fixture { f ->
        val file = f.objectAt(Files.writeString(f.source.resolve("file"), "retain"))
        val id = f.files.submit(OperationRequest.Checksum(listOf(file), ChecksumAlgorithm.SHA256)).ok(); f.done(id)
        f.engine!!.shutdown(); Files.delete(f.journal.resolve("jobs.bin"))
        assertTrue(runCatching { f.open() }.isFailure)
        assertFalse(Files.exists(f.journal.resolve("jobs.bin"))); assertTrue(Files.exists(f.disk.path(file.location)))
        FileJobJournal(f.journal).close() // failed engine-open released its lifetime lock
    } }

    @Test fun finalDirectoryAckCannotAuthorizeDeletionAfterItsObservedMetadataChanges() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.source.resolve("empty")); var changed = false
        f.disk.afterBoundEffect = {
            if (!changed && f.disk.directorySyncs > 0) {
                changed = true
                val target = f.target.resolve("empty")
                val previous = (Files.getAttribute(target, "unix:mode") as Int) and 0x1FF
                val replacement = if (previous == 0x1FF) 0x1C0 else 0x1FF
                Files.setAttribute(target, "unix:mode", replacement)
                assertNotEquals(previous, (Files.getAttribute(target, "unix:mode") as Int) and 0x1FF)
            }
        }
        val id = f.files.submit(OperationRequest.Move(listOf(f.objectAt(tree)), f.loc(f.target))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertTrue(Files.exists(tree)); assertEquals(0, f.disk.deletions)
    } }

}
