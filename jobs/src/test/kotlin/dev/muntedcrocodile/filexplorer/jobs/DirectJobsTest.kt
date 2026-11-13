package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant

/** Direct-operation acceptance through FileWorkspace, real controlled bytes/stat/links and reopened journals. */
class DirectJobsTest {
    private fun <T> value(result: Outcome<T>): T = when (result) { is Outcome.Success -> result.value; is Outcome.Failed -> error(result.failure.toString()) }
    private inner class Fixture {
        val root = Files.createTempDirectory("filexplorer-direct-")
        val files = Files.createDirectory(root.resolve("files"))
        val journal = root.resolve("journal")
        val disk = DiskBackend()
        val registry = BackendRegistry(listOf(disk))
        var engine: DurableJobEngine? = null
        val workspace get() = BackendFileWorkspace(registry, engine!!)
        val parent get() = disk.location(files)
        suspend fun open(guarantee: MutationGuarantee = MutationGuarantee.CHECKED) {
            engine?.shutdown()
            engine = DurableJobEngine.open(registry, FileJobJournal(journal), JobPolicy(guarantee))
        }
        suspend fun source(name: String, content: String = name) = observed(Files.writeString(files.resolve(name), content))
        suspend fun observed(path: Path): SourceObject {
            val location = disk.location(path)
            return SourceObject(location, value(disk.inspect(location)).evidence)
        }
        suspend fun submit(request: OperationRequest) = value(workspace.submit(request))
        suspend fun snapshot(id: JobId, accept: (JobSnapshot) -> Boolean): JobSnapshot = withTimeout(10_000) {
            var snapshot: JobSnapshot
            do { delay(5); snapshot = value(workspace.jobs()).single { it.id == id } } while (!accept(snapshot))
            snapshot
        }
        suspend fun done(id: JobId) = snapshot(id) { it.state in setOf(JobState.COMPLETED, JobState.NEEDS_ATTENTION, JobState.CANCELLED) }
        suspend fun delete(sources: List<SourceObject>, time: Instant = Instant.now()) = submit(OperationRequest.Delete(PermanentDeletionConsent(sources, time)))
    }
    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        val f = Fixture()
        try { f.open(); block(f) } finally { f.engine?.shutdown(); f.root.toFile().deleteRecursively() }
    }
    @Test fun confirmedDeleteRemovesOnlyExactFilesLinksAndEmptyDirectoriesAndPersistsConsent() = runBlocking { fixture { f ->
        val target = f.source("target", "retain target")
        val file = f.source("file")
        val symlink = f.observed(Files.createSymbolicLink(f.files.resolve("link"), Paths.get("target")))
        val directory = f.observed(Files.createDirectory(f.files.resolve("empty")))
        val consentTime = Instant.now()
        val id = f.delete(listOf(file, symlink, directory), consentTime)
        assertEquals(JobState.COMPLETED, f.done(id).state)
        assertEquals("retain target", Files.readString(f.disk.path(target.location)))
        assertFalse(Files.exists(f.files.resolve("link"), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(f.files.resolve("file"))); assertFalse(Files.exists(f.files.resolve("empty")))
        f.open(MutationGuarantee.CONDITIONAL)
        val result = f.done(id)
        assertTrue(result.items.all { it.state == ItemState.COMPLETED })
        val persisted = result.request as OperationRequest.Delete
        assertEquals(consentTime, persisted.consent.confirmedAt)
        assertEquals(listOf(file, symlink, directory), persisted.consent.sources)
        assertEquals(3, f.disk.deletions)
    } }
    @Test fun staleConsentCannotDeleteSameSizeMtimeReplacement() = runBlocking { fixture { f ->
        val original = f.source("source", "old")
        val before = Files.getLastModifiedTime(f.disk.path(original.location))
        val replacement = Files.writeString(f.files.resolve("replacement"), "new")
        Files.setLastModifiedTime(replacement, before)
        Files.move(replacement, f.disk.path(original.location), StandardCopyOption.REPLACE_EXISTING)
        val id = f.delete(listOf(original))
        val result = f.done(id)
        assertEquals(JobState.NEEDS_ATTENTION, result.state)
        assertEquals(FailureCode.CHANGED, result.items.single().failures.last().code)
        assertEquals("new", Files.readString(f.disk.path(original.location))); assertEquals(0, f.disk.deletions)
    } }
    @Test fun consentCopiesExactSelectionAndRejectsFutureConfirmation() = runBlocking { fixture { f ->
        val first = f.source("first"); val second = f.source("second"); val blocker = f.source("blocker")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.beforeRead = { location, _ -> if (location == blocker.location) { entered.complete(Unit); release.await() } }
        f.submit(OperationRequest.Checksum(listOf(blocker), ChecksumAlgorithm.SHA256))
        withTimeout(10_000) { entered.await() }
        val selection = mutableListOf(first)
        val id = f.delete(selection)
        selection.clear(); selection += second
        release.complete(Unit)
        assertEquals(JobState.COMPLETED, f.done(id).state)
        assertFalse(Files.exists(f.disk.path(first.location))); assertTrue(Files.exists(f.disk.path(second.location)))
        val count = value(f.workspace.jobs()).size
        assertTrue(f.workspace.submit(OperationRequest.Delete(PermanentDeletionConsent(listOf(second), Instant.now().plusSeconds(60)))) is Outcome.Failed)
        assertEquals(count, value(f.workspace.jobs()).size)
    } }
    @Test fun nonemptyDirectoriesAndDefaultConditionalDeletionAreHonestFailures() = runBlocking { fixture { f ->
        val folder = Files.createDirectory(f.files.resolve("directory")); Files.writeString(folder.resolve("child"), "keep")
        val id = f.delete(listOf(f.observed(folder)))
        assertEquals(FailureCode.UNSUPPORTED, f.done(id).items.single().failures.last().code)
        assertEquals("keep", Files.readString(folder.resolve("child")))
        f.open(MutationGuarantee.CONDITIONAL)
        val source = f.source("conditional")
        val conditional = f.delete(listOf(source))
        assertEquals(JobState.NEEDS_ATTENTION, f.done(conditional).state)
        assertTrue(Files.exists(f.disk.path(source.location))); assertEquals(0, f.disk.deletions)
    } }
    @Test fun deleteReplacementRaceIsRecheckedAtPrimitiveBoundary() = runBlocking { fixture { f ->
        val original = f.source("source")
        f.disk.beforeDelete = { source ->
            val replacement = Files.writeString(f.files.resolve("new"), "new occupant")
            Files.move(replacement, f.disk.path(source.location), StandardCopyOption.REPLACE_EXISTING)
        }
        val id = f.delete(listOf(original))
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("new occupant", Files.readString(f.disk.path(original.location))); assertEquals(0, f.disk.deletions)
    } }
    @Test fun crashAfterSecondDeletePreservesCompletedFirstAndNeverDeletesNewOccupant() = runBlocking { fixture { f ->
        val first = f.source("first"); val second = f.source("second"); val changed = CompletableDeferred<Unit>()
        f.disk.afterDelete = { if (f.disk.deletions == 2) { changed.complete(Unit); awaitCancellation() } }
        val id = f.delete(listOf(first, second))
        withTimeout(10_000) { changed.await() }; f.engine!!.shutdown(); f.disk.afterDelete = null
        Files.writeString(f.disk.path(second.location), "new occupant")
        f.open()
        val recovered = f.done(id)
        assertEquals(JobState.NEEDS_ATTENTION, recovered.state)
        assertEquals(ItemState.COMPLETED, recovered.items.first().state)
        assertEquals(ItemState.NEEDS_ATTENTION, recovered.items.last().state)
        assertEquals("new occupant", Files.readString(f.disk.path(second.location))); assertEquals(2, f.disk.deletions)
    } }
    @Test fun renameRequiresConflictChoiceAndRenamesSymlinkObjectWithoutFollowingTarget() = runBlocking { fixture { f ->
        val target = f.source("target", "target bytes")
        val source = f.observed(Files.createSymbolicLink(f.files.resolve("link"), Paths.get("target")))
        Files.writeString(f.files.resolve("destination"), "old")
        val id = f.submit(OperationRequest.Rename(source, "destination"))
        val conflict = f.done(id).conflicts.single()
        assertEquals("old", Files.readString(f.files.resolve("destination")))
        value(f.workspace.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.Replace)))
        assertEquals(JobState.COMPLETED, f.done(id).state)
        assertTrue(Files.isSymbolicLink(f.files.resolve("destination")))
        assertEquals("target", Files.readSymbolicLink(f.files.resolve("destination")).toString())
        assertFalse(Files.exists(f.files.resolve("link"), LinkOption.NOFOLLOW_LINKS))
        assertEquals("target bytes", Files.readString(f.disk.path(target.location)))
        f.open()
        assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(1, f.disk.renames)
        val receipt = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin"))).single().items.single().result!!
        assertEquals(source.expected.objectToken, receipt.evidence.objectToken)
    } }
    @Test fun renameCannotOverwriteChangedApprovedDestinationOrClaimUnsupportedNoReplace() = runBlocking { fixture { f ->
        val source = f.source("source", "source bytes"); Files.writeString(f.files.resolve("destination"), "old")
        val id = f.submit(OperationRequest.Rename(source, "destination"))
        val conflict = f.done(id).conflicts.single()
        f.disk.beforeRename = {
            val fresh = Files.writeString(f.files.resolve("fresh"), "new destination")
            Files.move(fresh, f.files.resolve("destination"), StandardCopyOption.REPLACE_EXISTING)
        }
        value(f.workspace.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.Replace)))
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("source bytes", Files.readString(f.disk.path(source.location)))
        assertEquals("new destination", Files.readString(f.files.resolve("destination")))
        f.disk.beforeRename = null
        val absent = f.submit(OperationRequest.Rename(source, "absent"))
        assertEquals(FailureCode.UNSUPPORTED, f.done(absent).items.single().failures.last().code)
        assertFalse(Files.exists(f.files.resolve("absent"))); assertEquals(0, f.disk.renames)
    } }
    @Test fun renameSkipKeepBothAndConditionalPolicyNeverImplicitlyReplace() = runBlocking { fixture { f ->
        val source = f.source("source", "source bytes"); Files.writeString(f.files.resolve("destination"), "old")
        val skip = f.submit(OperationRequest.Rename(source, "destination"))
        val skipped = f.done(skip).conflicts.single()
        value(f.workspace.controlJob(skip, JobControl.Resolve(skipped.id, ConflictResolution.Skip)))
        assertEquals(ItemState.SKIPPED, f.done(skip).items.single().state)
        val keep = f.submit(OperationRequest.Rename(source, "destination"))
        val both = f.done(keep).conflicts.single()
        value(f.workspace.controlJob(keep, JobControl.Resolve(both.id, ConflictResolution.KeepBoth("other"))))
        assertEquals(FailureCode.UNSUPPORTED, f.done(keep).items.single().failures.last().code)
        assertFalse(Files.exists(f.files.resolve("other")))
        f.open(MutationGuarantee.CONDITIONAL)
        val conditional = f.submit(OperationRequest.Rename(source, "destination"))
        val conflict = f.done(conditional).conflicts.single()
        value(f.workspace.controlJob(conditional, JobControl.Resolve(conflict.id, ConflictResolution.Replace)))
        assertEquals(FailureCode.UNSUPPORTED, f.done(conditional).items.single().failures.last().code)
        assertEquals("source bytes", Files.readString(f.disk.path(source.location)))
        assertEquals("old", Files.readString(f.files.resolve("destination"))); assertEquals(0, f.disk.renames)
    } }
    @Test fun explicitModeAndNumericOwnerExecuteRealSyscallsAndPersistReceipts() = runBlocking { fixture { f ->
        var source = f.source("source")
        val mode = f.submit(OperationRequest.SetMode(source, PosixMode(0x180)))
        assertEquals(JobState.COMPLETED, f.done(mode).state)
        assertEquals(0x180, (Files.getAttribute(f.disk.path(source.location), "unix:mode") as Int) and 0xFFF)
        source = f.observed(f.disk.path(source.location))
        val uid = (Files.getAttribute(f.disk.path(source.location), "unix:uid") as Int).toLong()
        val gid = (Files.getAttribute(f.disk.path(source.location), "unix:gid") as Int).toLong()
        val owner = f.submit(OperationRequest.SetOwner(source, Principal(uid, "display is not authority"), Principal(gid, null)))
        assertEquals(JobState.COMPLETED, f.done(owner).state)
        assertEquals(uid, (Files.getAttribute(f.disk.path(source.location), "unix:uid") as Int).toLong())
        f.open()
        assertEquals(JobState.COMPLETED, f.done(mode).state); assertEquals(JobState.COMPLETED, f.done(owner).state)
        assertEquals(1, f.disk.modes); assertEquals(1, f.disk.owners)
        assertTrue(JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin"))).all { it.items.single().result != null })
    } }
    @Test fun metadataNeverFollowsLinksOrPretendsConditionalOrNameOnlyOwnershipWorks() = runBlocking { fixture { f ->
        val target = f.source("target"); val path = f.disk.path(target.location)
        val before = Files.getAttribute(path, "unix:mode")
        val link = f.observed(Files.createSymbolicLink(f.files.resolve("link"), Paths.get("target")))
        val linked = f.submit(OperationRequest.SetMode(link, PosixMode(0x180)))
        assertEquals(JobState.NEEDS_ATTENTION, f.done(linked).state); assertEquals(before, Files.getAttribute(path, "unix:mode"))
        assertTrue(f.workspace.submit(OperationRequest.SetOwner(target, Principal(null, "root"), null)) is Outcome.Failed)
        assertTrue(f.workspace.submit(OperationRequest.SetOwner(target, Principal(Long.MAX_VALUE, null), null)) is Outcome.Failed)
        f.open(MutationGuarantee.CONDITIONAL)
        val conditional = f.submit(OperationRequest.SetMode(target, PosixMode(0x180)))
        assertEquals(FailureCode.UNSUPPORTED, f.done(conditional).items.single().failures.last().code)
        assertEquals(0, f.disk.modes); assertEquals(0, f.disk.owners)
        f.open(); f.disk.refuseMetadata = true
        val unsupported = f.submit(OperationRequest.SetMode(target, PosixMode(0x180)))
        assertEquals(JobState.NEEDS_ATTENTION, f.done(unsupported).state); assertEquals(before, Files.getAttribute(path, "unix:mode"))
    } }
    @Test fun metadataSourceReplacementIsCaughtByPrimitiveEvidenceCheck() = runBlocking { fixture { f ->
        val original = f.source("source")
        val replacement = f.source("replacement", "untouched")
        val mode = Files.getAttribute(f.disk.path(replacement.location), "unix:mode")
        f.disk.beforeMode = { Files.move(f.disk.path(replacement.location), f.disk.path(original.location), StandardCopyOption.REPLACE_EXISTING) }
        val id = f.submit(OperationRequest.SetMode(original, PosixMode(0x180)))
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(mode, Files.getAttribute(f.disk.path(original.location), "unix:mode")); assertEquals(0, f.disk.modes)
    } }
    @Test fun linksPreserveRawTargetAndHardLinkIdentityWithoutImplicitReplacement() = runBlocking { fixture { f ->
        val source = f.source("source", "hard-linked bytes")
        val symbolic = f.submit(OperationRequest.CreateLink(f.parent, "symbolic", LinkTarget.Symbolic("../missing\nraw")))
        assertEquals(JobState.COMPLETED, f.done(symbolic).state)
        assertEquals("../missing\nraw", Files.readSymbolicLink(f.files.resolve("symbolic")).toString())
        val hard = f.submit(OperationRequest.CreateLink(f.parent, "hard", LinkTarget.Hard(source)))
        assertEquals(JobState.COMPLETED, f.done(hard).state)
        assertTrue(Files.isSameFile(f.disk.path(source.location), f.files.resolve("hard")))
        assertEquals("hard-linked bytes", Files.readString(f.files.resolve("hard")))
        val collision = f.submit(OperationRequest.CreateLink(f.parent, "hard", LinkTarget.Symbolic("other")))
        assertEquals(FailureCode.CONFLICT, f.done(collision).items.single().failures.last().code)
        assertFalse(Files.isSymbolicLink(f.files.resolve("hard")))
        f.open(); assertEquals(JobState.COMPLETED, f.done(hard).state); assertEquals(2, f.disk.links)
    } }
    @Test fun conditionalHardLinkRefusesButExclusiveSymbolicCreationCanRun() = runBlocking { fixture { f ->
        val source = f.source("source")
        f.open(MutationGuarantee.CONDITIONAL)
        val hard = f.submit(OperationRequest.CreateLink(f.parent, "hard", LinkTarget.Hard(source)))
        assertEquals(JobState.NEEDS_ATTENTION, f.done(hard).state); assertFalse(Files.exists(f.files.resolve("hard")))
        val symbolic = f.submit(OperationRequest.CreateLink(f.parent, "symbolic", LinkTarget.Symbolic("source")))
        assertEquals(JobState.COMPLETED, f.done(symbolic).state); assertTrue(Files.isSymbolicLink(f.files.resolve("symbolic")))
    } }
    @Test fun interruptedDirectSideEffectsRequireAttentionInsteadOfReplay() = runBlocking {
        for (operation in listOf("SET_MODE", "SET_OWNER", "CREATE_LINK", "RENAME")) fixture { f ->
            val source = f.source("source")
            Files.writeString(f.files.resolve("destination"), "old")
            val changed = CompletableDeferred<Unit>()
            f.disk.afterDirect = { if (it == operation) { changed.complete(Unit); awaitCancellation() } }
            val request = when (operation) {
                "SET_MODE" -> OperationRequest.SetMode(source, PosixMode(0x180))
                "SET_OWNER" -> OperationRequest.SetOwner(source, Principal((Files.getAttribute(f.disk.path(source.location), "unix:uid") as Int).toLong(), null), null)
                "CREATE_LINK" -> OperationRequest.CreateLink(f.parent, "created", LinkTarget.Symbolic("raw-target"))
                else -> OperationRequest.Rename(source, "destination")
            }
            val id = f.submit(request)
            if (operation == "RENAME") {
                val conflict = f.done(id).conflicts.single()
                value(f.workspace.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.Replace)))
            }
            withTimeout(10_000) { changed.await() }; f.engine!!.shutdown(); f.disk.afterDirect = null
            if (operation == "RENAME") Files.writeString(f.disk.path(source.location), "new occupant")
            if (operation == "SET_MODE") Files.setAttribute(f.disk.path(source.location), "unix:mode", 0x1A4)
            if (operation == "CREATE_LINK") {
                Files.delete(f.files.resolve("created")); Files.createSymbolicLink(f.files.resolve("created"), Paths.get("new target"))
            }
            f.open()
            assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
            assertEquals(FailureCode.AMBIGUOUS_OUTCOME, f.done(id).items.single().failures.last().code)
            assertTrue(f.workspace.controlJob(id, JobControl.Resume) is Outcome.Failed)
            when (operation) {
                "SET_MODE" -> { assertEquals(1, f.disk.modes); assertEquals(0x1A4, (Files.getAttribute(f.disk.path(source.location), "unix:mode") as Int) and 0xFFF) }
                "SET_OWNER" -> assertEquals(1, f.disk.owners)
                "CREATE_LINK" -> { assertEquals(1, f.disk.links); assertEquals("new target", Files.readSymbolicLink(f.files.resolve("created")).toString()) }
                "RENAME" -> { assertEquals(1, f.disk.renames); assertEquals("new occupant", Files.readString(f.disk.path(source.location))) }
            }
        }
    }
    @Test fun atomicEditorReplaceAndSelfInputRefuseWithoutQueueOrByteSideEffects() = runBlocking { fixture { f ->
        val original = f.source("original", "original bytes"); val staged = f.source("editor-stage", "editor bytes")
        val result = f.workspace.submit(OperationRequest.ReplaceContent(original, staged.location, true))
        assertEquals(FailureCode.UNSUPPORTED, (result as Outcome.Failed).failure.code)
        assertEquals(FailureCode.INVALID_INPUT, (f.workspace.submit(OperationRequest.ReplaceContent(original, original.location, false)) as Outcome.Failed).failure.code)
        assertTrue(value(f.workspace.jobs()).isEmpty())
        assertEquals("original bytes", Files.readString(f.disk.path(original.location)))
        assertEquals("editor bytes", Files.readString(f.disk.path(staged.location)))
    } }
    @Test fun nonAtomicEditorCopiesAndVerifiesPublishedBytesPreservingOriginalModeAndInput() = runBlocking { fixture { f ->
        var original = f.source("original", "original bytes")
        Files.setAttribute(f.disk.path(original.location), "unix:mode", 0x120) // 0440, distinct from editor input
        original = f.observed(f.disk.path(original.location))
        val input = f.source("editor-stage", "edited\nbytes\u0000tail")
        val expected = Files.readAllBytes(f.disk.path(input.location))
        val id = f.submit(OperationRequest.ReplaceContent(original, input.location, false))
        val result = f.done(id)
        assertEquals(JobState.COMPLETED, result.state)
        assertArrayEquals(expected, Files.readAllBytes(f.disk.path(original.location)))
        assertArrayEquals(expected, Files.readAllBytes(f.disk.path(input.location)))
        assertEquals(0x120, (Files.getAttribute(f.disk.path(original.location), "unix:mode") as Int) and 0xFFF)
        assertEquals(original.location, result.items.single().source)
        val checkpoint = result.items.single().checkpoint!!
        assertEquals(input.location, checkpoint.source.location)
        assertEquals(original.expected, checkpoint.destinationBefore!!.evidence)
        assertEquals(original.location, checkpoint.verification!!.destination.location)
        assertFalse(checkpoint.sourceDeletionConfirmed); assertEquals(0, f.disk.deletions)
        f.open(MutationGuarantee.CONDITIONAL)
        assertEquals(JobState.COMPLETED, f.done(id).state)
        val stored = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin"))).single().items.single()
        assertEquals(input.expected, stored.editorInput!!.evidence)
        assertEquals(original.location, stored.result!!.location); assertEquals(1, f.disk.publications)
    } }
    @Test fun changedQueuedEditorInputNeverUsesNewBytesOrOverwritesOriginal() = runBlocking { fixture { f ->
        val original = f.source("original", "original bytes"); val input = f.source("editor-stage", "saved bytes")
        val blocker = f.source("blocker")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.beforeRead = { location, _ -> if (location == blocker.location) { entered.complete(Unit); release.await() } }
        f.submit(OperationRequest.Checksum(listOf(blocker), ChecksumAlgorithm.SHA256))
        withTimeout(10_000) { entered.await() }
        val id = f.submit(OperationRequest.ReplaceContent(original, input.location, false))
        Files.writeString(f.disk.path(input.location), "new editor bytes")
        release.complete(Unit)
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("original bytes", Files.readString(f.disk.path(original.location)))
        assertEquals("new editor bytes", Files.readString(f.disk.path(input.location))); assertEquals(0, f.disk.publications)
    } }
    @Test fun changedEditorTargetDuringCopyRetainsBothExternalTargetAndInput() = runBlocking { fixture { f ->
        val original = f.source("original", "original bytes"); val input = f.source("editor-stage", "edited".repeat(40_000))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.beforeRead = { location, offset -> if (location == input.location && offset == 65536L) { entered.complete(Unit); release.await() } }
        val id = f.submit(OperationRequest.ReplaceContent(original, input.location, false))
        withTimeout(10_000) { entered.await() }
        val replacement = Files.writeString(f.files.resolve("replacement"), "external target")
        Files.move(replacement, f.disk.path(original.location), StandardCopyOption.REPLACE_EXISTING)
        release.complete(Unit)
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("external target", Files.readString(f.disk.path(original.location)))
        assertEquals("edited".repeat(40_000), Files.readString(f.disk.path(input.location))); assertEquals(0, f.disk.publications)
    } }
    @Test fun interruptedEditorCopyReopensWithCapturedEvidenceAndResumesOwnedStage() = runBlocking { fixture { f ->
        val original = f.source("original", "old bytes"); val input = f.source("editor-stage", "new bytes".repeat(30_000))
        val entered = CompletableDeferred<Unit>()
        f.disk.beforeRead = { location, offset -> if (location == input.location && offset == 65536L) { entered.complete(Unit); awaitCancellation() } }
        val id = f.submit(OperationRequest.ReplaceContent(original, input.location, false))
        withTimeout(10_000) { entered.await() }; f.engine!!.shutdown(); f.disk.beforeRead = null
        val before = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin"))).single().items.single()
        assertEquals(input.expected, before.editorInput!!.evidence); assertEquals(65536L, before.snapshot.checkpoint!!.retainedBytes)
        assertEquals("old bytes", Files.readString(f.disk.path(original.location)))
        f.open(MutationGuarantee.CONDITIONAL)
        assertEquals(JobState.COMPLETED, f.done(id).state); assertTrue(f.disk.resumedWrites > 0)
        assertArrayEquals(Files.readAllBytes(f.disk.path(input.location)), Files.readAllBytes(f.disk.path(original.location)))
        assertEquals(0, f.disk.deletions)
    } }
    @Test fun crashAfterEditorPublicationDoesNotReplayOverLaterTargetEdits() = runBlocking { fixture { f ->
        val original = f.source("original", "old bytes"); val input = f.source("editor-stage", "edited bytes")
        val published = CompletableDeferred<Unit>()
        f.disk.afterPublish = { published.complete(Unit); awaitCancellation() }
        val id = f.submit(OperationRequest.ReplaceContent(original, input.location, false))
        withTimeout(10_000) { published.await() }; f.engine!!.shutdown(); f.disk.afterPublish = null
        assertEquals("edited bytes", Files.readString(f.disk.path(original.location)))
        Files.writeString(f.disk.path(original.location), "later external edit")
        f.open()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("later external edit", Files.readString(f.disk.path(original.location)))
        assertEquals("edited bytes", Files.readString(f.disk.path(input.location))); assertEquals(1, f.disk.publications)
    } }
    @Test fun editorDoesNotFollowTargetLinksOrWeakenDefaultConditionalPolicy() = runBlocking { fixture { f ->
        val target = f.source("target", "retain target"); val input = f.source("editor-stage", "editor bytes")
        val link = f.observed(Files.createSymbolicLink(f.files.resolve("link"), Paths.get("target")))
        val linked = f.submit(OperationRequest.ReplaceContent(link, input.location, false))
        assertEquals(JobState.NEEDS_ATTENTION, f.done(linked).state)
        assertTrue(Files.isSymbolicLink(f.files.resolve("link"))); assertEquals("retain target", Files.readString(f.disk.path(target.location)))
        f.open(MutationGuarantee.CONDITIONAL)
        val conditional = f.submit(OperationRequest.ReplaceContent(target, input.location, false))
        assertEquals(JobState.NEEDS_ATTENTION, f.done(conditional).state)
        assertEquals("retain target", Files.readString(f.disk.path(target.location)))
        assertEquals("editor bytes", Files.readString(f.disk.path(input.location))); assertEquals(0, f.disk.publications)
    } }
    @Test fun priorVersionOneJournalReopensAndUpgradesWithoutReplayingCompletedWork() = runBlocking { fixture { f ->
        f.engine!!.shutdown()
        val legacy = javaClass.getResourceAsStream("/jobs-schema-v1-completed-create.bin")!!.use { it.readBytes() }
        Files.write(f.journal.resolve("jobs.bin"), legacy)
        f.open()
        val snapshot = value(f.workspace.jobs()).single()
        assertEquals(JobId("legacy-completed-create"), snapshot.id); assertEquals(JobState.COMPLETED, snapshot.state)
        assertEquals(ItemState.COMPLETED, snapshot.items.single().state)
        assertEquals(10, java.nio.ByteBuffer.wrap(Files.readAllBytes(f.journal.resolve("jobs.bin")), 32, 4).int)
        assertEquals(0, f.disk.deletions); assertEquals(0, f.disk.renames)
    } }
}
