package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Scripted structural holders ONLY. No bytes, actual FD/transport/task-join or settlement
 * proof is simulated. Issuer retains every holder; facade must never silently close it. */
class OwnedStrictReadDispatchTest {
    @Test fun privateAdmissionNeverFallsBackToOtherwiseAvailableGenericStrictPort() = runBlocking {
        val p = Probe()
        val fake = object : PrivateReadAdmission {}
        val result = files(p).openReadPrivateStrict(request(), fake) { error("No private issuer accepted this subject") }
        assertEquals(FailureCode.UNSUPPORTED, (result as Outcome.Failed).failure.code)
        assertEquals(0, p.opens); assertEquals(0, p.old); assertEquals(0, p.observations)
        assertTrue(p.held.isEmpty())
    }
    @Test fun distinctPrivatePortReceivesSameOpaqueSubjectAndCommonUnusedOpeningValidation() = runBlocking {
        val p = Probe(); val actual = object : PrivateReadAdmission {}; var calls = 0
        val backend = object : StorageBackend by p {
            override fun supportsPrivateOwnedStrictRead() = true
            override suspend fun openReadPrivateOwnedStrict(input: StrictReadRequest, subject: PrivateReadAdmission,
                retain: (OwnedStrictRead) -> Unit): Outcome<Unit> {
                calls++
                if (subject !== actual) return Outcome.Failed(Failure(FailureCode.DENIED, "Foreign test issuer subject"))
                return p.action(input, retain)
            }
        }
        val facade = BackendFileWorkspace(BackendRegistry(listOf(backend)))
        assertEquals(FailureCode.DENIED, (facade.openReadPrivateStrict(request(), object : PrivateReadAdmission {}) {} as Outcome.Failed).failure.code)
        var received = false
        assertTrue(facade.openReadPrivateStrict(request(), actual) { received = true } is Outcome.Success)
        assertTrue(received); assertEquals(2, calls); assertEquals(0, p.opens); assertEquals(0, p.old)
        assertHeld(p)
    }
    private val a = StrictReadId("00000000-0000-0000-0000-000000000001")
    private val b = StrictReadId("00000000-0000-0000-0000-000000000002")
    private fun request(cap: Long = 4, offset: Long = 0) = StrictReadRequest(SourceObject(
        Location.Local(AbsolutePath("/raw %2F/雪")), ObjectEvidence("original-object", "original-revision",
            Metadata.Synthetic(4, "original size provenance"), Metadata.Reported(Instant.EPOCH))), cap, offset)
    private inner class Lease(val original: StrictReadRequest) : OwnedStrictRead {
        override var id = a
        var snapshotId = a; var chosen = original; var state = StrictReadState.OPENING
        var bytes = 0L; var calls = 0L; var closeCalls = 0
        var eof = false; var receipt: StrictReadReceipt? = null
        override fun snapshot() = StrictReadSnapshot(snapshotId, chosen, state, bytes, calls, eof, receipt)
        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = error("No scripted byte success")
        override suspend fun finish(): Outcome<StrictReadReceipt> = error("No scripted receipt success")
        override fun abort() = error("Facade must not abandon issuer custody")
        override suspend fun closeAndJoin(): Outcome<Unit> {
            closeCalls++; return Outcome.Failed(Failure(FailureCode.IO, "Scripted holder remains owned; no real close proof"))
        }
    }
    private inner class Probe(val support: Boolean = true, override val id: String = "strict-probe") : StorageBackend by LocalStorageBackend() {
        var opens = 0; var resolutions = 0; var old = 0; var observations = 0; var supportCalls = 0
        val held = mutableListOf<Lease>()
        var action: suspend (StrictReadRequest, (OwnedStrictRead) -> Unit) -> Outcome<Unit> = { input, retain ->
            val actual = own(input); retain(actual); actual.state = StrictReadState.OPEN; Outcome.Success(Unit)
        }
        fun own(input: StrictReadRequest) = Lease(input).also { held += it }
        override fun accepts(location: Location): Boolean { resolutions++; return true }
        override fun supportsOwnedStrictRead(): Boolean { supportCalls++; return support }
        override suspend fun inspect(location: Location): Outcome<DirectoryEntry> { observations++; error("Unowned preliminary inspect") }
        override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> { old++; error("Legacy fallback") }
        override suspend fun openReadObserved(source: ObservedPathSource, offset: Long): Outcome<ContentReader> { old++; error("Observed fallback") }
        override suspend fun openReadOwnedObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> { old++; error("Owned observed fallback") }
        override suspend fun openReadOwnedStrict(request: StrictReadRequest, retain: (OwnedStrictRead) -> Unit): Outcome<Unit> {
            opens++; return action(request, retain)
        }
    }
    private fun files(probe: Probe, io: CoroutineDispatcher = Dispatchers.IO) = BackendFileWorkspace(BackendRegistry(listOf(probe)), io = io)
    private fun assertHeld(probe: Probe) { assertTrue(probe.held.isNotEmpty()); assertTrue(probe.held.all { it.closeCalls == 0 }); assertEquals(0, probe.old); assertEquals(0, probe.observations) }

    @Test fun pureCapOffsetArchiveAndUnavailableGatesPrecedeDispatchAcquisitionAndMetadata() = runBlocking {
        val p = Probe(); val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = error("Pure refusal dispatched")
        }
        val f = files(p, dispatcher)
        val inputs = listOf(request(0), request(offset = 1), request().let { it.copy(source = it.source.copy(location = Location.Archive(it.source.location, "member"))) })
        for (input in inputs) assertEquals(FailureCode.UNSUPPORTED, (f.openReadStrict(input) { error("Unexpected owner") } as Outcome.Failed).failure.code)
        assertEquals(0, p.resolutions); assertEquals(0, p.opens)
        val unsupported = Probe(false)
        assertEquals(FailureCode.UNSUPPORTED, (files(unsupported, dispatcher).openReadStrict(request()) {} as Outcome.Failed).failure.code)
        assertEquals(1, unsupported.supportCalls); assertEquals(0, unsupported.opens); assertEquals(0, unsupported.observations)
    }
    @Test fun missingAndAmbiguousRouteDoNotInvokeAnAcquisition() = runBlocking {
        assertEquals(FailureCode.UNSUPPORTED, (BackendFileWorkspace(BackendRegistry(emptyList())).openReadStrict(request()) {} as Outcome.Failed).failure.code)
        val first = Probe(id = "first"); val second = Probe(id = "second")
        assertEquals(FailureCode.INVALID_INPUT, (BackendFileWorkspace(BackendRegistry(listOf(first, second))).openReadStrict(request()) {} as Outcome.Failed).failure.code)
        assertEquals(0, first.opens + second.opens); assertEquals(0, first.supportCalls + second.supportCalls)
    }
    @Test fun backendDefaultsRefuseEvenWhenPureAvailabilityIsOverridden() = runBlocking {
        val plain = LocalStorageBackend()
        assertFalse(plain.supportsOwnedStrictRead())
        assertEquals(FailureCode.UNSUPPORTED, (plain.openReadOwnedStrict(request()) { error("Default callback") } as Outcome.Failed).failure.code)
        val backend = object : StorageBackend by plain {
            override fun supportsOwnedStrictRead() = true
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> = error("Default forwarded legacy")
        }
        assertEquals(FailureCode.UNSUPPORTED, (BackendFileWorkspace(BackendRegistry(listOf(backend))).openReadStrict(request()) { error("Default callback") } as Outcome.Failed).failure.code)
    }
    @Test fun fullOriginalRequestAndIssuerOwnershipPrecedeConsumerCallback() = runBlocking {
        val p = Probe(); val chosen = request(); var captured: OwnedStrictRead? = null
        assertTrue(files(p).openReadStrict(chosen) { actual ->
            assertTrue(p.held.any { it === actual }); assertEquals(StrictReadState.OPENING, actual.snapshot().state)
            assertEquals(chosen, actual.snapshot().request); captured = actual
        } is Outcome.Success)
        assertNotNull(captured); assertNotSame(chosen, captured!!.snapshot().request)
        assertEquals(chosen.source, captured!!.snapshot().request.source); assertHeld(p)
    }
    @Test fun genuinePortRefusalIsPreservedWithOrWithoutAnAcceptedHolder() = runBlocking {
        for (callback in listOf(false, true)) {
            val p = Probe(); p.action = { input, retain -> if (callback) retain(p.own(input)); Outcome.Failed(Failure(FailureCode.DENIED, "Port refuses")) }
            assertEquals(FailureCode.DENIED, (files(p).openReadStrict(request()) {} as Outcome.Failed).failure.code)
            if (callback) assertHeld(p) else assertTrue(p.held.isEmpty())
        }
    }
    @Test fun missingForeignDuplicateAndUnopenedHoldersCannotFabricateSuccess() = runBlocking {
        for (mode in listOf("missing", "foreign-id", "foreign-request", "duplicate", "unopened")) {
            val p = Probe(); var accepted = 0
            p.action = { input, retain ->
                if (mode != "missing") {
                    val lease = p.own(input)
                    if (mode == "foreign-id") lease.snapshotId = b
                    if (mode == "foreign-request") lease.chosen = input.copy(maxObservedBytes = 8)
                    try { retain(lease); if (mode == "duplicate") retain(p.own(input)) } catch (_: Exception) { /* Hostile issuer swallows structural refusal. */ }
                    if (mode != "unopened") lease.state = StrictReadState.OPEN
                }
                Outcome.Success(Unit)
            }
            assertEquals(mode, FailureCode.IO, (files(p).openReadStrict(request()) { accepted++ } as Outcome.Failed).failure.code)
            assertEquals(if (mode in listOf("duplicate", "unopened")) 1 else 0, accepted)
            if (p.held.isNotEmpty()) assertHeld(p)
        }
    }
    @Test fun readyStateCannotChangeIdRequestOrPerformByteWork() = runBlocking {
        for (mode in listOf("id", "request", "bytes", "calls", "eof", "receipt")) {
            val p = Probe(); p.action = { input, retain ->
                val lease = p.own(input); retain(lease); lease.state = StrictReadState.OPEN
                when (mode) {
                    "id" -> { lease.id = b; lease.snapshotId = b }
                    "request" -> lease.chosen = input.copy(offsetBytes = 1)
                    "bytes" -> { lease.bytes = 1; lease.calls = 1 }
                    "calls" -> lease.calls = 1
                    "eof" -> { lease.calls = 1; lease.eof = true }
                    "receipt" -> lease.receipt = StrictReadReceipt(a, input, null, null, 0, 0, false, emptyList())
                }; Outcome.Success(Unit)
            }
            assertEquals(FailureCode.IO, (files(p).openReadStrict(request()) {} as Outcome.Failed).failure.code); assertHeld(p)
        }
    }
    @Test fun throwingOrCancelledConsumerKeepsPrimaryAndIssuerHolderEvenIfIssuerSwallowsIt() = runBlocking {
        for (primary in listOf(IllegalStateException("Controlled consumer"), CancellationException("Controlled cancellation"))) for (replace in listOf(false, true)) {
            val p = Probe(); p.action = { input, retain ->
                val lease = p.own(input); try { retain(lease) } catch (_: Throwable) { /* Deliberately hostile issuer. */ }
                if (replace) throw IllegalArgumentException("Issuer must not replace consumer failure")
                lease.state = StrictReadState.OPEN; Outcome.Success(Unit)
            }
            try { files(p).openReadStrict(request()) { throw primary }; fail("Consumer primary swallowed") }
            catch (actual: Throwable) {
                // Coroutine stack recovery may copy standard exceptions with ORIGINAL as cause.
                assertEquals(primary.javaClass, actual.javaClass)
                var current: Throwable? = actual; var original = false
                repeat(16) { if (current === primary) original = true; current = current?.cause?.takeUnless { it === current } }
                assertTrue("Original consumer primary lost", original)
            }
            assertHeld(p)
        }
    }
    @Test fun cancelledAcquisitionRetainsActualHolderWithoutFacadeCleanup() = runBlocking {
        val p = Probe(); val retained = CompletableDeferred<Unit>(); var actual: OwnedStrictRead? = null
        p.action = { input, retain -> val lease = p.own(input); retain(lease); retained.complete(Unit); awaitCancellation() }
        val operation = launch { files(p).openReadStrict(request()) { actual = it } }
        retained.await(); operation.cancelAndJoin(); assertNotNull(actual); assertHeld(p)
    }
    @Test fun concurrentIssuerCallbacksStillAcceptExactlyOneAndRetainBothIssuerHolders() = runBlocking {
        val p = Probe(); val accepted = java.util.concurrent.atomic.AtomicInteger()
        p.action = { input, retain ->
            val holders = listOf(p.own(input), p.own(input))
            coroutineScope {
                holders.map { actual -> launch(Dispatchers.Default) { try { retain(actual) } catch (_: Exception) {} } }.joinAll()
            }
            holders.forEach { it.state = StrictReadState.OPEN }; Outcome.Success(Unit)
        }
        assertEquals(FailureCode.IO, (files(p).openReadStrict(request()) { accepted.incrementAndGet() } as Outcome.Failed).failure.code)
        assertEquals(1, accepted.get()); assertEquals(2, p.held.size); assertHeld(p)
    }
    private class Caller : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.put(block) }
        fun next() = queue.poll(5, TimeUnit.SECONDS) ?: error("Controlled return did not arrive")
    }
    @Test fun cancelledReadyReturnDeliveryKeepsIssuerAndConsumerReferences() = runBlocking {
        val p = Probe(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        p.action = { input, retain -> val lease = p.own(input); retain(lease); entered.complete(Unit); release.await(); lease.state = StrictReadState.OPEN; Outcome.Success(Unit) }
        val caller = Caller(); var actual: OwnedStrictRead? = null
        val operation = async(caller) { files(p).openReadStrict(request()) { actual = it } }
        caller.next().run(); entered.await() // First caller dispatch has RETURNED before ready is released.
        release.complete(Unit); val delivery = caller.next(); assertEquals(StrictReadState.OPEN, actual!!.snapshot().state)
        operation.cancel(); delivery.run()
        while (!operation.isCompleted) caller.next().run()
        try { operation.await(); fail("Cancelled reply delivered") } catch (_: CancellationException) {}
        assertHeld(p); assertSame(p.held.single(), actual)
    }
}
