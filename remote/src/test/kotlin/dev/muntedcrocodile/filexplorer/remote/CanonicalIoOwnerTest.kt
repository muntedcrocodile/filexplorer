package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.concurrent.atomic.AtomicInteger

/** Real private channels/tasks only. Remote Locations are test correlation, NOT server IO. */
class CanonicalIoOwnerTest {
    private val location = Location.Remote(RemoteEndpoint(EndpointId("canonical-test"), RemoteProtocol.SFTP, "example.invalid", 22), AbsolutePath("/test"))
    private fun request(kind: CanonicalIoKind = CanonicalIoKind.INSPECT) = when(kind) {
        CanonicalIoKind.READ -> CanonicalIoRequest(kind, location, offsetBytes = 0)
        CanonicalIoKind.CREATE -> CanonicalIoRequest(kind, location, rawName = "new", creationKind = CreationKind.EMPTY_FILE)
        else -> CanonicalIoRequest(kind, location)
    }
    private fun <T> Outcome<T>.ok(): T = when(this) { is Outcome.Success -> value; is Outcome.Failed -> throw AssertionError(failure.code) }
    private class DiskResource(val channel: FileChannel, val fault: Int = 0) {
        val closes = AtomicInteger()
        fun close() {
            check(closes.incrementAndGet() == 1)
            if(fault == 1) throw IOException("Private fault before native close")
            channel.close()
            if(fault == 2) throw IOException("Private fault after native close")
        }
    }
    @Test fun actualReturnedAddressIsRetainedBeforeForeignContextRefusal() = runBlocking<Unit> {
        val owners = CanonicalIoOwners("canonical-test", OwnedIoRegistry("canonical-test"))
        val owner = owners.reserve(request(CanonicalIoKind.CREATE)).ok()
        val foreign = Location.Remote(location.endpoint.copy(id = EndpointId("foreign-report")), AbsolutePath("/reported"))
        val path = Files.createTempFile("canonical-foreign-result", ".private")
        var actual: DiskResource? = null
        try {
            try {
                owner.call {
                    actual = acquire({ DiskResource(FileChannel.open(path, StandardOpenOption.WRITE)) }, { it.close() })
                    actual!!.channel.write(ByteBuffer.wrap(byteArrayOf(23))); actual!!.channel.force(true)
                    returnedAddress(foreign)
                }
                fail("Out-of-context report cannot succeed")
            } catch (_: IllegalArgumentException) {}
            val fact = owners.inspectCanonicalIo(10).ok().effects.single()
            assertEquals(location, fact.request.location)
            assertEquals(foreign, fact.returnedAddress) // Untrusted attribution only; never followed/adopted.
            assertArrayEquals(byteArrayOf(23), Files.readAllBytes(path))
            assertFalse(actual!!.channel.isOpen); assertEquals(1, actual!!.closes.get())
        } finally { actual?.channel?.close(); Files.delete(path) }
    }
    @Test fun actualProducerCannotJoinItselfAndExternalCleanupWaitsForProducerReturn() = runBlocking<Unit> {
        val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
        val owner = owners.reserve(request()).ok(); val path = Files.createTempFile("canonical-self-join", ".private")
        var actual: DiskResource? = null
        try {
            try {
                withTimeout(3000) { owner.call {
                    actual = acquire({ DiskResource(FileChannel.open(path, StandardOpenOption.WRITE)) }, { it.close() })
                    val refused = coroutineScope { owners.retire(owner) }
                    assertTrue(refused is Outcome.Failed)
                    assertTrue(actual!!.channel.isOpen); assertEquals(0, actual!!.closes.get())
                    assertEquals(1, registry.inspectOwnedIo(10).ok().entries.size)
                } }
                fail("Stop request cannot become healthy producer success")
            } catch (error: CanonicalIoException) { assertEquals(FailureCode.DISCONNECTED, error.failure.code) }
            assertFalse(actual!!.channel.isOpen); assertEquals(1, actual!!.closes.get())
            assertTrue(owners.retire(owner).ok().localResourcesRetired)
            assertTrue(registry.inspectOwnedIo(10).ok().entries.isEmpty())
        } finally { actual?.channel?.close(); Files.delete(path) }
    }
    @Test fun actualChannelCloseAndSameOwnerRetirementReleaseOnlyItsSharedSlot() = runBlocking<Unit> {
        val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
        val other = registry.reserve(OwnedIoOperation.OTHER).ok()
        val owner = owners.reserve(request()).ok(); val path = Files.createTempFile("canonical-owner", ".private")
        var resource: DiskResource? = null
        try {
            owner.call {
                val actual = acquire({ DiskResource(FileChannel.open(path, StandardOpenOption.WRITE)) }, { it.close() }); resource = actual
                actual.channel.write(ByteBuffer.wrap(byteArrayOf(2, 7, 19))); actual.channel.force(true)
            }
            assertTrue(resource!!.channel.isOpen); assertEquals(2, registry.inspectOwnedIo(10).ok().entries.size)
            val receipt = owners.retire(owner).ok()
            assertTrue(receipt.localResourcesRetired); assertEquals(owner.id, receipt.owner)
            assertEquals(0, receipt.actualTasks); assertEquals(0, receipt.heldResources)
            assertFalse(resource!!.channel.isOpen); assertEquals(1, resource!!.closes.get())
            assertArrayEquals(byteArrayOf(2, 7, 19), Files.readAllBytes(path))
            assertEquals(1, registry.inspectOwnedIo(10).ok().entries.size)
            assertEquals(receipt, owners.retire(owner).ok()); assertEquals(1, resource!!.closes.get())
            registry.closed(other)
        } finally { resource?.channel?.close(); Files.delete(path) }
    }
    @Test fun beforeAndAfterNativeCloseFailuresAreStickyWhileIndependentResourcesSettle() = runBlocking<Unit> {
        for(fault in 1..2) {
            val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
            val owner = owners.reserve(request()).ok(); val path = Files.createTempFile("canonical-fault", ".private")
            val resources = ArrayList<DiskResource>()
            try {
                owner.call {
                    resources += acquire({ DiskResource(FileChannel.open(path, StandardOpenOption.READ)) }, { it.close() })
                    resources += acquire({ DiskResource(FileChannel.open(path, StandardOpenOption.READ), fault) }, { it.close() })
                }
                assertTrue(owners.retire(owner) is Outcome.Failed)
                assertFalse(resources[0].channel.isOpen); assertEquals(fault == 1, resources[1].channel.isOpen)
                val fact = owners.inspectCanonicalIo(10).ok().entries.single()
                assertEquals(ObservedReadState.CLOSE_FAILED, fact.phase); assertNotNull(fact.cleanupFailure)
                assertEquals(1, registry.inspectOwnedIo(10).ok().entries.size)
                assertTrue(owners.retire(owner) is Outcome.Failed)
                assertEquals(listOf(1, 1), resources.map { it.closes.get() })
            } finally { resources.forEach { it.channel.close() }; Files.delete(path) } // Test disposal does not repair logical custody.
        }
    }
    @Test fun cancellationWaitsLateActualOpeningAndKnownAddressBeforeClosing() = runBlocking<Unit> {
        val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
        val owner = owners.reserve(request(CanonicalIoKind.CREATE)).ok()
        val opening = CompletableDeferred<Unit>(); val allow = CompletableDeferred<Unit>(); val callback = CompletableDeferred<Unit>()
        val path = Files.createTempFile("canonical-late-open", ".private"); var resource: DiskResource? = null
        val returned = location.copy(path = AbsolutePath("/test/new"))
        try {
            val caller = launch {
                owner.call {
                    val pending=claim<DiskResource>({it.close()})
                    opening.complete(Unit)
                    // Model an actual provider/native result that can return after
                    // cancellation. Capture INSIDE that protected producer, never
                    // at a prompt-cancellable withContext return boundary.
                    withContext(NonCancellable){
                        allow.await()
                        val actual=DiskResource(FileChannel.open(path,StandardOpenOption.WRITE))
                        pending.capture(actual);resource=actual
                        actual.channel.write(ByteBuffer.wrap(byteArrayOf(5)));actual.channel.force(true)
                        returnedAddress(returned);callback.complete(Unit)
                    }
                }
            }
            withTimeout(3000) { opening.await() }
            caller.cancel()
            val closing = async { owners.retire(owner) }
            yield()
            assertFalse(caller.isCompleted); assertFalse(closing.isCompleted)
            assertTrue(owners.inspectCanonicalIo(10).ok().entries.single().actualTaskUnsettled)
            allow.complete(Unit)
            withTimeout(3000) { caller.join(); callback.await(); closing.await().ok() }
            assertEquals(1, resource!!.closes.get()); assertFalse(resource!!.channel.isOpen)
            val snapshot = owners.inspectCanonicalIo(10).ok()
            assertTrue(snapshot.entries.isEmpty()); assertEquals(returned, snapshot.effects.single().returnedAddress)
            assertArrayEquals(byteArrayOf(5), Files.readAllBytes(path))
            assertTrue(registry.inspectOwnedIo(10).ok().entries.isEmpty())
        } finally { allow.complete(Unit); resource?.channel?.close(); Files.delete(path) }
    }
    @Test fun cancellationRemainsPrimaryWhenActualCleanupFails() = runBlocking<Unit> {
        val owners = CanonicalIoOwners("canonical-test", OwnedIoRegistry("canonical-test"))
        val owner = owners.reserve(request()).ok(); val gate = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
        val path = Files.createTempFile("canonical-cancel-fault", ".private"); var resource: DiskResource? = null
        val original = CancellationException("Original cancellation")
        var caught: Throwable? = null
        try {
            val caller = launch {
                try { owner.call {
                    resource = acquire({ DiskResource(FileChannel.open(path, StandardOpenOption.READ), 1) }, { it.close() })
                    entered.complete(Unit); gate.await()
                } } catch(error: Throwable) { caught = error; throw error }
            }
            withTimeout(3000) { entered.await() }; caller.cancel(original); gate.complete(Unit)
            withTimeout(3000) { caller.join() }
            assertTrue(caught is CancellationException)
            assertTrue(generateSequence(caught) { it.cause }.any { it === original })
            assertTrue(generateSequence(caught) { it.cause }.any { it.suppressed.any { marker -> marker.message!!.contains("retained") } })
            assertEquals(ObservedReadState.CLOSE_FAILED, owners.inspectCanonicalIo(10).ok().entries.single().phase)
            assertTrue(owners.retire(owner) is Outcome.Failed); assertEquals(1, resource!!.closes.get())
        } finally { gate.complete(Unit); resource?.channel?.close(); Files.delete(path) }
    }
    @Test fun delayedCallbackCannotArriveAfterClosedAcknowledgement() = runBlocking<Unit> {
        val registry = OwnedIoRegistry("canonical-test")
        val owners = CanonicalIoOwners("canonical-test", registry)
        val owner = owners.reserve(request(CanonicalIoKind.CREATE)).ok()
        val entered = CompletableDeferred<Unit>(); val cancelled = CompletableDeferred<Unit>(); val allow = CompletableDeferred<Unit>()
        val path = Files.createTempFile("canonical-delayed-known-result", ".private")
        var escaped: CanonicalIoProducer? = null; var resource: DiskResource? = null
        try {
            val caller = async { runCatching { owner.call {
                escaped = this
                resource = acquire({ DiskResource(FileChannel.open(path, StandardOpenOption.WRITE)) }, { it.close() })
                coroutineScope { launch {
                    entered.complete(Unit)
                    try { awaitCancellation() }
                    finally { withContext(NonCancellable) {
                        // Model a real known-result callback already in flight. Stop
                        // must cancel its actual task, then join this same child;
                        // a cancellable allow.await() could simply skip the result.
                        cancelled.complete(Unit); allow.await(); returnedAddress(location)
                    } }
                } }
                Unit
            } } }
            withTimeout(3000) { entered.await() }
            val retiring = async { owners.retire(owner) }
            withTimeout(3000) { cancelled.await() }
            assertFalse(retiring.isCompleted); assertFalse(caller.isCompleted)
            val pending = owners.inspectCanonicalIo(10).ok()
            assertTrue(pending.entries.single().actualTaskUnsettled)
            assertEquals(ObservedReadState.CLOSING, pending.entries.single().phase)
            assertNull(pending.effects.single().returnedAddress)
            assertTrue(resource!!.channel.isOpen); assertEquals(0, resource!!.closes.get())
            allow.complete(Unit)
            withTimeout(3000) {
                val failure = caller.await().exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertTrue(retiring.await().ok().localResourcesRetired)
            }
            assertFalse(resource!!.channel.isOpen); assertEquals(1, resource!!.closes.get())
            assertTrue(registry.inspectOwnedIo(10).ok().entries.isEmpty())
            val frozen = owners.inspectCanonicalIo(10).ok().effects.single()
            assertEquals(location, frozen.returnedAddress)
            try { escaped!!.returnedAddress(location.copy(path = AbsolutePath("/late"))); fail() } catch (_: IllegalStateException) { }
            assertEquals(frozen, owners.inspectCanonicalIo(10).ok().effects.single())
        } finally { allow.complete(Unit); resource?.channel?.close(); Files.delete(path) }
    }
    @Test fun stopBeforeProducerStartsAcquiresNothing() = runBlocking<Unit> {
        val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
        val owner = owners.reserve(request()).ok(); var calls = 0
        owner.signalClose()
        try { owner.call { calls++; fail("No work after admission stop") }; fail() } catch (_: IllegalStateException) { }
        assertEquals(0, calls); assertTrue(owners.retire(owner).ok().localResourcesRetired)
        assertTrue(registry.inspectOwnedIo(1).ok().entries.isEmpty())
    }
    @Test fun sameIdAndClosedFactsCannotRetireAnotherActualOwner() = runBlocking<Unit> {
        val owners = CanonicalIoOwners("canonical-test", OwnedIoRegistry("canonical-test"))
        val actual = owners.reserve(request()).ok()
        val fake = object : CanonicalIoOwner {
            override val id = actual.id
            override suspend fun <T> call(produce: suspend CanonicalIoProducer.() -> T): T = error("No producer")
            override fun signalClose() = error("No authority")
        }
        assertEquals(FailureCode.INVALID_INPUT, (owners.retire(fake) as Outcome.Failed).failure.code)
        val other = CanonicalIoOwners("canonical-test", OwnedIoRegistry("canonical-test"))
        assertTrue(other.retire(actual) is Outcome.Failed)
        assertEquals(ObservedReadState.OPENING, owners.inspectCanonicalIo(1).ok().entries.single().phase)
        owners.retire(actual).ok()
    }
    @Test fun allSharedReadWriterAndTotalLimitsApplyBeforeAnyTask() = runBlocking<Unit> {
        for(kind in listOf(CanonicalIoKind.READ, CanonicalIoKind.CREATE, CanonicalIoKind.INSPECT)) {
            val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
            val max = when(kind) { CanonicalIoKind.READ -> 32; CanonicalIoKind.CREATE -> 16; else -> 64 }
            val op = request(kind).operation
            val external = registry.reserve(op).ok()
            val actual = (1 until max).map { owners.reserve(request(kind)).ok() }
            assertEquals(FailureCode.UNSUPPORTED, (owners.reserve(request(kind)) as Outcome.Failed).failure.code)
            assertTrue(owners.inspectCanonicalIo(1000).ok().entries.none { it.actualTaskUnsettled })
            actual.forEach { owners.retire(it).ok() }; registry.closed(external)
        }
    }
    @Test fun closedOwnersDoNotAccumulateButEffectFactsNeverEvict() = runBlocking<Unit> {
        val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
        val path = Files.createTempFile("canonical-effects", ".private")
        try {
            repeat(64) { n ->
                val owner = owners.reserve(request(CanonicalIoKind.CREATE)).ok()
                owner.call {
                    val fd = acquire({ FileChannel.open(path, StandardOpenOption.WRITE) }, { it.close() })
                    fd.write(ByteBuffer.wrap(byteArrayOf(n.toByte()))); fd.force(true)
                    returnedAddress(location.copy(path = AbsolutePath("/actual-$n")))
                }
                assertEquals(1, owners.retire(owner).ok().knownEffectRecords)
            }
            assertTrue(registry.inspectOwnedIo(1000).ok().entries.isEmpty())
            assertEquals(64, owners.inspectCanonicalIo(1000).ok().effects.size)
            assertTrue(owners.reserve(request(CanonicalIoKind.CREATE)) is Outcome.Failed)
            val independent = owners.reserve(request()).ok(); owners.retire(independent).ok()
            assertArrayEquals(byteArrayOf(63), Files.readAllBytes(path))
            val bounded = owners.inspectCanonicalIo(1).ok(); assertTrue(bounded.truncated); assertEquals(1, bounded.effects.size)
            try { (bounded.effects as MutableList).clear(); fail() } catch (_: UnsupportedOperationException) { }
            assertTrue(owners.inspectCanonicalIo(0) is Outcome.Failed); assertTrue(owners.inspectCanonicalIo(1001) is Outcome.Failed)
        } finally { Files.delete(path) }
    }
    @Test fun originalEvidenceProvenanceAndStageFactsAreRetainedWithoutLiveStageAuthority() = runBlocking<Unit> {
        val original = ObjectEvidence("original-object", "original-revision", Metadata.Synthetic(12L, "provider approximation"), unknown())
        val stage = StagedObject("canonical-test", "original-op", location, original)
        val request = CanonicalIoRequest(CanonicalIoKind.WRITE, location, operationId = stage.operationId, stage = stage,
            resume = ResumePoint(original, 0, Digest(ChecksumAlgorithm.SHA256, "0".repeat(64))))
        val owners = CanonicalIoOwners("canonical-test", OwnedIoRegistry("canonical-test")); val owner = owners.reserve(request).ok()
        val saved = owners.inspectCanonicalIo(10).ok().entries.single().request
        assertEquals(request, saved); assertNotSame(stage, saved.stage)
        assertEquals(original, saved.stage!!.initialEvidence); assertEquals(request.resume, saved.resume)
        assertTrue(saved.stage!!.initialEvidence.sizeBytes is Metadata.Synthetic)
        owners.retire(owner).ok()
    }
    @Test fun failedAcquisitionDoesNotInventCleanConstructorRetirement() = runBlocking<Unit> {
        val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
        val owner = owners.reserve(request()).ok()
        try { owner.call { acquire<Any>({ throw IOException("Partial constructor unavailable") }, {}) }; fail() } catch (_: IOException) { }
        assertEquals(ObservedReadState.CLOSE_FAILED, owners.inspectCanonicalIo(10).ok().entries.single().phase)
        assertTrue(owners.retire(owner) is Outcome.Failed)
        assertEquals(1, registry.inspectOwnedIo(10).ok().entries.size)
    }
    @Test fun detachedProducerCannotAcquireAndBlockedActualCloseStaysInspectable() = runBlocking<Unit> {
        val owners = CanonicalIoOwners("canonical-test", OwnedIoRegistry("canonical-test"))
        val owner = owners.reserve(request()).ok()
        val path = Files.createTempFile("canonical-detached", ".private")
        val closeStarted = CompletableDeferred<Unit>(); val closeAllowed = CompletableDeferred<Unit>()
        val unrelated = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var actual: FileChannel? = null; var rogueAcquisitions = 0
        try {
            owner.call {
                val producer = this
                val denied = unrelated.async {
                    try { producer.acquire({ rogueAcquisitions++; Any() }, {}); false }
                    catch (_: IllegalStateException) { true }
                }
                assertTrue(denied.await())
                actual = acquire({ FileChannel.open(path, StandardOpenOption.READ) }, {
                    closeStarted.complete(Unit); closeAllowed.await(); it.close()
                })
            }
            val pending = async { owners.retire(owner) }
            withTimeout(3000) { closeStarted.await() }
            assertTrue(actual!!.isOpen); assertFalse(pending.isCompleted); assertEquals(0, rogueAcquisitions)
            val facts = withTimeout(3000) { withContext(Dispatchers.Default) { owners.inspectCanonicalIo(1).ok() } }
            assertEquals(ObservedReadState.CLOSING, facts.entries.single().phase)
            assertEquals(1, facts.entries.single().resources)
            closeAllowed.complete(Unit); withTimeout(3000) { pending.await().ok() }
            assertFalse(actual!!.isOpen)
        } finally { closeAllowed.complete(Unit); unrelated.cancel(); actual?.close(); Files.delete(path) }
    }
    @Test fun failedSignalStillSettlesActualChannelOnceAndKeepsFailure() = runBlocking<Unit> {
        val owners = CanonicalIoOwners("canonical-test", OwnedIoRegistry("canonical-test"))
        val owner = owners.reserve(request()).ok(); val path = Files.createTempFile("canonical-signal", ".private")
        var actual: DiskResource? = null; var signals = 0
        try {
            owner.call { actual = acquire({ DiskResource(FileChannel.open(path, StandardOpenOption.READ)) }, { it.close() }, {
                signals++; throw IOException("Signal not confirmed")
            }) }
            owner.signalClose(); assertEquals(1, signals)
            assertTrue(owners.retire(owner) is Outcome.Failed); assertFalse(actual!!.channel.isOpen)
            assertTrue(owners.retire(owner) is Outcome.Failed); assertEquals(1, actual!!.closes.get()); assertEquals(1, signals)
            assertEquals(ObservedReadState.CLOSE_FAILED, owners.inspectCanonicalIo(10).ok().entries.single().phase)
        } finally { actual?.channel?.close(); Files.delete(path) }
    }
    @Test fun invalidOriginalRequestRefusesBeforeSharedReservation() = runBlocking<Unit> {
        val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
        val invalid = request(CanonicalIoKind.READ).copy(expected = ObjectEvidence("x".repeat(16385), null))
        assertEquals(FailureCode.INVALID_INPUT, (owners.reserve(invalid) as Outcome.Failed).failure.code)
        assertTrue(registry.inspectOwnedIo(1000).ok().entries.isEmpty())
        assertTrue(owners.inspectCanonicalIo(1000).ok().entries.isEmpty())
    }

    @Test fun actualLazyTaskIsCapturedBeforeItsExecutorMayStart() = runBlocking<Unit> {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val queued = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                executor.execute { queued.complete(Unit); check(release.await(3, java.util.concurrent.TimeUnit.SECONDS)); block.run() }
            }
        }
        val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry, dispatcher)
        val owner = owners.reserve(request()).ok(); var acquisitions = 0
        try {
            val caller = async { try { owner.call { acquisitions++ }; false } catch (_: IllegalStateException) { true } }
            withTimeout(3000) { queued.await() }
            val fact = owners.inspectCanonicalIo(10).ok().entries.single()
            assertTrue(fact.actualTaskUnsettled); assertEquals(0, acquisitions)
            owner.signalClose(); release.countDown()
            assertTrue(withTimeout(3000) { caller.await() })
            assertEquals(0, acquisitions); assertTrue(owners.retire(owner).ok().localResourcesRetired)
            assertTrue(registry.inspectOwnedIo(10).ok().entries.isEmpty())
        } finally { release.countDown(); executor.shutdown(); check(executor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)) }
    }

    @Test fun actualResourceCallbackCapturesBeforeAwaitAndUnfulfilledClaimNeverRetires() = runBlocking<Unit> {
        val registry = OwnedIoRegistry("canonical-test"); val owners = CanonicalIoOwners("canonical-test", registry)
        val owner = owners.reserve(request()).ok(); val path = Files.createTempFile("canonical-capture", ".private")
        val captured = CompletableDeferred<Unit>(); val cancelled = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val closes = AtomicInteger()
        var actual: FileChannel? = null
        var actualJob: Job? = null
        var caller: Deferred<Result<Unit>>? = null
        var retiring: Deferred<Outcome<CanonicalIoRetirement>>? = null
        try {
            caller = async { runCatching { owner.call {
                val slot = claim<FileChannel>({ check(closes.incrementAndGet() == 1); it.close() })
                // This callback occurs in actual producer IO, BEFORE its awaited result.
                withContext(Dispatchers.IO) {
                    actual = slot.capture(FileChannel.open(path, StandardOpenOption.READ))
                    actualJob = currentCoroutineContext()[Job]
                    captured.complete(Unit)
                    try { awaitCancellation() }
                    finally { withContext(NonCancellable) {
                        // Retirement really cancels this producer. Keep its SAME
                        // finalizer live until an explicit release, rather than
                        // assume a cancellable await survives cancellation/yield.
                        cancelled.complete(Unit); release.await()
                    } }
                }
            } } }
            withTimeout(3000) { captured.await() }
            assertEquals(1, owners.inspectCanonicalIo(10).ok().entries.single().resources)
            assertTrue(actual!!.isOpen); assertFalse(caller.isCompleted)
            retiring = async { owners.retire(owner) }
            withTimeout(3000) { cancelled.await() }
            assertTrue(actualJob!!.isCancelled); assertFalse(actualJob!!.isCompleted)
            assertFalse(retiring.isCompleted); assertFalse(caller.isCompleted)
            val pending = owners.inspectCanonicalIo(10).ok().entries.single()
            assertTrue(pending.actualTaskUnsettled); assertEquals(1, pending.resources)
            assertTrue(actual!!.isOpen); assertEquals(0, closes.get())
            assertEquals(1, registry.inspectOwnedIo(10).ok().entries.size)
            release.complete(Unit)
            withTimeout(3000) {
                val failure = caller.await().exceptionOrNull()
                assertTrue(failure is CancellationException); assertFalse(failure is TimeoutCancellationException)
                retiring.await().ok()
            }
            assertFalse(actual!!.isOpen); assertEquals(1, closes.get())
            assertTrue(registry.inspectOwnedIo(10).ok().entries.isEmpty())
            val unfulfilled = owners.reserve(request()).ok()
            try { unfulfilled.call { claim<FileChannel>({ it.close() }); Unit }; fail() } catch (_: CanonicalIoException) { }
            assertTrue(owners.retire(unfulfilled) is Outcome.Failed)
            assertEquals(ObservedReadState.CLOSE_FAILED, owners.inspectCanonicalIo(10).ok().entries.single().phase)
            assertEquals(1, registry.inspectOwnedIo(10).ok().entries.size)
        } finally {
            release.complete(Unit)
            withContext(NonCancellable) { caller?.join(); retiring?.join() }
            actual?.close(); Files.delete(path)
        }
    }

    @Test fun swallowedAcquisitionFailureCannotReturnHealthyProducerSuccess() = runBlocking<Unit> {
        val owners = CanonicalIoOwners("canonical-test", OwnedIoRegistry("canonical-test"))
        val owner = owners.reserve(request()).ok(); val path = Files.createTempFile("canonical-swallowed", ".private")
        var actual: FileChannel? = null
        try {
            try {
                owner.call {
                    actual = acquire({ FileChannel.open(path, StandardOpenOption.WRITE) }, { it.close() })
                    actual!!.write(ByteBuffer.wrap(byteArrayOf(17))); actual!!.force(true)
                    try { acquire<Any>({ throw IOException("Acquisition failed") }, {}) } catch (_: IOException) { }
                    "Must not become successful metadata"
                }
                fail("Latched acquisition failure must refuse success")
            } catch (error: CanonicalIoException) { assertEquals(FailureCode.AMBIGUOUS_OUTCOME, error.failure.code) }
            assertFalse(actual!!.isOpen); assertArrayEquals(byteArrayOf(17), Files.readAllBytes(path))
            val fact = owners.inspectCanonicalIo(10).ok().entries.single()
            assertEquals(1, fact.uncapturedClaims); assertEquals(ObservedReadState.CLOSE_FAILED, fact.phase)
        } finally { actual?.close(); Files.delete(path) }
    }

}
