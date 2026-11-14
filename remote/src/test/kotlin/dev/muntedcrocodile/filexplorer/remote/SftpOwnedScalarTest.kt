package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.SocketAddress
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real B1 constructors/unconnected native sockets/task retirement. Scripted attributes
 * are explicitly NOT authentication, protocol metadata, root/browser or Android proof. */
class SftpOwnedScalarTest {
    private class ProbeSocket(private val fault: String? = null) : OwnedSshSocket() {
        val closes = AtomicInteger(); val connects = AtomicInteger()
        override fun connect(endpoint: SocketAddress, timeout: Int) { connects.incrementAndGet(); throw IOException("Network forbidden in scalar host test") }
        override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)
        override fun closeNativeSocket() {
            closes.incrementAndGet()
            if(fault == "before") throw IOException("Before actual native close")
            super.closeNativeSocket()
            if(fault == "after") throw IOException("After actual native close")
        }
        fun teardown() = super.closeNativeSocket() // Never repairs logical failed close facts.
    }
    private val credentials = AtomicInteger()
    private val profile: SftpProfile get() {
        val wire = ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use {
            it.writeInt(11); it.writeBytes("ssh-ed25519"); it.writeInt(32); it.write(ByteArray(32))
        } }.toByteArray()
        return SftpProfile(RemoteEndpoint(EndpointId("scalar-script-only"), RemoteProtocol.SFTP, "example.invalid", 22), "test",
            listOf(SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 " + Base64.getEncoder().encodeToString(wire))),
            SftpCredentials { credentials.incrementAndGet(); error("No credential acquisition") }, 1000)
    }
    private fun location(path: String = "/") = Location.Remote(profile.endpoint, AbsolutePath(path))
    private fun attrs() = FileAttributes.Builder().withType(FileMode.Type.DIRECTORY).withPermissions(0x1c0)
        .withSize(0).withAtimeMtime(11, 13).withUIDGID(17, 19).build()
    private fun <T> Outcome<T>.ok(): T = when(this) { is Outcome.Success -> value; is Outcome.Failed -> throw AssertionError(failure.code) }
    private fun unsupported(value: Outcome<*>) = assertEquals(FailureCode.UNSUPPORTED, (value as Outcome.Failed).failure.code)
    private class Kit(fault: String? = null, val limit: Int = 64) {
        val sockets = CopyOnWriteArrayList<ProbeSocket>()
        val custody = SftpOwnedCustody(limit, { ProbeSocket(fault).also { sockets += it } }, { _, _ -> })
        fun teardown() = sockets.forEach { it.teardown() }
    }
    @Test fun scriptedMetadataUsesActualEarlyClientAndTypedRetirementButAdvertisesNoData() = runBlocking<Unit> {
        val kit = Kit(); val captured = ArrayList<SftpConnection>(); var scriptCalls = 0
        val backend = SftpStorageBackend.scalarForTests(listOf(profile), SftpStorageBackend.ScalarTestHooks(kit.custody,
            captured = { c, opening ->
                assertTrue(opening.snapshot().clientCaptured); assertFalse(opening.snapshot().constructorReturned)
                assertSame(c, kit.custody.connections().single()); captured += c
            }, scriptedAttributes = { scriptCalls++; attrs() }))
        try {
            val root = backend.inspect(location()).ok()
            assertEquals(location(), root.location); assertEquals("/", root.rawName)
            assertEquals(Metadata.Reported(EntryType.DIRECTORY), root.metadata.type)
            assertEquals(Metadata.Reported(PosixMode(0x1c0)), root.metadata.mode)
            assertEquals(Metadata.Reported(Principal(17, null)), root.metadata.owner)
            assertNull(root.evidence.objectToken); assertNull(root.evidence.revisionToken)
            assertTrue(backend.parent(location()).ok() is ParentNavigation.Boundary)
            assertEquals(location("/a"), (backend.parent(location("/a/b")).ok() as ParentNavigation.Available).location)
            assertEquals(3, captured.size); assertEquals(3, scriptCalls)
            val caps = backend.capabilities(location()).ok()
            assertEquals(Capability.entries.toSet(), caps.values.keys); assertTrue(caps.values.values.all { it is CapabilitySupport.Unavailable })
            assertTrue(backend.observedPathCapabilities().isEmpty()); assertTrue(backend.observedPathInterpretations().isEmpty())
            assertFalse(backend.supportsOwnedStrictRead()); assertEquals(3, kit.sockets.size)
            assertEquals(0, credentials.get()); assertTrue(kit.sockets.all { it.connects.get() == 0 && it.closes.get() == 1 })
            assertTrue(backend.inspectOwnedIo(1000).ok().entries.isEmpty()); assertTrue(backend.inspectCanonicalIo(1000).ok().entries.isEmpty())
            assertEquals(0, kit.custody.reservedCount())
        } finally { backend.close(); kit.teardown() }
    }
    @Test fun everyDataEffectAndInheritedPortRefusesBeforeAnyConstructionOrCallback() = runBlocking<Unit> {
        val kit = Kit(); var captures = 0; var scripts = 0; var callbacks = 0
        val backend = SftpStorageBackend.scalarForTests(listOf(profile), SftpStorageBackend.ScalarTestHooks(kit.custody,
            captured = { _, _ -> captures++ }, scriptedAttributes = { scripts++; attrs() }))
        val loc = location(); val evidence = ObjectEvidence("test-input-only-object", "test-input-only-revision")
        val source = SourceObject(loc, evidence); val stage = StagedObject(backend.id, "op", loc, evidence)
        val binding = DirectoryBinding(DirectoryIdentity(loc, "test-input-only-directory"))
        val observed = ObservedPathSource(loc, PathObservation("test", evidence, EntryMetadata()), ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
        val parent = ObservedPathDirectory(loc, observed.expected)
        try {
            val events = ArrayList<ListingEvent>(); unsupported(backend.list(loc) { events += it })
            assertTrue(events.single() is ListingEvent.Incomplete)
            unsupported(backend.openRead(loc, evidence, 0)); unsupported(backend.openRead(loc, null, 1))
            unsupported(backend.openReadOwnedStrict(StrictReadRequest(source, 10)) { callbacks++ })
            for(kind in CreationKind.entries) { unsupported(backend.create(loc, "new", kind)); unsupported(backend.create(binding, "new", kind, MutationGuarantee.CHECKED)) }
            unsupported(backend.stage(loc, "op")); unsupported(backend.stage(binding, "op", MutationGuarantee.CHECKED))
            unsupported(backend.openWrite(stage, null)); unsupported(backend.openWrite(stage, ResumePoint(evidence, 0, Digest(ChecksumAlgorithm.SHA256, "0".repeat(64)))))
            unsupported(backend.releaseStage(stage))
            for(policy in MutationGuarantee.entries) {
                unsupported(backend.rename(source, loc, "new", DestinationExpectation.Absent, policy))
                unsupported(backend.rename(source, binding, "new", DestinationExpectation.Absent, policy))
                unsupported(backend.publish(stage, evidence, loc, "new", DestinationExpectation.Absent, policy))
                unsupported(backend.publish(stage, evidence, binding, "new", DestinationExpectation.Absent, policy))
                unsupported(backend.delete(source, policy))
                unsupported(backend.createLink(loc, "link", LinkTarget.Symbolic("raw"), policy))
                unsupported(backend.createLink(binding, "link", LinkTarget.Hard(source), policy))
                unsupported(backend.cleanupPublishedStage(stage, evidence, source, binding, policy))
            }
            unsupported(backend.syncDirectory(binding)); unsupported(backend.setMode(source, PosixMode(0x180)))
            unsupported(backend.setOwner(source, 1, 2)); unsupported(backend.setModified(source, Instant.EPOCH))
            unsupported(backend.inspectObservedFile(observed, false)); unsupported(backend.openReadObserved(observed))
            unsupported(backend.openReadOwnedObserved(ObservedReadRequest(observed, Instant.EPOCH, 10)) { callbacks++ })
            unsupported(backend.openCreateObserved(ObservedPathCreateRequest(parent, "new", "op", observed.interpretation, 10, 100)) { callbacks++ })
            unsupported(backend.openReplaceOwnedObserved(ObservedPathReplaceRequest(observed, parent, "op", 10, 100)) { callbacks++ })
            unsupported(backend.createFileObserved(parent, "new", "op", 10) { callbacks++ })
            unsupported(backend.createFileObserved(parent, "new", "op", 10, false, observed.interpretation) { callbacks++ })
            unsupported(backend.createFileObserved(parent, "new", "op", 10, false, ObservedPathInterpretation.REPORTED_REGULAR_FILE) { callbacks++ })
            unsupported(backend.openWriteObserved(ObservedPathOutput(backend.id, "op", loc)))
            unsupported(backend.openReplaceObserved(observed))
            unsupported(backend.renameObserved(observed, parent, "new", ObservedPathDestinationExpectation.Absent, 10, false) { callbacks++ })
            unsupported(backend.deleteObserved(observed, 10))
            assertEquals(0, captures); assertEquals(0, scripts); assertEquals(0, credentials.get()); assertEquals(0, callbacks)
            assertTrue(kit.sockets.isEmpty()); assertEquals(0, kit.custody.reservedCount())
            assertTrue(backend.inspectOwnedIo(1000).ok().entries.isEmpty())
        } finally { backend.close(); kit.teardown() }
    }
    @Test fun ordinaryPublicConstructorsKeepTheirOriginalObservedDeclarations() {
        for(backend in listOf(SftpStorageBackend(listOf(profile)), SftpStorageBackend(listOf(profile), ObservedRemoteLimits()))) try {
            assertEquals(setOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION), backend.observedPathInterpretations())
            assertEquals(setOf(ObservedPathVerb.READ, ObservedPathVerb.READ_OWNED, ObservedPathVerb.CREATE_FILE_OWNED, ObservedPathVerb.REPLACE_FILE_OWNED), backend.observedPathCapabilities())
        } finally { backend.close() }
        SftpStorageBackend.ownedScalarOnly(listOf(profile)).also { assertTrue(it.observedPathCapabilities().isEmpty()); it.close() }
    }
    @Test fun cancelledWaiterRetainsActualProducerUntilGateAndTypedCloseFinish() = runBlocking<Unit> {
        val kit = Kit(); val entered = CompletableDeferred<Unit>(); val proceed = CompletableDeferred<Unit>(); var actual: SftpConnection? = null
        val cancelled = CompletableDeferred<Unit>(); var actualProducer: Job? = null
        var originalOpening: SftpClientOpening? = null
        val backend = SftpStorageBackend.scalarForTests(listOf(profile), SftpStorageBackend.ScalarTestHooks(kit.custody,
            captured = { c, opening -> actual = c; originalOpening = opening },
            beforeConnect = { c ->
                assertSame(actual, c); actualProducer = currentCoroutineContext()[Job]; entered.complete(Unit)
                try { awaitCancellation() }
                finally {
                    // The original producer observes cancellation but still owns a
                    // pending finally block. Inspect custody before its actual join.
                    withContext(NonCancellable) { cancelled.complete(Unit); proceed.await() }
                }
            }, scriptedAttributes = { attrs() }))
        try {
            val caller = async { backend.inspect(location()) }
            withTimeout(3000) { entered.await() }; caller.cancel()
            withTimeout(3000) { cancelled.await() }
            assertTrue(actualProducer!!.isCancelled); assertFalse(actualProducer!!.isCompleted)
            assertFalse(caller.isCompleted)
            val fact = backend.inspectCanonicalIo(10).ok().entries.single()
            assertTrue(fact.actualTaskUnsettled); assertEquals(1, backend.inspectOwnedIo(10).ok().entries.size)
            // Typed transport may already retire while the OUTER producer still waits.
            // Its original opening retains the SAME constructor-captured client, and the
            // canonical resource/task remain held; transport membership is not task proof.
            assertTrue(originalOpening!!.snapshot().clientCaptured); assertNotNull(actual)
            assertEquals(1, fact.resources)
            proceed.complete(Unit); withTimeout(3000) { caller.join() }
            assertTrue(caller.isCancelled); assertTrue(actualProducer!!.isCompleted)
            assertTrue(backend.inspectOwnedIo(10).ok().entries.isEmpty())
            assertEquals(1, kit.sockets.single().closes.get()); assertEquals(0, kit.sockets.single().connects.get()); assertEquals(0, credentials.get())
        } finally { proceed.complete(Unit); backend.close(); kit.teardown() }
    }
    @Test fun closeStopsAdmissionWithoutClearingActualPendingTaskOrWaitingUnderMonitor() = runBlocking<Unit> {
        val kit = Kit(); val entered = CompletableDeferred<Unit>(); val proceed = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>(); var cancellationObserved = false; var actualProducer: Job? = null
        val backend = SftpStorageBackend.scalarForTests(listOf(profile), SftpStorageBackend.ScalarTestHooks(kit.custody,
            beforeConnect = {
                actualProducer = currentCoroutineContext()[Job]
                entered.complete(Unit)
                try { awaitCancellation() }
                catch(cancel: CancellationException) { cancellationObserved = true; throw cancel }
                finally {
                    // Stop must cancel the actual producer. Retain a real pending
                    // finally block so task/resource custody is checked before join,
                    // without racing an already completed cooperative await.
                    withContext(NonCancellable) { cancelled.complete(Unit); proceed.await() }
                }
            }, scriptedAttributes = { attrs() }))
        try {
            val work = async { backend.inspect(location()) }; withTimeout(3000) { entered.await() }
            CompletableFuture.runAsync { backend.close() }.get(1, TimeUnit.SECONDS)
            withTimeout(3000) { cancelled.await() }
            assertTrue(cancellationObserved); assertTrue(actualProducer!!.isCancelled)
            assertTrue(backend.inspectOwnedIo(10).ok().entries.isNotEmpty()); assertFalse(work.isCompleted)
            assertTrue(backend.inspectCanonicalIo(10).ok().entries.single().actualTaskUnsettled)
            assertEquals(FailureCode.DISCONNECTED, (backend.inspect(location()) as Outcome.Failed).failure.code)
            assertEquals(1, kit.sockets.size)
            proceed.complete(Unit)
            try { withTimeout(3000) { work.await() }; fail("Actual producer cancellation must propagate") }
            catch(cancel: CancellationException) { assertFalse(cancel is TimeoutCancellationException) }
            assertTrue(work.isCancelled); assertTrue(actualProducer!!.isCompleted)
            assertTrue(backend.inspectOwnedIo(10).ok().entries.isEmpty()); assertEquals(0, kit.sockets.single().connects.get())
            assertEquals(1, kit.sockets.single().closes.get()); assertEquals(0, kit.custody.reservedCount()); assertEquals(0, credentials.get())
        } finally { proceed.complete(Unit); backend.close(); kit.teardown() }
    }
    @Test fun constructorCaptureFailureOrCancellationKeepsSameActualOpeningInspectable() = runBlocking<Unit> {
        for(original in listOf(IOException("Injected capture failure"), CancellationException("Injected capture cancellation"))) {
            val kit = Kit(); var actual: SftpConnection? = null; var opening: SftpClientOpening? = null
            val backend = SftpStorageBackend.scalarForTests(listOf(profile), SftpStorageBackend.ScalarTestHooks(kit.custody,
                captured = { c, held -> actual = c; opening = held; throw original }))
            try {
                try {
                    val outcome = backend.inspect(location())
                    assertTrue(original !is CancellationException); assertTrue(outcome is Outcome.Failed)
                } catch(cancel: CancellationException) { assertTrue(generateSequence<Throwable>(cancel) { it.cause }.any { it === original }) }
                assertNotNull(actual); assertTrue(opening!!.snapshot().clientCaptured); assertSame(original, opening!!.primaryFailure())
                assertEquals(SftpClientOpening.Phase.HELD, opening!!.awaitRetirement().phase)
                assertEquals(ObservedReadState.CLOSE_FAILED, backend.inspectOwnedIo(10).ok().entries.single().phase)
                assertEquals(1, backend.inspectCanonicalIo(10).ok().entries.size)
                repeat(2) { backend.close() }; assertEquals(1, kit.sockets.single().closes.get())
                assertEquals(0, kit.sockets.single().connects.get()); assertEquals(0, credentials.get())
            } finally { backend.close(); kit.teardown() }
        }
    }
    @Test fun beforeAndAfterRawCloseFaultsRetainOwnerDespiteActualSocketClosure() = runBlocking<Unit> {
        for(fault in listOf("before", "after")) {
            val kit = Kit(fault)
            val backend = SftpStorageBackend.scalarForTests(listOf(profile), SftpStorageBackend.ScalarTestHooks(kit.custody, scriptedAttributes = { attrs() }))
            try {
                assertEquals(FailureCode.AMBIGUOUS_OUTCOME, (backend.inspect(location()) as Outcome.Failed).failure.code)
                val io = backend.inspectOwnedIo(10).ok().entries.single()
                assertEquals(ObservedReadState.CLOSE_FAILED, io.phase)
                assertEquals(if(fault == "after") true else false, kit.sockets.single().isClosed)
                assertEquals(1, kit.sockets.single().closes.get())
                repeat(2) { backend.close() }; assertEquals(1, kit.sockets.single().closes.get())
                assertEquals(0, kit.sockets.single().connects.get()); assertEquals(0, credentials.get())
            } finally { backend.close(); kit.teardown() }
        }
    }
    @Test fun constructorRunsOutsideBackendAndRegistryMonitors() = runBlocking<Unit> {
        val kit = Kit(); val captured = CountDownLatch(1); val proceed = CountDownLatch(1)
        lateinit var backend: SftpStorageBackend
        backend = SftpStorageBackend.scalarForTests(listOf(profile), SftpStorageBackend.ScalarTestHooks(kit.custody,
            captured = { c, opening ->
                assertSame(c, kit.custody.connections().single()); assertTrue(opening.snapshot().clientCaptured)
                captured.countDown(); check(proceed.await(3, TimeUnit.SECONDS))
            }, scriptedAttributes = { attrs() }))
        try {
            val task = async { backend.inspect(location()) }
            withContext(Dispatchers.IO) { check(captured.await(3, TimeUnit.SECONDS)) }
            CompletableFuture.runAsync { backend.close(); assertEquals(1, kit.custody.reservedCount()); backend.inspectOwnedIo(1).ok() }.get(1, TimeUnit.SECONDS)
            assertFalse(task.isCompleted); assertTrue(backend.inspectOwnedIo(10).ok().entries.isNotEmpty())
            proceed.countDown(); assertTrue(withTimeout(3000) { task.await() } is Outcome.Failed)
            assertEquals(0, kit.sockets.single().connects.get())
        } finally { proceed.countDown(); backend.close(); kit.teardown() }
    }
    @Test fun typedTransportCapacityRefusalIsUntouchedNoAllocationButNotOperationSuccess() = runBlocking<Unit> {
        val kit = Kit(limit = 1); val untouched = kit.custody.reserve()
        val backend = SftpStorageBackend.scalarForTests(listOf(profile), SftpStorageBackend.ScalarTestHooks(kit.custody, scriptedAttributes = { attrs() }))
        try {
            assertTrue(backend.inspect(location()) is Outcome.Failed)
            assertTrue(kit.sockets.isEmpty()); assertEquals(0, credentials.get())
            assertTrue(backend.inspectOwnedIo(10).ok().entries.isEmpty())
            assertEquals(1, kit.custody.reservedCount())
        } finally { untouched.retire(); backend.close(); kit.teardown() }
    }
}
