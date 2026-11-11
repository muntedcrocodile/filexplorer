package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*

/** Real destination namespaces/bytes, real durable engine and reopened FileJobJournal.
 * Internal-looking names are NEVER filtered from the assertions or facade listings. */
class PublishedStageCleanupTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Unexpected ${failure.code}") }
    private inner class Fixture {
        val root = Files.createTempDirectory("published-stage-")
        val input = Files.createDirectory(root.resolve("input"))
        val output = Files.createDirectory(root.resolve("output"))
        val disk = DiskBackend()
        var registry = BackendRegistry(listOf(disk))
        val journal = root.resolve("journal")
        var engine: DurableJobEngine? = null
        val files get() = BackendFileWorkspace(registry, engine!!)
        suspend fun open(policy: MutationGuarantee = MutationGuarantee.CHECKED) { engine?.shutdown(); engine = DurableJobEngine.open(registry, FileJobJournal(journal), JobPolicy(policy)) }
        suspend fun source(path: Path) = files.inspect(disk.location(path)).ok().let { SourceObject(it.location, it.evidence) }
        fun record() = JournalCodec.decode(Files.readAllBytes(journal.resolve("jobs.bin"))).single().items.single()
        suspend fun copy(source: SourceObject) = files.submit(OperationRequest.Copy(listOf(source), disk.location(output), TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))).ok()
        suspend fun done(id: JobId): JobSnapshot = withTimeout(10_000) {
            while (true) {
                val job = files.jobs().ok().single { it.id == id }
                if (job.state !in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING)) return@withTimeout job
                delay(2)
            }
            error("unreachable")
        }
        fun names(path: Path): Set<String> = Files.walk(path).use { stream -> stream.filter { it != path }.map { path.relativize(it).toString() }.toList().toSet() }
    }
    private suspend fun fixture(block: suspend (Fixture) -> Unit) { val f = Fixture(); try { f.open(); withTimeout(20_000) { block(f) } }
        finally { f.engine?.shutdown(); Files.walk(f.root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } } }
    @Test fun recursiveCopyCompletesWithExactUserNamespaceAndNoPublishedAliases() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.input.resolve("tree")); Files.createDirectories(tree.resolve("nested/deeper"))
        Files.writeString(tree.resolve("top"), "top bytes")
        Files.writeString(tree.resolve("nested/deeper/data"), "deep bytes")
        Files.writeString(tree.resolve("nested/.user.partial"), "a real user file, not a disposable artifact")
        val id = f.copy(f.source(tree)); assertEquals(JobState.COMPLETED, f.done(id).state)
        val expected = setOf("tree", "tree/top", "tree/nested", "tree/nested/deeper", "tree/nested/deeper/data", "tree/nested/.user.partial")
        assertEquals(expected, f.names(f.output))
        assertEquals("deep bytes", Files.readString(f.output.resolve("tree/nested/deeper/data")))
        assertEquals("a real user file, not a disposable artifact", Files.readString(f.output.resolve("tree/nested/.user.partial")))
        f.open(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(expected, f.names(f.output))
    } }
    @Test fun ordinaryCopyRemovesOnlyItsOwnAliasAndPreservesUnrelatedPartialNamedFile() = runBlocking { fixture { f ->
        Files.writeString(f.output.resolve(".user.partial"), "unrelated retained")
        val input = Files.writeString(f.input.resolve("data"), "copy bytes")
        val id = f.copy(f.source(input)); assertEquals(JobState.COMPLETED, f.done(id).state)
        assertEquals(setOf("data", ".user.partial"), f.names(f.output))
        assertEquals("copy bytes", Files.readString(f.output.resolve("data")))
        assertEquals("unrelated retained", Files.readString(f.output.resolve(".user.partial")))
        val checkpoint = f.done(id).items.single().checkpoint!!
        assertEquals(f.disk.location(f.output.resolve("data")), checkpoint.verification!!.destination.location)
        assertEquals(checkpoint.publishedObject, checkpoint.verification!!.destination)
    } }
    @Test fun editorReplacementNeverDeletesImmutableInputOrReportsItsConsumedStageAsRetained() = runBlocking { fixture { f ->
        val target = Files.writeString(f.output.resolve("note.txt"), "old bytes")
        val immutable = Files.writeString(f.input.resolve("editor-input"), "new immutable editor bytes")
        val id = f.files.submit(OperationRequest.ReplaceContent(f.source(target), f.disk.location(immutable), false)).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state)
        assertEquals(setOf("note.txt"), f.names(f.output))
        assertEquals("new immutable editor bytes", Files.readString(target))
        assertEquals("new immutable editor bytes", Files.readString(immutable))
        assertEquals(f.disk.location(target), f.done(id).items.single().checkpoint!!.verification!!.destination.location)
    } }
    @Test fun finalReceiptAndShaNameThePostUnlinkRevisionWithOneRemainingLink() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "verified actual bytes")
        val id = f.copy(f.source(input)); assertEquals(JobState.COMPLETED, f.done(id).state)
        val record = f.record(); val proof = record.publicationStage!!
        assertEquals(PublicationStageDisposition.RETAINED_ALIAS, proof.disposition)
        assertEquals(StageCleanupState.DONE, record.stageCleanup)
        val current = f.files.inspect(f.disk.location(f.output.resolve("data"))).ok()
        assertEquals(1, Files.getAttribute(f.output.resolve("data"), "unix:nlink"))
        assertNotEquals(proof.observedAlias!!.evidence.revisionToken, current.evidence.revisionToken)
        assertEquals(current.evidence, record.snapshot.checkpoint!!.publishedObject!!.evidence)
        assertEquals(record.snapshot.checkpoint!!.publishedObject, record.snapshot.checkpoint!!.verification!!.destination)
        assertEquals(PublicationDurability.DATA_AND_NAMESPACE_SYNCED, record.durability)
        assertEquals(1, f.disk.stageCleanups); f.open(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(1, f.disk.stageCleanups)
    } }
    @Test fun replacementPublicationIsExplicitlyConsumedAndNeverUnlinkedTwice() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "replacement bytes")
        Files.writeString(f.output.resolve("data"), "old")
        val id = f.copy(f.source(input)); val conflict = f.done(id).conflicts.single()
        f.files.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.Replace)).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state)
        assertEquals(PublicationStageDisposition.CONSUMED, f.record().publicationStage!!.disposition)
        assertEquals(StageCleanupState.DONE, f.record().stageCleanup); assertEquals(0, f.disk.stageCleanups)
        assertEquals(setOf("data"), f.names(f.output)); assertEquals("replacement bytes", Files.readString(f.output.resolve("data")))
    } }
    @Test fun unknownPublicationProofNeverInfersCleanupOrCompletionFromAPathLookup() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "retain source")
        f.disk.reportPublicationProof = false
        val id = f.copy(f.source(input)); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(0, f.disk.stageCleanups); assertEquals(2, f.names(f.output).size)
        assertEquals("retain source", Files.readString(input))
        f.open(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.disk.stageCleanups)
    } }
    @Test fun replacedAliasRefusesBeforeUnlinkAndPreservesReplacementAndSource() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "source")
        lateinit var originalAlias: Path
        f.disk.beforeStageCleanup = {
            val alias = f.disk.path(f.record().stage!!.location); originalAlias = f.output.resolve("original-alias")
            Files.move(alias, originalAlias); Files.writeString(alias, "replacement alias occupant")
        }
        val id = f.copy(f.source(input)); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(0, f.disk.stageCleanups); assertEquals("source", Files.readString(input))
        assertEquals("source", Files.readString(originalAlias))
        assertEquals("replacement alias occupant", Files.readString(f.disk.path(f.record().stage!!.location)))
    } }
    @Test fun racedSymlinkCannotTouchOutsideBytesAndMissingLinkDeltaCannotDeleteMoveSource() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "move source")
        val outside = Files.writeString(f.root.resolve("outside"), "outside untouched")
        f.disk.beforeStageUnlink = {
            val alias = f.disk.path(f.record().stage!!.location)
            Files.move(alias, alias.resolveSibling("retained-alias")); Files.createSymbolicLink(alias, outside)
        }
        val id = f.files.submit(OperationRequest.Move(listOf(f.source(input)), f.disk.location(f.output), TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.disk.deletions)
        assertEquals("outside untouched", Files.readString(outside)); assertEquals("move source", Files.readString(input))
        assertEquals("move source", Files.readString(f.output.resolve("data")))
    } }
    @Test fun unlinkThenSyncFailureIsNotReplayedEvenWhenAliasIsAbsentAfterReopen() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "retained move source")
        f.disk.failStageCleanupSync = true
        val id = f.files.submit(OperationRequest.Move(listOf(f.source(input)), f.disk.location(f.output), TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("CLEANUP_PUBLISHED_STAGE", f.record().intent); assertEquals(1, f.disk.stageCleanups)
        assertFalse(Files.exists(f.disk.path(f.record().stage!!.location)))
        f.disk.failStageCleanupSync = false; f.open()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(1, f.disk.stageCleanups); assertEquals(0, f.disk.deletions)
        assertEquals("retained move source", Files.readString(input))
    } }
    @Test fun crashAfterUnlinkBeforeReceiptRetainsSourceAndNeverDeletesNewStageNameOccupant() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "retain")
        val entered = CompletableDeferred<Unit>()
        f.disk.afterStageUnlink = { entered.complete(Unit); awaitCancellation() }
        val id = f.copy(f.source(input)); entered.await(); f.engine!!.shutdown()
        val alias = f.disk.path(f.record().stage!!.location); Files.writeString(alias, "new stage-name occupant")
        f.disk.afterStageUnlink = null; f.open()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(1, f.disk.stageCleanups)
        assertEquals("new stage-name occupant", Files.readString(alias)); assertEquals("retain", Files.readString(input))
    } }
    @Test fun pauseBeforeCleanupReopensWithExactProofAndResumesWithoutRepublication() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "paused publication")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.afterPublish = { entered.complete(Unit); release.await() }
        val id = f.copy(f.source(input)); entered.await()
        val pause = async { f.files.controlJob(id, JobControl.Pause).ok() }
        withTimeout(5000) { while (f.files.jobs().ok().single().state != JobState.PAUSED) delay(2) }
        release.complete(Unit); pause.await()
        assertEquals(StageCleanupState.PENDING, f.record().stageCleanup); assertNull(f.record().intent)
        f.disk.afterPublish = null; f.open()
        assertEquals(JobState.PAUSED, f.done(id).state)
        f.files.controlJob(id, JobControl.Resume).ok(); assertEquals(JobState.COMPLETED, f.done(id).state)
        assertEquals(1, f.disk.publications); assertEquals(1, f.disk.stageCleanups); assertEquals(setOf("data"), f.names(f.output))
    } }
    @Test fun pauseAfterConfirmedCleanupResumesFinalHashWithoutReopeningRemovedStage() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "post-cleanup pause")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var first = true
        f.disk.beforeRead = { where, _ -> if (where == f.disk.location(f.output.resolve("data")) && first) { first = false; entered.complete(Unit); release.await() } }
        val id = f.copy(f.source(input)); entered.await()
        val pause = async { f.files.controlJob(id, JobControl.Pause).ok() }
        withTimeout(5000) { while (f.files.jobs().ok().single().state != JobState.PAUSED) delay(2) }
        release.complete(Unit); pause.await(); assertEquals(StageCleanupState.DONE, f.record().stageCleanup)
        f.disk.beforeRead = null; f.open(); assertEquals(JobState.PAUSED, f.done(id).state)
        f.files.controlJob(id, JobControl.Resume).ok(); assertEquals(JobState.COMPLETED, f.done(id).state)
        assertEquals(1, f.disk.publications); assertEquals(1, f.disk.stageCleanups); assertEquals(setOf("data"), f.names(f.output))
    } }
    @Test fun cancellationBeforeCleanupRetainsExplicitUnfinishedArtifactsAndDoesNotPretendCompletion() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "cancelled source")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.afterPublish = { entered.complete(Unit); release.await() }
        val id = f.copy(f.source(input)); entered.await()
        val cancel = async { f.files.controlJob(id, JobControl.Cancel).ok() }
        withTimeout(5000) { while (f.files.jobs().ok().single().state != JobState.CANCELLING) delay(2) }
        release.complete(Unit); cancel.await(); assertEquals(JobState.CANCELLED, f.done(id).state)
        assertEquals(StageCleanupState.PENDING, f.record().stageCleanup); assertEquals(0, f.disk.stageCleanups)
        f.disk.afterPublish = null; f.open(); assertEquals(JobState.CANCELLED, f.done(id).state); assertEquals("cancelled source", Files.readString(input))
    } }
    @Test fun legacyV3PublishedItemsPreserveCompletionButUnfinishedCannotAcquireCleanupAuthority() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "legacy")
        val entered = CompletableDeferred<Unit>()
        f.disk.beforeStageCleanup = { entered.complete(Unit); awaitCancellation() }
        val id = f.copy(f.source(input)); entered.await(); f.engine!!.shutdown()
        val records = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin")))
        val work = records.single().items.single(); work.intent = null
        work.snapshot = work.snapshot.copy(state = ItemState.COMPLETED, checkpoint = work.snapshot.checkpoint!!.copy(phase = TransferPhase.FINISHED))
        records.single().state = JobState.COMPLETED
        Files.write(f.journal.resolve("jobs.bin"), JournalCodec.encode(records, 3))
        f.disk.beforeStageCleanup = null; f.open()
        assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(0, f.disk.stageCleanups); assertEquals(2, f.names(f.output).size)
        f.engine!!.shutdown()
        val old = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin")))
        old.single().state = JobState.PAUSED; old.single().items.single().snapshot = work.snapshot.copy(state = ItemState.PAUSED)
        Files.write(f.journal.resolve("jobs.bin"), JournalCodec.encode(old, 3)); f.open()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.disk.stageCleanups); assertEquals("legacy", Files.readString(input))
    } }
    @Test fun missingCleanupDurabilityCannotAuthorizeMoveDeletion() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "retain for absent ack")
        f.disk.confirmCleanupDurability = false
        val id = f.files.submit(OperationRequest.Move(listOf(f.source(input)), f.disk.location(f.output), TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.disk.deletions)
        assertEquals(PublicationDurability.NOT_CONFIRMED, f.record().durability); assertEquals("retain for absent ack", Files.readString(input))
    } }

    @Test fun unsupportedCleanupDoesNotFallBackToDeleteOrReleaseStage() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "retain")
        f.disk.refuseStageCleanup = true
        val id = f.copy(f.source(input)); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("CLEANUP_PUBLISHED_STAGE", f.record().intent)
        assertEquals(0, f.disk.deletions); assertEquals(0, f.disk.stageCleanups); assertEquals(2, f.names(f.output).size)
        f.disk.refuseStageCleanup = false; f.open()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.disk.stageCleanups)
    } }
    @Test fun changedFinalBytesAfterCleanupCannotAuthorizeMoveDeletion() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "original")
        f.disk.afterStageCleanup = { Files.writeString(f.output.resolve("data"), "changed final bytes") }
        val id = f.files.submit(OperationRequest.Move(listOf(f.source(input)), f.disk.location(f.output), TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.disk.deletions)
        assertEquals("original", Files.readString(input)); assertEquals("changed final bytes", Files.readString(f.output.resolve("data")))
    } }
    @Test fun cleanupIntentCommitFailurePreventsAnyUnlinkAndReopenRetainsPublishedProof() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "retain on journal failure")
        f.engine!!.shutdown()
        val delegate = FileJobJournal(f.journal)
        val journal = object : JobJournal {
            override fun load() = delegate.load()
            override fun save(bytes: ByteArray) {
                if (JournalCodec.decode(bytes).any { j -> j.items.any { it.intent == "CLEANUP_PUBLISHED_STAGE" } }) throw java.io.IOException("injected cleanup-intent persistence failure")
                delegate.save(bytes)
            }
            override fun close() = delegate.close()
        }
        f.engine = DurableJobEngine.open(f.registry, journal, JobPolicy(MutationGuarantee.CHECKED))
        val id = f.copy(f.source(input))
        withTimeout(5000) { while (f.disk.publications != 1) delay(2) }
        // Wait for the owner to become unusable; it cannot report a successful job after failed intent persistence.
        withTimeout(5000) { while (f.files.jobs() !is Outcome.Failed) delay(2) }
        assertEquals(0, f.disk.stageCleanups); assertEquals(2, f.names(f.output).size)
        f.open(); assertEquals(JobState.COMPLETED, f.done(id).state)
        assertEquals(1, f.disk.publications); assertEquals(1, f.disk.stageCleanups); assertEquals(setOf("data"), f.names(f.output))
    } }

    @Test fun cleanupReceiptCommitFailureLeavesIntentAndNeverReplaysUnlinkOnReopen() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "retain on lost cleanup receipt")
        f.engine!!.shutdown()
        val delegate = FileJobJournal(f.journal)
        val journal = object : JobJournal {
            override fun load() = delegate.load()
            override fun save(bytes: ByteArray) {
                if (JournalCodec.decode(bytes).any { j -> j.items.any { it.stageCleanup == StageCleanupState.DONE } }) throw java.io.IOException("injected lost cleanup acknowledgement")
                delegate.save(bytes)
            }
            override fun close() = delegate.close()
        }
        f.engine = DurableJobEngine.open(f.registry, journal, JobPolicy(MutationGuarantee.CHECKED))
        val id = f.copy(f.source(input))
        withTimeout(5000) { while (f.files.jobs() !is Outcome.Failed) delay(2) }
        assertEquals(1, f.disk.stageCleanups); assertEquals("CLEANUP_PUBLISHED_STAGE", f.record().intent)
        val alias = f.disk.path(f.record().stage!!.location); Files.writeString(alias, "new occupant after unknown cleanup")
        f.open(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(1, f.disk.stageCleanups); assertEquals("new occupant after unknown cleanup", Files.readString(alias))
        assertEquals("retain on lost cleanup receipt", Files.readString(input))
    } }

    @Test fun recursiveMoveFinalizesExactTreeOnlyAfterEachAliasCleanupAndFinalSha() = runBlocking { fixture { f ->
        val tree = Files.createDirectories(f.input.resolve("tree/nested")).parent
        Files.writeString(tree.resolve("one"), "one"); Files.writeString(tree.resolve("nested/two"), "two")
        val id = f.files.submit(OperationRequest.Move(listOf(f.source(tree)), f.disk.location(f.output), TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state); assertFalse(Files.exists(tree))
        assertEquals(setOf("tree", "tree/one", "tree/nested", "tree/nested/two"), f.names(f.output))
        val leaves = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin"))).single().items.filter { it.publicationStage != null }
        assertEquals(2, leaves.size)
        for (leaf in leaves) {
            assertEquals(StageCleanupState.DONE, leaf.stageCleanup)
            val checkpoint = leaf.snapshot.checkpoint!!
            assertEquals(checkpoint.publishedObject, checkpoint.verification!!.destination)
            assertEquals(1, Files.getAttribute(f.disk.path(checkpoint.publishedObject!!.location), "unix:nlink"))
            assertTrue(checkpoint.sourceDeletionConfirmed)
        }
        f.open(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(2, f.disk.stageCleanups)
    } }
    @Test fun backendCannotOfferImmutableSourceHardlinkAsAnOwnedWritableStage() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "immutable input bytes")
        val forged = Files.createLink(f.output.resolve("offered-stage"), input)
        val backend = object : StorageBackend by f.disk {
            override suspend fun stage(parent: DirectoryBinding, operationId: String, guarantee: MutationGuarantee): Outcome<StagedObject> {
                val actual = f.disk.inspect(f.disk.location(forged)).ok()
                return Outcome.Success(StagedObject(id, operationId, actual.location, actual.evidence))
            }
        }
        f.engine!!.shutdown(); f.registry = BackendRegistry(listOf(backend)); f.open()
        val id = f.copy(f.source(input)); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("immutable input bytes", Files.readString(input)); assertEquals("immutable input bytes", Files.readString(forged))
        assertEquals(0, f.disk.publications); assertEquals(0, f.disk.stageCleanups); assertEquals(0, f.disk.deletions)
    } }

    @Test fun v3CompletedChildrenArePreservedButUnfinishedParentCannotAcceptOldAliases() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.input.resolve("tree")); Files.writeString(tree.resolve("child"), "legacy child")
        val id = f.copy(f.source(tree)); assertEquals(JobState.COMPLETED, f.done(id).state); f.engine!!.shutdown()
        val records = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin")))
        val job = records.single(); val parent = job.items.first(); val child = job.items.last()
        parent.snapshot = parent.snapshot.copy(state = ItemState.PENDING); job.state = JobState.RUNNING
        Files.write(f.journal.resolve("jobs.bin"), JournalCodec.encode(records, 3))
        val completed = child.snapshot; val count = f.disk.stageCleanups; f.open()
        val snapshot = f.done(id); assertEquals(JobState.NEEDS_ATTENTION, snapshot.state)
        assertEquals(ItemState.NEEDS_ATTENTION, snapshot.items.first().state)
        assertEquals(completed, snapshot.items.last()); assertEquals(count, f.disk.stageCleanups)
        assertEquals("legacy child", Files.readString(tree.resolve("child")))
    } }

    @Test fun samePathAndExistingHardlinkPublicationCannotBecomeSuccessfulConsumedNoops() = runBlocking { fixture { f ->
        val stage = f.disk.stage(f.disk.location(f.output), "no-op-check").ok()
        f.disk.openWrite(stage, null).ok().use { it.write("do not remove published bytes".toByteArray()) }
        val evidence = f.disk.inspect(stage.location).ok().evidence
        val name = f.disk.path(stage.location).fileName.toString()
        val same = f.disk.publish(stage, evidence, f.disk.location(f.output), name, DestinationExpectation.Existing(evidence), MutationGuarantee.CHECKED)
        assertEquals(FailureCode.INVALID_INPUT, (same as Outcome.Failed).failure.code)
        val alias = Files.createLink(f.output.resolve("existing-alias"), f.disk.path(stage.location))
        val current = f.disk.inspect(stage.location).ok().evidence
        val sameInode = f.disk.publish(stage, current, f.disk.location(f.output), alias.fileName.toString(), DestinationExpectation.Existing(current), MutationGuarantee.CHECKED)
        assertEquals(FailureCode.INVALID_INPUT, (sameInode as Outcome.Failed).failure.code)
        assertEquals("do not remove published bytes", Files.readString(alias))
        assertEquals(2, f.names(f.output).size); assertEquals(0, f.disk.publications); assertEquals(0, f.disk.stageCleanups)
    } }

    @Test fun postCleanupParentRelocationNeverAcknowledgesOrDeletesSourceOrNewOccupant() = runBlocking { fixture { f ->
        val input = Files.writeString(f.input.resolve("data"), "source held for changed lineage")
        val relocated = f.root.resolve("relocated-output"); var raced = false
        f.disk.afterBoundEffect = {
            if (!raced && f.disk.stageCleanups == 1) {
                raced = true; Files.move(f.output, relocated); Files.createDirectory(f.output)
                Files.writeString(f.output.resolve("data"), "new destination occupant")
            }
        }
        val id = f.files.submit(OperationRequest.Move(listOf(f.source(input)), f.disk.location(f.output), TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertTrue(raced)
        assertEquals(0, f.disk.deletions); assertEquals("CLEANUP_PUBLISHED_STAGE", f.record().intent)
        assertEquals("source held for changed lineage", Files.readString(input))
        assertEquals("source held for changed lineage", Files.readString(relocated.resolve("data")))
        assertEquals("new destination occupant", Files.readString(f.output.resolve("data")))
        f.disk.afterBoundEffect = null; f.open()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(1, f.disk.stageCleanups)
        assertEquals("new destination occupant", Files.readString(f.output.resolve("data")))
    } }

}
