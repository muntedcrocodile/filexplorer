package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey

private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Unexpected ${failure.code}") }
class RuntimeOwnerTest {
    private inner class Fixture {
        val parent = Files.createTempDirectory("app-runtime-")
        val root = parent.resolve("runtime")
        val user = Files.createDirectory(parent.resolve("user"))
        val destination = Files.createDirectory(user.resolve("destination"))
        val disk = DiskBackend()
        val cryptoCalls = AtomicInteger()
        val keys = object : CredentialKeys {
            override fun create(id: String): SecretKey { cryptoCalls.incrementAndGet(); error("No implicit crypto") }
            override fun existing(id: String): SecretKey { cryptoCalls.incrementAndGet(); error("No implicit crypto") }
        }
        var owner: ApplicationRuntimeOwner? = null
        fun assembly(checkpoint: suspend (String) -> Unit = {}, fault: (String) -> Unit = {}, beforeClose: suspend (String) -> Unit = {}) = RuntimeAssembly({ root }, { listOf(disk) },
            { FileJobJournal(it.resolve("host-journal")) }, keys, checkpoint, fault, beforeClose)
        fun newOwner(checkpoint: suspend (String) -> Unit = {}, fault: (String) -> Unit = {}) = ApplicationRuntimeOwner(assembly(checkpoint, fault)).also { owner = it }
        fun location(path: Path) = disk.location(path)
        suspend fun source(path: Path) = disk.inspect(location(path)).ok().let { SourceObject(it.location, it.evidence) }
        suspend fun binding() = disk.inspect(location(destination)).ok().let { DirectoryBinding(DirectoryIdentity(it.location, it.evidence.objectToken!!)) }
        suspend fun done(runtime: ApplicationRuntime, id: JobId): JobSnapshot = withTimeout(5000) {
            var result: JobSnapshot
            do { delay(2); result = runtime.withServices { files.jobs().ok().first { it.id == id } } }
            while (result.state in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING))
            result
        }
        suspend fun cleanup() { owner?.shutdown(); Files.walk(parent).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private suspend fun fixture(block: suspend (Fixture) -> Unit) { val f = Fixture(); try { withTimeout(20_000) { block(f) } } finally { f.cleanup() } }

    @Test fun actualServiceTaskCannotCancelJoinItsOwnRuntimeThroughNCOrBlockingContext()=runBlocking { fixture { f->
        val owner=f.newOwner();val runtime=owner.open().ok()
        withTimeout(2000){runtime.withServices {
            val denial=owner.shutdown() as Outcome.Failed;assertEquals(FailureCode.CONFLICT,denial.failure.code)
            withContext(NonCancellable){assertEquals(FailureCode.CONFLICT,(owner.shutdown() as Outcome.Failed).failure.code)}
            runBlocking(NonCancellable){assertEquals(FailureCode.CONFLICT,(owner.shutdown() as Outcome.Failed).failure.code)}
            assertEquals(RuntimePhase.OPEN,owner.state.value.phase)
            assertSame(runtime,owner.currentRuntime().ok())
        }}
        assertEquals(RuntimePhase.OPEN,owner.state.value.phase)
        owner.shutdown().ok();assertEquals(RuntimePhase.CLOSED,owner.state.value.phase)
    } }

    @Test fun currentRuntimeNeverAcquiresAndCannotRebindAnOldReviewAfterReopen() = runBlocking { fixture { f ->
        val owner = f.newOwner()
        assertTrue(owner.currentRuntime() is Outcome.Failed); assertFalse(Files.exists(f.root))
        val original = owner.open().ok(); assertSame(original, owner.currentRuntime().ok())
        val file = Files.writeString(f.user.resolve("original"), "real bytes")
        val review = original.withServices {
            val source = files.inspect(f.location(file)).ok(); val parent = files.inspect(f.location(f.destination)).ok()
            operations!!.prepare(dev.muntedcrocodile.filexplorer.operations.OperationOffer.Copy(listOf(source), parent)).ok()
        }
        owner.shutdown().ok(); assertTrue(owner.currentRuntime() is Outcome.Failed)
        val reopened = owner.open().ok(); assertNotSame(original, reopened)
        assertTrue(reopened.withServices { operations!!.submit(review) } is Outcome.Failed)
        assertTrue(reopened.withServices { files.jobs().ok() }.isEmpty()); assertFalse(Files.exists(f.destination.resolve("original")))
    } }

    @Test fun discardedOuterArchiveHandlesStayDiscoverableAndExplicitlyReleasable() = runBlocking { fixture { f ->
        val input = Files.writeString(f.user.resolve("input"), "owned actual bytes")
        val archive = f.user.resolve("input.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("file.txt")); zip.write("member bytes".toByteArray()); zip.closeEntry()
        }
        val runtime = f.newOwner().open().ok()
        suspend fun discard(action: suspend RuntimeServices.() -> String) {
            val registered = CompletableDeferred<Unit>()
            val caller = launch { runtime.withServices { action(); registered.complete(Unit); awaitCancellation() } }
            registered.await(); caller.cancelAndJoin()
        }
        discard { archives.create(listOf(CreationSource("file.txt", f.source(input))), ArchiveFormat.ZIP, "created.zip", ArchiveConsent.EXPLICIT_STAGING) }
        runtime.withServices {
            val output = archives.ownedResources().single(); assertEquals(OwnedArchiveKind.OUTPUT, output.kind); assertFalse(output.submissionHeld)
            archives.releaseUnsubmitted(output.id).ok(); assertTrue(archives.ownedResources().isEmpty())
        }
        val source = f.source(archive)
        discard { archives.open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING) }
        runtime.withServices {
            val session = archives.ownedResources().single(); assertEquals(OwnedArchiveKind.SESSION, session.kind)
            archives.closeSession(session.id); assertTrue(archives.ownedResources().isEmpty())
        }
        val session = runtime.withServices { archives.open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING) }
        val member = runtime.withServices { archives.members(session).single() }
        discard { archives.materialize(session, member) }
        runtime.withServices {
            val output = archives.ownedResources().single { it.kind == OwnedArchiveKind.OUTPUT }
            archives.releaseUnsubmitted(output.id).ok(); archives.closeSession(session)
            assertTrue(archives.ownedResources().isEmpty())
        }
        assertEquals("owned actual bytes", Files.readString(input))
        assertFalse(Files.walk(f.root.resolve("archives")).use { paths -> paths.anyMatch { it.fileName.toString().startsWith("archive-") } })
    } }

    @Test fun archiveWrapperFreezesCreateInputsAndPasswordBeforeItsDispatch() = runBlocking { fixture { f ->
        val input = Files.writeString(f.user.resolve("file"), "exact authorized bytes")
        val runtime = f.newOwner().open(RuntimeConfiguration(jobs = JobPolicy(MutationGuarantee.CHECKED))).ok()
        // Borrow only for this controlled test of the wrapper's own entry boundary.
        val archives = runtime.withServices { archives }
        val initial = archives.create(listOf(CreationSource("file", f.source(input))), ArchiveFormat.ZIP, "hold.zip", ArchiveConsent.EXPLICIT_STAGING)
        val copied = archives.submitCopy(initial, f.location(f.destination), f.binding()).ok(); f.done(runtime, copied)
        val zipSource = f.source(f.destination.resolve("hold.zip"))
        val session = archives.open(zipSource.location, zipSource.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val holder = launch { archives.withSession(session) { entered.complete(Unit); release.await() } }
        entered.await()
        val inputs = mutableListOf(CreationSource("original.txt", f.source(input)))
        val password = "original-pass".toCharArray()
        val created = async(start = CoroutineStart.UNDISPATCHED) {
            archives.create(inputs, ArchiveFormat.ZIP, "encrypted.zip", ArchiveConsent.EXPLICIT_STAGING, password)
        }
        inputs.clear(); password.fill('x'); release.complete(Unit); holder.join()
        val output = created.await()
        assertTrue(password.all { it == 'x' }) // Caller-owned array was never wiped.
        val binding = f.binding()
        val descendants = mutableListOf<DirectoryIdentity>()
        val selected = binding.copy(descendants = descendants)
        val boundEntered = CompletableDeferred<Unit>(); val boundRelease = CompletableDeferred<Unit>()
        val boundHolder = launch { archives.withSession(session) { boundEntered.complete(Unit); boundRelease.await() } }
        boundEntered.await()
        val submitted = async(start = CoroutineStart.UNDISPATCHED) { archives.submitCopy(output, f.location(f.destination), selected).ok() }
        descendants += binding.anchor // Invalid caller mutation after the authorized empty chain.
        boundRelease.complete(Unit); boundHolder.join()
        val job = submitted.await(); f.done(runtime, job)
        assertEquals(binding, archives.retained().single { it.id == output }.request.expectedDestinationDirectory)
        assertTrue(archives.ownedResources().single { it.id == output }.submissionHeld)
        assertTrue(archives.releaseUnsubmitted(output) is Outcome.Failed)
        val encrypted = f.source(f.destination.resolve("encrypted.zip"))
        val opened = archives.open(encrypted.location, encrypted.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING, "original-pass".toCharArray())
        val member = archives.members(opened).single(); assertEquals("original.txt", member.location.memberPath)
        val bytes = archives.materialize(opened, member)
        val readback = archives.submitCopy(bytes, f.location(f.destination), f.binding()).ok(); f.done(runtime, readback)
        assertEquals("exact authorized bytes", Files.readString(f.destination.resolve("original.txt")))
        archives.releaseCompleted(bytes).ok(); archives.closeSession(opened); archives.closeSession(session)
        archives.releaseCompleted(initial).ok(); archives.releaseCompleted(output).ok()
    } }

    @Test fun requestedOnlyStableOwnerHasRealStoresAndNoAutomaticUserIoCryptoOrRemoteRoutes() = runBlocking { fixture { f ->
        val owner = f.newOwner(); assertEquals(RuntimePhase.CLOSED, owner.state.value.phase); assertFalse(Files.exists(f.root))
        val runtime = owner.open().ok(); assertSame(runtime, owner.open().ok()); assertEquals(0, f.disk.inspections); assertEquals(0, f.disk.listedDirectories); assertEquals(0, f.cryptoCalls.get())
        runtime.withServices {
            assertTrue(files.jobs().ok().isEmpty()); assertTrue(workspace.state.value.tabs.isEmpty()); assertTrue(editor.drafts().ok().isEmpty())
            assertTrue((connections.list() as ConnectionResult.Success).value.isEmpty()); assertTrue(terminal is TerminalAvailability.Unavailable)
            val remote = Location.Remote(RemoteEndpoint(EndpointId("not-approved"), RemoteProtocol.SFTP, "example.invalid", 22), AbsolutePath("/"))
            assertEquals(FailureCode.UNSUPPORTED, (files.inspect(remote) as Outcome.Failed).failure.code)
        }
        val changed = RuntimeConfiguration(jobs = JobPolicy(MutationGuarantee.CHECKED))
        assertEquals(FailureCode.CONFLICT, (owner.open(changed) as Outcome.Failed).failure.code)
        assertEquals(MutationGuarantee.CONDITIONAL, owner.state.value.configuration!!.jobs.mutationGuarantee)
        owner.shutdown().ok(); owner.shutdown().ok(); assertEquals(RuntimePhase.CLOSED, owner.state.value.phase)
        val again = owner.open(changed).ok(); assertNotSame(runtime, again)
        assertTrue(runCatching { runtime.withServices { files.jobs() } }.isFailure)
    } }
    @Test fun realWorkspaceDraftConnectionsAndCompletedJobReopenWithoutListingOrCommandReplay() = runBlocking { fixture { f ->
        val file = Files.writeString(f.user.resolve("file"), "real source\r\nβ")
        val owner = f.newOwner(); var runtime = owner.open().ok()
        val tab = runtime.withServices { workspace.openTab(f.location(f.user)).ok() }
        val draft = runtime.withServices { (editor.open(f.location(file)).ok() as OpenedDocument.Editable).id }
        runtime.withServices { editor.edit(draft, TextRange(0, 4), "EDIT").ok(); workspace.savePreset("technical", tab).ok() }
        runtime.withServices { assertTrue(connections.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV, "example.invalid", 443), TrustApproval.EXPLICIT_CALLER_APPROVAL) is ConnectionResult.Success) }
        val job = runtime.withServices { files.submit(OperationRequest.Checksum(listOf(f.source(file)), ChecksumAlgorithm.SHA256)).ok() }; assertEquals(JobState.COMPLETED, f.done(runtime, job).state)
        owner.shutdown().ok(); val count = f.disk.inspections; val listed = f.disk.listedDirectories
        runtime = owner.open().ok(); assertEquals(count, f.disk.inspections); assertEquals(listed, f.disk.listedDirectories)
        runtime.withServices {
            assertEquals(tab, workspace.state.value.tabs.single().state.id); assertEquals("EDIT source\r\nβ", editor.snapshot(draft).ok().text)
            assertEquals("technical", workspace.state.value.presets.single().name)
            assertEquals(1, (connections.list() as ConnectionResult.Success).value.size); assertEquals(JobState.COMPLETED, files.jobs().ok().single().state)
        }
        assertEquals(0, f.cryptoCalls.get())
    } }
    @Test fun allPartialAcquisitionBoundariesReleaseRealOwners() = runBlocking { fixture { f ->
        for (boundary in listOf("root", "connections", "editor", "workspace", "archives", "jobs")) {
            val broken = f.newOwner(checkpoint = { if (it == boundary) error("injected acquisition failure") })
            assertTrue(broken.open() is Outcome.Failed)
            val replacement = f.newOwner(); replacement.open().ok(); replacement.shutdown().ok()
        }
    } }
    @Test fun cancellationAtCompletedAssemblyBoundaryClosesActualLocksAndEngine() = runBlocking { fixture { f ->
        val entered = CompletableDeferred<Unit>()
        val owner = f.newOwner(checkpoint = { if (it == "jobs") { entered.complete(Unit); awaitCancellation() } })
        val opening = launch { owner.open() }; entered.await(); opening.cancelAndJoin()
        assertEquals(RuntimePhase.CLOSED, owner.state.value.phase)
        f.newOwner().open().ok()
    } }
    @Test fun duplicateOwnerAndMissingOrCorruptCommittedStateNeverResetToEmpty() = runBlocking { fixture { f ->
        val first = f.newOwner(); first.open().ok()
        val duplicate = ApplicationRuntimeOwner(f.assembly()); assertTrue(duplicate.open() is Outcome.Failed)
        first.shutdown().ok(); Files.delete(f.root.resolve("workspace/workspace.bin"))
        assertTrue(f.newOwner().open() is Outcome.Failed); assertFalse(Files.exists(f.root.resolve("workspace/workspace.bin")))
    } }
    @Test fun corruptDraftFailsAssemblyAndPreservesRecord() = runBlocking { fixture { f ->
        val owner = f.newOwner(); val runtime = owner.open().ok(); val file = Files.writeString(f.user.resolve("file"), "text")
        val draft = runtime.withServices { (editor.open(f.location(file)).ok() as OpenedDocument.Editable).id }
        owner.shutdown().ok(); val path = f.root.resolve("drafts/draft-${draft.value}.bin"); val corrupt = byteArrayOf(1,2,3)
        Files.write(path, corrupt); assertTrue(f.newOwner().open() is Outcome.Failed); assertArrayEquals(corrupt, Files.readAllBytes(path))
    } }
    @Test fun shutdownCancelsOwnedReaderOperationBeforeClosingStores() = runBlocking { fixture { f ->
        val file = Files.writeString(f.user.resolve("file"), "bytes"); val owner = f.newOwner(); val runtime = owner.open().ok()
        val source = f.source(file); val entered = CompletableDeferred<Unit>(); val closed = CompletableDeferred<Unit>()
        f.disk.beforeRead = { _, _ -> entered.complete(Unit); awaitCancellation() }; f.disk.afterReadClose = { closed.complete(Unit) }
        val action = launch { runtime.withServices { files.openRead(source.location, source.expected).ok().use { it.read(ByteArray(8)) } } }
        entered.await(); owner.shutdown().ok(); closed.await(); action.join(); assertTrue(action.isCancelled)
        f.newOwner().open().ok()
    } }
    @Test fun failedShutdownCannotBecomeSuccessOnSecondCallOrAllowReplacement() = runBlocking { fixture { f ->
        val actual = f.assembly().assemble(RuntimeConfiguration()); val facilities = actual.withServices { this }
        var attempts = 0
        val owner = ApplicationRuntimeOwner(RuntimeAssembler { ApplicationRuntime(facilities) { attempts++; if (attempts == 1) error("injected close failure") else actual.shutdown() } })
        try {
            owner.open().ok(); assertTrue(owner.shutdown() is Outcome.Failed); assertEquals(RuntimePhase.FAILED, owner.state.value.phase)
            assertTrue(owner.shutdown() is Outcome.Failed); assertEquals(1, attempts)
            assertTrue(owner.open() is Outcome.Failed)
            assertTrue(ApplicationRuntimeOwner(f.assembly()).open() is Outcome.Failed) // actual root still owned
        } finally { actual.shutdown() }
    } }
    @Test fun actualArchivePreparedCopyUsesRealJobAndCompletedCleanup() = runBlocking { fixture { f ->
        val input = Files.writeString(f.user.resolve("file"), "actual archive input")
        val owner = f.newOwner(); val runtime = owner.open(RuntimeConfiguration(jobs = JobPolicy(MutationGuarantee.CHECKED))).ok()
        val handle = runtime.withServices { archives.create(listOf(CreationSource("file.txt", f.source(input))), ArchiveFormat.ZIP, "created.zip", ArchiveConsent.EXPLICIT_STAGING) }
        val job = runtime.withServices { archives.submitCopy(handle, f.location(f.destination), f.binding()).ok() }
        assertEquals(JobState.COMPLETED, f.done(runtime, job).state)
        val record = runtime.withServices { archives.retained().single() }; assertEquals(job, record.job); assertEquals(MutationGuarantee.CHECKED, record.attemptPolicy)
        assertEquals(MutationGuarantee.CHECKED, runtime.withServices { submittedPolicy(job).ok().mutationGuarantee })
        val output = f.destination.resolve("created.zip"); assertTrue(Files.size(output) > 0)
        runtime.withServices { archives.releaseCompleted(handle).ok(); assertTrue(archives.retained().isEmpty()) }
        val source = f.source(output); val opened = runtime.withServices { archives.open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING) }
        assertEquals(1, runtime.withServices { archives.members(opened).size })
        runtime.withServices { archives.closeSession(opened) }
        assertEquals("actual archive input", Files.readString(input))
    } }
    @Test fun conditionalArchiveCopyDoesNotDowngradeAndUncertainInputSurvivesReopen() = runBlocking { fixture { f ->
        val input = Files.writeString(f.user.resolve("file"), "retain input")
        val owner = f.newOwner(); var runtime = owner.open().ok()
        val handle = runtime.withServices { archives.create(listOf(CreationSource("file", f.source(input))), ArchiveFormat.ZIP, "out.zip", ArchiveConsent.EXPLICIT_STAGING) }
        val job = runtime.withServices { archives.submitCopy(handle, f.location(f.destination), f.binding()).ok() }
        assertEquals(JobState.NEEDS_ATTENTION, f.done(runtime, job).state)
        assertTrue(runtime.withServices { archives.releaseCompleted(handle) } is Outcome.Failed)
        val retained = runtime.withServices { archives.retained().single() }; val source = retained.request.sources.single()
        owner.shutdown().ok(); assertTrue(Files.exists(f.disk.path(source.location)))
        runtime = owner.open(RuntimeConfiguration(jobs = JobPolicy(MutationGuarantee.CHECKED))).ok()
        runtime.withServices { assertTrue(submittedPolicy(job) is Outcome.Failed); assertEquals(MutationGuarantee.CONDITIONAL, archives.retained().single().attemptPolicy); assertEquals(JobState.NEEDS_ATTENTION, files.jobs().ok().single().state); assertTrue(archives.reconciliationRequired); assertEquals(job, archives.reconcile(handle).ok().job) }
        assertTrue(runCatching { runtime.withServices { archives.create(listOf(CreationSource("file", f.source(input))), ArchiveFormat.ZIP, "new.zip", ArchiveConsent.EXPLICIT_STAGING) } }.isFailure)
        assertTrue(Files.exists(f.disk.path(source.location)))
    } }
    @Test fun retentionFailureBeforeAndAfterRenamePoisonsAllFollowingEffects() = runBlocking { fixture { f ->
        for (point in listOf("before-rename", "after-rename")) {
            var fail = false
            val owner = f.newOwner(fault = { if (fail && it == point) error("injected private commit failure") })
            val runtime = owner.open(RuntimeConfiguration(jobs = JobPolicy(MutationGuarantee.CHECKED))).ok()
            val input = Files.writeString(f.user.resolve("file-$point"), "preserve")
            val handle = runtime.withServices { archives.create(listOf(CreationSource("file", f.source(input))), ArchiveFormat.ZIP, "out.zip", ArchiveConsent.EXPLICIT_STAGING) }
            fail = true
            assertTrue(runCatching { runtime.withServices { archives.submitCopy(handle, f.location(f.destination), f.binding()) } }.isFailure)
            val pubs = f.disk.publications
            runtime.withServices {
                assertTrue(archives.retentionPoisoned); assertEquals(handle, archives.retained().single().id); assertNull(archives.retained().single().job)
                assertTrue(runCatching { archives.submitCopy(handle, f.location(f.destination), f.binding()) }.isFailure)
                assertTrue(runCatching { archives.reconcile(handle) }.isFailure)
                assertTrue(runCatching { archives.releaseCompleted(handle) }.isFailure)
                assertTrue(files.jobs().ok().isEmpty())
            }
            assertEquals(pubs, f.disk.publications); owner.shutdown().ok()
            assertTrue(Files.walk(f.root.resolve("archives")).use { it.anyMatch { p -> p.fileName.toString() == "out.zip" } })
            // Separate app-private runtime per fault case, preserving the first one's evidence.
            if (point == "before-rename") {
                Files.move(f.root, f.parent.resolve("retained-before"))
            }
        }
    } }
    @Test fun cancellationWithFailedCleanupPropagatesOriginalAndRetainsFailedOwnership() = runBlocking { fixture { f ->
        val cancellation = CancellationException("cancelled request")
        var failCleanup = true
        val owner = ApplicationRuntimeOwner(f.assembly(checkpoint = { if (it == "jobs") throw cancellation },
            beforeClose = { if (failCleanup && it == "jobs") error("injected cleanup failure") }))
        var captured: CancellationException? = null
        try {
            // Already on IO: do not rely on a later dispatcher cancellation check to hide a bad Outcome.
            withContext(Dispatchers.IO) { try { owner.open(); fail("Cancellation must propagate") } catch (e: CancellationException) { captured = e } }
            assertTrue(generateSequence(captured as Throwable?) { it.cause }.take(16).any { it === cancellation }); assertEquals(RuntimePhase.FAILED, owner.state.value.phase)
            assertTrue(owner.open() is Outcome.Failed); assertTrue(owner.shutdown() is Outcome.Failed)
            assertTrue(ApplicationRuntimeOwner(f.assembly()).open() is Outcome.Failed)
        } finally {
            failCleanup = false
            val marker = retainedOwnership(captured!!)!!
            (marker.ownership as ResourceStack).close() // test-only explicit cleanup, owner remains failed
        }
        assertEquals(RuntimePhase.FAILED, owner.state.value.phase)
    } }
    @Test fun actualJobIdBindingFailureRetainsIdBytesAndReconcilesActualReopenedQueue() = runBlocking { fixture { f ->
        for (point in listOf("before-rename", "after-rename")) {
            var armed = false; var commits = 0
            val owner = f.newOwner(fault = { if (armed && it == point && ++commits == 2) error("tracking commit failure") })
            var runtime = owner.open(RuntimeConfiguration(jobs = JobPolicy(MutationGuarantee.CHECKED))).ok()
            val input = Files.writeString(f.user.resolve("input-$point"), "real admitted bytes")
            val handle = runtime.withServices { archives.create(listOf(CreationSource("file", f.source(input))), ArchiveFormat.ZIP, "admitted.zip", ArchiveConsent.EXPLICIT_STAGING) }
            armed = true
            assertTrue(runCatching { runtime.withServices { archives.submitCopy(handle, f.location(f.destination), f.binding()) } }.isFailure)
            val record = runtime.withServices { archives.retained().single() }
            assertNotNull(record.job); assertEquals(AdmissionPhase.UNKNOWN, record.phase)
            assertEquals(JobState.COMPLETED, f.done(runtime, record.job!!).state)
            val privateInput = f.disk.path(record.request.sources.single().location)
            assertArrayEquals(Files.readAllBytes(privateInput), Files.readAllBytes(f.destination.resolve("admitted.zip")))
            val pubs = f.disk.publications
            runtime.withServices {
                assertTrue(runCatching { archives.submitCopy(handle, f.location(f.destination), f.binding()) }.isFailure)
                assertTrue(runCatching { archives.reconcile(handle) }.isFailure)
                assertTrue(runCatching { archives.releaseCompleted(handle) }.isFailure)
            }
            assertEquals(pubs, f.disk.publications); owner.shutdown().ok(); assertTrue(Files.exists(privateInput))
            runtime = f.newOwner().open().ok()
            val reconciled = runtime.withServices { archives.reconcile(handle).ok() }
            assertEquals(record.request, reconciled.request); assertEquals(record.job, reconciled.job)
            assertTrue(runtime.withServices { archives.releaseCompleted(handle) } is Outcome.Failed) // no reconstructed pathname adoption
            assertTrue(Files.exists(privateInput)); f.owner!!.shutdown().ok()
            if (point == "before-rename") { Files.move(f.root, f.parent.resolve("retained-job")); Files.delete(f.destination.resolve("admitted.zip")) }
        }
    } }
    @Test fun missingAndCorruptRetentionStateBlocksEffectsAndPreservesActualPriorBytes() = runBlocking { fixture { f ->
        for (missing in listOf(true, false)) {
            val owner = f.newOwner(); var runtime = owner.open().ok()
            val input = Files.writeString(f.user.resolve("input-$missing"), "retain uncertain")
            val handle = runtime.withServices { archives.create(listOf(CreationSource("file", f.source(input))), ArchiveFormat.ZIP, "keep.zip", ArchiveConsent.EXPLICIT_STAGING) }
            val job = runtime.withServices { archives.submitCopy(handle, f.location(f.destination), f.binding()).ok() }
            f.done(runtime, job); val source = runtime.withServices { archives.retained().single().request.sources.single() }
            owner.shutdown().ok(); val state = f.root.resolve("archives/admissions.bin")
            if (missing) Files.delete(state) else Files.write(state, byteArrayOf(4, 2))
            runtime = f.newOwner().open().ok()
            runtime.withServices {
                assertTrue(archives.reconciliationRequired); assertTrue(archives.retentionPoisoned)
                assertTrue(runCatching { archives.reconcile(handle) }.isFailure)
                assertTrue(runCatching { archives.releaseCompleted(handle) }.isFailure)
                assertTrue(runCatching { archives.create(listOf(CreationSource("file", f.source(input))), ArchiveFormat.ZIP, "new.zip", ArchiveConsent.EXPLICIT_STAGING) }.isFailure)
                assertEquals(job, files.jobs().ok().single().id)
            }
            assertTrue(Files.exists(f.disk.path(source.location)))
            if (missing) assertFalse(Files.exists(state)) else assertArrayEquals(byteArrayOf(4, 2), Files.readAllBytes(state))
            f.owner!!.shutdown().ok()
            if (missing) Files.move(f.root, f.parent.resolve("missing-retention"))
        }
    } }
    @Test fun interruptedReleaseIntentCannotBeChangedIntoCleanupPermission() = runBlocking { fixture { f ->
        val owner = f.newOwner(); val runtime = owner.open().ok()
        val input = Files.writeString(f.user.resolve("file"), "exact retention evidence")
        val handle = runtime.withServices { archives.create(listOf(CreationSource("file", f.source(input))), ArchiveFormat.ZIP, "keep.zip", ArchiveConsent.EXPLICIT_STAGING) }
        val job = runtime.withServices { archives.submitCopy(handle, f.location(f.destination), f.binding()).ok() }
        f.done(runtime, job); val record = runtime.withServices { archives.retained().single() }; owner.shutdown().ok()
        ArchiveAdmissions(f.root.resolve("archives")).use { it.commit(listOf(record.copy(phase = AdmissionPhase.RELEASING))) }
        val reopened = f.newOwner().open().ok()
        assertTrue(reopened.withServices { archives.reconcile(handle) } is Outcome.Failed)
        assertEquals(AdmissionPhase.RELEASING, reopened.withServices { archives.retained().single().phase })
        assertTrue(Files.exists(f.disk.path(record.request.sources.single().location)))
    } }

}
