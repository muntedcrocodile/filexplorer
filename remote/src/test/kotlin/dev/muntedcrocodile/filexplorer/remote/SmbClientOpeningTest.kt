package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** Actual unconnected native sockets/client constructors/tasks; no SMB auth/protocol proof. */
class SmbClientOpeningTest {
    private val profile=SmbProfile(RemoteEndpoint(EndpointId("canonical-smb-constructor"),RemoteProtocol.SMB3,"example.invalid",445,"share"),SmbCredentials{error("No credentials")})
    private class Probe(private val fault:Int=0):OwnedSmbSocket("example.invalid",445,1000){
        val closes=AtomicInteger()
        override fun connect(address:SocketAddress,timeout:Int){error("Network forbidden")}
        override fun connect(address:SocketAddress)=connect(address,0)
        override fun closeNativeSocket(){closes.incrementAndGet();if(fault==1)throw IOException("Before native close");super.closeNativeSocket();if(fault==2)throw IOException("After native close")}
        fun teardown()=super.closeNativeSocket()
    }
    @Test fun capturesSameClientBeforeGettersAndRetiresOnlyActualOwnedGraph()=runBlocking {
        val raw=Probe();val held=SmbOwnedCustody(1){raw};val opening=SmbClientOpening();var captured:SmbConnection?=null
        try {
            val actual=SmbConnection.owned(profile,{},held,opening){c->assertSame(c,held.connections().single());captured=c}
            assertSame(actual,captured);assertEquals(0,raw.closes.get())
            withTimeout(3000){opening.retire()};assertEquals(1,raw.closes.get());assertTrue(held.connections().isEmpty())
            opening.retire();assertEquals(1,raw.closes.get())
        }finally{raw.teardown()}
    }
    @Test fun beforeAndAfterNativeCloseFailuresRetainSameClientAndDoNotRetry()=runBlocking {
        for(fault in 1..2){val raw=Probe(fault);val held=SmbOwnedCustody(1){raw};val opening=SmbClientOpening()
            val actual=SmbConnection.owned(profile,{},held,opening){}
            try{repeat(2){try{withTimeout(3000){opening.retire()};fail("Unknown cannot retire")}catch(_:IOException){}}
                assertSame(actual,held.connections().single());assertEquals(1,raw.closes.get())
            }finally{raw.teardown()}
        }
    }
    @Test fun typedCapacityRefusalAllocatesNothingAndUntouchedOpeningCanSettle()=runBlocking {
        val allocations=AtomicInteger();val raw=Probe();val held=SmbOwnedCustody(1){allocations.incrementAndGet();raw}
        val first=SmbClientOpening();SmbConnection.owned(profile,{},held,first){}
        val rejected=SmbClientOpening()
        try {
            try{SmbConnection.owned(profile,{},held,rejected){fail("No constructor")};fail("Capacity") }catch(_:IOException){}
            rejected.retire();assertEquals(1,allocations.get());assertEquals(0,raw.closes.get())
            first.retire();assertEquals(1,raw.closes.get())
        }finally{raw.teardown()}
    }
    @Test fun callbackFailureKeepsActualPartialClientAndOriginalFailure()=runBlocking {
        val raw=Probe();val held=SmbOwnedCustody(1){raw};val opening=SmbClientOpening();val original=IOException("Trusted capture failure")
        var captured:SmbConnection?=null
        try {
            try{SmbConnection.owned(profile,{},held,opening){captured=it;throw original};fail("Primary") }catch(e:IOException){assertSame(original,e)}
            assertSame(captured,held.connections().single())
            repeat(2){try{withTimeout(3000){opening.retire()};fail("Partial client held")}catch(_:IOException){}}
            assertSame(captured,held.connections().single());assertEquals(1,raw.closes.get())
        }finally{raw.teardown()}
    }
    @Test fun stoppedActualOpeningCannotAllocateSocketAndDoesNotLeakPureReservation()=runBlocking {
        val allocations=AtomicInteger();val held=SmbOwnedCustody(1){allocations.incrementAndGet();error("No socket allocation")}
        val opening=SmbClientOpening();opening.requestClose()
        try{SmbConnection.owned(profile,{},held,opening){fail("No constructor")};fail("Stopped") }catch(_:IOException){}
        withTimeout(3000){opening.retire()};assertEquals(0,allocations.get());assertEquals(0,held.size())
    }
    @Test fun strictInterpretationStillDoesNotAllocateLegacyObservedClients()=runBlocking {
        val backend=SmbStorageBackend.configuredCanonical(listOf(profile));val loc=Location.Remote(profile.endpoint,AbsolutePath("/input"))
        val source=ObservedPathSource(loc,PathObservation("input",ObjectEvidence(null,null),EntryMetadata()),ObservedPathInterpretation.REPORTED_REGULAR_FILE)
        try{
            assertTrue(ObservedPathVerb.READ_OWNED in backend.observedPathCapabilities())
            assertEquals(FailureCode.UNSUPPORTED,(backend.openReadObserved(source,0) as Outcome.Failed).failure.code)
            assertEquals(FailureCode.UNSUPPORTED,(backend.openReadOwnedObserved(ObservedReadRequest(source,java.time.Instant.EPOCH,10)){fail("No legacy holder")} as Outcome.Failed).failure.code)
            assertTrue((backend.inspectOwnedIo(10) as Outcome.Success).value.entries.isEmpty());assertEquals(0,backend.activeConnectionCount)
        }finally{backend.close()}
    }
    @Test fun observedOpeningAbortBeforeAcquireCreatesNoCanonicalSocket()=runBlocking {
        val allocations=AtomicInteger();val transport=SmbOwnedCustody(64){allocations.incrementAndGet();error("No socket allocation")}
        val backend=SmbStorageBackend.canonicalForTests(listOf(profile),SmbStorageBackend.CanonicalTestHooks(transport))
        val loc=Location.Remote(profile.endpoint,AbsolutePath("/input"))
        val source=ObservedPathSource(loc,PathObservation("input",ObjectEvidence(null,null),EntryMetadata()),ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
        var actual:OwnedObservedRead?=null
        try{
            val result=backend.openReadOwnedObserved(ObservedReadRequest(source,java.time.Instant.EPOCH,16)){kept->
                actual=kept;assertEquals(ObservedReadState.OPENING,kept.snapshot().state)
                assertEquals(kept.id,(backend.inspectOwnedIo(10) as Outcome.Success).value.entries.single().read!!.id);kept.abort()
            }
            assertTrue(result is Outcome.Failed);assertEquals(ObservedReadState.CLOSED,actual!!.snapshot().state)
            assertEquals(0,allocations.get());assertTrue((backend.inspectOwnedIo(10) as Outcome.Success).value.entries.isEmpty())
        }finally{backend.close()}
    }
    @Test fun cancelledActualWriterPreflightKeepsSameConstructorAndJoinsWithoutEffect()=runBlocking {
        val raw=Probe();val transport=SmbOwnedCustody(64){raw};val captured=java.util.concurrent.CopyOnWriteArrayList<SmbConnection>()
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val hooks=SmbStorageBackend.CanonicalTestHooks(transport,{c,_->captured+=c;assertSame(c,transport.connections().single())},{withContext(NonCancellable){entered.complete(Unit);release.await()}})
        val backend=SmbStorageBackend.canonicalForTests(listOf(profile),hooks)
        val loc=Location.Remote(profile.endpoint,AbsolutePath("/chosen"))
        val parent=ObservedPathDirectory(loc,PathObservation("chosen",ObjectEvidence(null,null),EntryMetadata(type=Metadata.Reported(EntryType.DIRECTORY))))
        val request=ObservedPathCreateRequest(parent,"new","original-operation",ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE,32,64)
        val original=CancellationException("Original SMB preflight cancellation");var caught:Throwable?=null;var outputs=0
        try{
            val caller=launch{try{backend.openCreateObserved(request){outputs++};fail("Cancelled preflight")}catch(e:CancellationException){caught=e;throw e}}
            withTimeout(3000){entered.await()};assertSame(captured.single(),transport.connections().single())
            assertEquals(2,(backend.inspectOwnedIo(10) as Outcome.Success).value.entries.size)
            caller.cancel(original);release.complete(Unit);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.any{it===original});assertEquals(0,outputs);assertEquals(1,raw.closes.get())
            assertTrue((backend.inspectOwnedIo(10) as Outcome.Success).value.entries.isEmpty())
            val fact=(backend.inspectCanonicalIo(10) as Outcome.Success).value.effects.single();assertEquals("original-operation",fact.request.operationId);assertNull(fact.returnedAddress)
            assertEquals(FailureCode.CONFLICT,(backend.closeCanonicalAndJoin() as Outcome.Failed).failure.code)
        }finally{release.complete(Unit);backend.close();raw.teardown()}
    }

    @Test fun backendGlobalJoinRefusesInsideActualConstructorProducerAndSettlesOutside()=runBlocking {
        val raw=Probe();val transport=SmbOwnedCustody(64){raw};lateinit var backend:SmbStorageBackend
        var refused:Failure?=null
        val hooks=SmbStorageBackend.CanonicalTestHooks(transport,beforeConnect={withContext(NonCancellable+Dispatchers.IO){
            refused=(backend.closeCanonicalAndJoin() as Outcome.Failed).failure
        }})
        backend=SmbStorageBackend.canonicalForTests(listOf(profile),hooks)
        try{
            val loc=Location.Remote(profile.endpoint,AbsolutePath("/chosen"))
            assertTrue(backend.inspect(loc) is Outcome.Failed);assertEquals(FailureCode.AMBIGUOUS_OUTCOME,refused!!.code)
            assertTrue(backend.closeCanonicalAndJoin() is Outcome.Success)
            assertTrue(backend.closeCanonicalAndJoin() is Outcome.Success);assertEquals(1,raw.closes.get())
            assertEquals(0,transport.size());assertTrue((backend.inspectOwnedIo(100) as Outcome.Success).value.entries.isEmpty())
        }finally{backend.close();raw.teardown()}
    }
    @Test fun backendReadPublicationFailureCannotTurnRepeatedGlobalJoinIntoSuccess()=runBlocking {
        var publications=0;val transport=SmbOwnedCustody(64){error("No socket allocation")}
        val backend=SmbStorageBackend.canonicalForTests(listOf(profile),SmbStorageBackend.CanonicalTestHooks(transport,
            readPublication=CanonicalReadIndex.Hooks(after={publications++;throw IOException("Controlled after-removal failure")})))
        val loc=Location.Remote(profile.endpoint,AbsolutePath("/input"))
        val source=ObservedPathSource(loc,PathObservation("input",ObjectEvidence(null,null),EntryMetadata()),ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
        var actual:OwnedObservedRead?=null
        try{
            assertTrue(backend.openReadOwnedObserved(ObservedReadRequest(source,java.time.Instant.EPOCH,16)){actual=it;it.abort()} is Outcome.Failed)
            repeat(2){assertTrue(backend.closeCanonicalAndJoin() is Outcome.Failed)}
            val fact=(backend.inspectOwnedIo(100) as Outcome.Success).value.entries.single()
            assertEquals(actual!!.id,fact.read!!.id);assertEquals(ObservedReadState.CLOSE_FAILED,fact.phase);assertEquals(1,publications)
            assertEquals(0,transport.size())
        }finally{backend.close()}
    }

    @Test fun backendGlobalJoinRetainsBothActualNativeCloseFaultsAndNeverRetries()=runBlocking {
        for(fault in 1..2){
            val raw=Probe(fault);val transport=SmbOwnedCustody(64){raw}
            val captured=java.util.concurrent.CopyOnWriteArrayList<SmbConnection>()
            val backend=SmbStorageBackend.canonicalForTests(listOf(profile),SmbStorageBackend.CanonicalTestHooks(transport,
                captured={c,_->captured+=c},beforeConnect={throw IOException("Controlled stop before network")}))
            try{
                assertTrue(backend.inspect(Location.Remote(profile.endpoint,AbsolutePath("/chosen"))) is Outcome.Failed)
                repeat(2){assertTrue(backend.closeCanonicalAndJoin() is Outcome.Failed)}
                assertSame(captured.single(),transport.connections().single());assertEquals(1,raw.closes.get())
                assertEquals(ObservedReadState.CLOSE_FAILED,(backend.inspectOwnedIo(100) as Outcome.Success).value.entries.single().phase)
            }finally{backend.close();raw.teardown()}
        }
    }

}
