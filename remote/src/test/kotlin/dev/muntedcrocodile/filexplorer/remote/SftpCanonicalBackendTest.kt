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
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Real B1 constructors, actual native unconnected sockets and task settlement.
 * Scripted metadata is NOT SSH authentication/protocol/listing/content acceptance. */
class SftpCanonicalBackendTest {
    private class Probe(private val fault:Int):OwnedSshSocket(){
        var closes=0
        override fun connect(endpoint:SocketAddress,timeout:Int){error("Network forbidden")}
        override fun connect(endpoint:SocketAddress)=connect(endpoint,0)
        override fun closeNativeSocket(){closes++;if(fault==1)throw IOException("Before close");super.closeNativeSocket();if(fault==2)throw IOException("After close")}
        fun teardown()=super.closeNativeSocket()
    }
    private class Kit(val fault:Int=0){
        val sockets=CopyOnWriteArrayList<Probe>()
        val actuals=CopyOnWriteArrayList<SftpConnection>()
        val credentials=AtomicInteger()
        val held=SftpOwnedCustody(64,{Probe(fault).also{sockets+=it}},{_,_->})
        val profile:SftpProfile
        init{
            val wire=ByteArrayOutputStream().also{bytes->DataOutputStream(bytes).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}}.toByteArray()
            profile=SftpProfile(RemoteEndpoint(EndpointId("canonical-script"),RemoteProtocol.SFTP,"example.invalid",22),"test",
                listOf(SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(wire))),
                SftpCredentials{credentials.incrementAndGet();error("No credentials")},1000)
        }
        val location get()=Location.Remote(profile.endpoint,AbsolutePath("/chosen"))
        fun backend(before:suspend(SftpConnection)->Unit={},kind:FileMode.Type=FileMode.Type.DIRECTORY,publication:CanonicalReadIndex.Hooks=CanonicalReadIndex.Hooks())=
            SftpStorageBackend.canonicalForTests(listOf(profile),SftpStorageBackend.ScalarTestHooks(held,{c,opening->
                assertTrue(opening.snapshot().clientCaptured);assertFalse(opening.snapshot().constructorReturned);actuals+=c
            },before,{FileAttributes.Builder().withType(kind).withPermissions(0x1c0).withSize(12).withAtimeMtime(7,9).build()},publication))
        fun teardown(){sockets.forEach{it.teardown()}}
    }
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    @Test fun actualCanonicalMetadataAndCapabilitiesUseEarlyOwnerAndTypedRetirement()=runBlocking{val k=Kit();val b=k.backend();try{
        val entry=b.inspect(k.location).ok();assertEquals(k.location,entry.location);assertNull(entry.evidence.objectToken);assertNull(entry.evidence.revisionToken)
        val caps=b.capabilities(k.location).ok();assertEquals(CapabilitySupport.Supported,caps.values[Capability.LIST])
        assertTrue(caps.values[Capability.WRITE] is CapabilitySupport.Unavailable)
        assertEquals(2,k.actuals.size);assertEquals(0,k.credentials.get());assertTrue(k.sockets.all{it.closes==1})
        assertTrue(b.inspectOwnedIo(100).ok().entries.isEmpty());assertEquals(0,k.held.reservedCount())
    }finally{b.close();k.teardown()}}
    @Test fun cancelledOpeningRetainsActualProducerUntilLateReturnSettles()=runBlocking{val k=Kit();val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val b=k.backend({withContext(NonCancellable){entered.complete(Unit);release.await()}})
        val original=CancellationException("Original canonical metadata caller");var caught:Throwable?=null
        try{
            val caller=launch{try{b.inspect(k.location);fail("Cancelled delivery")}catch(e:CancellationException){caught=e;throw e}}
            withTimeout(3000){entered.await()};assertSame(k.actuals.single(),k.held.connections().single())
            caller.cancel(original);assertFalse(caller.isCompleted);assertEquals(1,b.inspectOwnedIo(10).ok().entries.size)
            release.complete(Unit);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.any{it===original});assertEquals(1,k.sockets.single().closes)
            assertTrue(b.inspectOwnedIo(10).ok().entries.isEmpty());assertEquals(0,k.credentials.get())
        }finally{release.complete(Unit);b.close();k.teardown()}
    }
    @Test fun bothNativeCloseFaultsHoldSameActualConnectionAndOwner()=runBlocking{
        for(fault in 1..2){val k=Kit(fault);val b=k.backend();try{
            val answer=b.inspect(k.location);assertTrue(answer is Outcome.Failed)
            assertSame(k.actuals.single(),k.held.connections().single());assertEquals(1,k.sockets.single().closes)
            assertEquals(ObservedReadState.CLOSE_FAILED,b.inspectOwnedIo(10).ok().entries.single().phase)
            repeat(2){assertTrue(b.closeCanonicalAndJoin() is Outcome.Failed)}
            b.close();assertEquals(1,k.sockets.single().closes);assertEquals(1,b.inspectOwnedIo(10).ok().entries.size)
        }finally{k.teardown()}}
    }
    @Test fun strongReadDoesNotOmitExpectedFactsToForceCanonicalRead()=runBlocking{val k=Kit();val b=k.backend(kind=FileMode.Type.REGULAR);try{
        val source=ObjectEvidence("original-object","original-revision",Metadata.Reported(12L),Metadata.Reported(java.time.Instant.ofEpochSecond(9)))
        val answer=b.openRead(k.location,source,0) as Outcome.Failed
        assertEquals(FailureCode.UNSUPPORTED,answer.failure.code);assertEquals(1,k.actuals.size);assertEquals(1,k.sockets.single().closes)
        assertTrue(b.inspectOwnedIo(10).ok().entries.isEmpty());assertEquals(0,k.credentials.get())
    }finally{b.close();k.teardown()}}
    @Test fun genericNullEvidenceRefusesBeforeActualAllocatorCredentialsOrMetadata()=runBlocking {
        val k=Kit();val b=k.backend(kind=FileMode.Type.REGULAR)
        try{
            assertEquals(FailureCode.UNSUPPORTED,(b.openRead(k.location,null,0) as Outcome.Failed).failure.code)
            assertTrue(k.actuals.isEmpty());assertTrue(k.sockets.isEmpty());assertEquals(0,k.credentials.get())
            assertTrue(b.inspectOwnedIo(100).ok().entries.isEmpty())
            assertTrue(b.inspectCanonicalIo(100).ok().entries.isEmpty())
            assertTrue(b.inspectCanonicalIo(100).ok().effects.isEmpty())
            b.closeCanonicalAndJoin().ok()
        }finally{b.close();k.teardown()}
    }
    @Test fun strictInterpretationAndForeignStagesRefuseWithoutLegacyAllocation()=runBlocking{val k=Kit();val b=k.backend();try{
        val obs=ObservedPathSource(k.location,PathObservation("chosen",ObjectEvidence(null,null),EntryMetadata()),ObservedPathInterpretation.REPORTED_REGULAR_FILE)
        assertTrue(ObservedPathVerb.READ_OWNED in b.observedPathCapabilities());assertEquals(setOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION),b.observedPathInterpretations())
        assertEquals(FailureCode.UNSUPPORTED,(b.openReadObserved(obs,0) as Outcome.Failed).failure.code)
        assertEquals(FailureCode.UNSUPPORTED,(b.openReadOwnedObserved(ObservedReadRequest(obs,java.time.Instant.EPOCH,16)){fail("No legacy holder")} as Outcome.Failed).failure.code)
        assertEquals(FailureCode.UNSUPPORTED,(b.openCanonicalAnchor(k.location) as Outcome.Failed).failure.code)
        assertEquals(FailureCode.UNSUPPORTED,(b.openWrite(StagedObject(b.id,"foreign",k.location,ObjectEvidence(null,null)),null) as Outcome.Failed).failure.code)
        assertEquals(0,k.actuals.size);assertTrue(k.sockets.isEmpty());assertEquals(0,k.credentials.get())
    }finally{b.close();k.teardown()}}
    @Test fun actualObservedReadOpeningRetainedBeforeAnyCanonicalConstructor()=runBlocking{val k=Kit();val b=k.backend();try{
        val source=ObservedPathSource(k.location,PathObservation("chosen",ObjectEvidence(null,null),EntryMetadata()),ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
        var actual:OwnedObservedRead?=null
        val result=b.openReadOwnedObserved(ObservedReadRequest(source,java.time.Instant.EPOCH,16)){kept->
            actual=kept;assertEquals(ObservedReadState.OPENING,kept.snapshot().state)
            assertEquals(kept.id,b.inspectOwnedIo(10).ok().entries.single().read!!.id)
            kept.abort()
        }
        assertTrue(result is Outcome.Failed);assertEquals(ObservedReadState.CLOSED,actual!!.snapshot().state)
        assertEquals(0,k.actuals.size);assertTrue(k.sockets.isEmpty());assertTrue(b.inspectOwnedIo(10).ok().entries.isEmpty())
    }finally{b.close();k.teardown()}}
    @Test fun cancelledWriterPreflightRetainsSameCanonicalOpeningBeforeAnyEffect()=runBlocking{val k=Kit()
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val b=k.backend({withContext(NonCancellable){entered.complete(Unit);release.await()}})
        val parent=ObservedPathDirectory(k.location,PathObservation("chosen",ObjectEvidence(null,null),EntryMetadata(type=Metadata.Reported(EntryType.DIRECTORY))))
        val request=ObservedPathCreateRequest(parent,"new","original-operation",ObservedPathInterpretation.SFTP_PATH_RESOLUTION,32,64)
        var caught:Throwable?=null;var retainedOutputs=0;val original=CancellationException("Original writer preflight caller")
        try{
            val caller=launch{try{b.openCreateObserved(request){retainedOutputs++};fail("Cancelled preflight")}catch(e:CancellationException){caught=e;throw e}}
            withTimeout(3000){entered.await()};assertSame(k.actuals.single(),k.held.connections().single())
            assertEquals(2,b.inspectOwnedIo(10).ok().entries.size) // same shared registry, conservative two actual owners
            caller.cancel(original);release.complete(Unit);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.any{it===original});assertEquals(0,retainedOutputs)
            assertTrue(b.inspectOwnedIo(10).ok().entries.isEmpty());assertEquals(1,k.sockets.single().closes)
            val fact=b.inspectCanonicalIo(10).ok().effects.single();assertEquals("original-operation",fact.request.operationId);assertNull(fact.returnedAddress)
            assertEquals(FailureCode.CONFLICT,(b.closeCanonicalAndJoin() as Outcome.Failed).failure.code)
            assertEquals(0,k.credentials.get())
        }finally{release.complete(Unit);b.close();k.teardown()}
    }
    @Test fun globalCloseFromActualProducerRefusesBeforeJoinThenExternalCloseSettles()=runBlocking {
        val k=Kit();lateinit var b:SftpStorageBackend;var refused:Failure?=null
        b=k.backend(before={withContext(NonCancellable+Dispatchers.IO){
            refused=(b.closeCanonicalAndJoin() as Outcome.Failed).failure
            assertEquals(FailureCode.AMBIGUOUS_OUTCOME,refused!!.code)
        }})
        try{
            assertTrue(b.inspect(k.location) is Outcome.Failed);assertNotNull(refused)
            b.closeCanonicalAndJoin().ok();b.closeCanonicalAndJoin().ok()
            assertEquals(1,k.sockets.single().closes);assertEquals(0,k.held.reservedCount())
            assertTrue(b.inspectOwnedIo(100).ok().entries.isEmpty());assertEquals(0,k.credentials.get())
        }finally{b.close();k.teardown()}
    }
    @Test fun globalCloseRetainsBeforeAndAfterReadPublicationFailuresWithSameActualId()=runBlocking {
        for(after in listOf(false,true)){
            val k=Kit();var publications=0
            val fail:(dev.muntedcrocodile.filexplorer.storage.OwnedObservedReadOwner)->Unit={publications++;throw IOException("Controlled custody publication fault")}
            val hooks=if(after)CanonicalReadIndex.Hooks(after=fail)else CanonicalReadIndex.Hooks(before=fail)
            val b=k.backend(publication=hooks)
            val source=ObservedPathSource(k.location,PathObservation("chosen",ObjectEvidence(null,null),EntryMetadata()),ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
            var actual:OwnedObservedRead?=null
            try{
                assertTrue(b.openReadOwnedObserved(ObservedReadRequest(source,java.time.Instant.EPOCH,16)){actual=it;it.abort()} is Outcome.Failed)
                val fact=b.inspectOwnedIo(100).ok().entries.single()
                assertEquals(actual!!.id,fact.read!!.id);assertEquals(ObservedReadState.CLOSE_FAILED,fact.phase)
                repeat(2){assertTrue(b.closeCanonicalAndJoin() is Outcome.Failed)}
                assertEquals(1,publications);assertEquals(actual!!.id,b.inspectOwnedIo(100).ok().entries.single().read!!.id)
                assertTrue(actual!!.closeAndJoin() is Outcome.Failed);assertTrue(k.sockets.isEmpty())
                assertEquals(FailureCode.DISCONNECTED,(b.openReadOwnedObserved(ObservedReadRequest(source,java.time.Instant.EPOCH,16)){fail("Stopped admission")} as Outcome.Failed).failure.code)
            }finally{b.close();k.teardown()}
        }
    }
    @Test fun healthyActualReadPublicationReclaimsBackendIndexWithoutSnapshotPruning()=runBlocking {
        val k=Kit();var publications=0;val b=k.backend(publication=CanonicalReadIndex.Hooks(after={publications++}))
        val source=ObservedPathSource(k.location,PathObservation("chosen",ObjectEvidence(null,null),EntryMetadata()),ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
        try{
            repeat(80){assertTrue(b.openReadOwnedObserved(ObservedReadRequest(source,java.time.Instant.EPOCH,16)){it.abort()} is Outcome.Failed)}
            assertEquals(80,publications);assertTrue(k.sockets.isEmpty());assertTrue(b.inspectOwnedIo(100).ok().entries.isEmpty())
            b.closeCanonicalAndJoin().ok()
        }finally{b.close();k.teardown()}
    }

}
