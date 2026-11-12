package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

/** Pure contract probes only. These do NOT prove a real FD/protocol owned implementation. */
class OwnedObservedReadDispatchTest {
    private fun request(cap:Long=4,offset:Long=0)=ObservedReadRequest(ObservedPathSource(Location.Local(AbsolutePath("/chosen")),PathObservation("chosen",ObjectEvidence(null,null),EntryMetadata(type=Metadata.Reported(EntryType.REGULAR_FILE)))),Instant.EPOCH,cap,offset)
    private class Probe(val owned:Boolean=true,val interpretations:Set<ObservedPathInterpretation> = setOf(ObservedPathInterpretation.REPORTED_REGULAR_FILE),val callback:Boolean=false):StorageBackend by LocalStorageBackend() {
        override val id="owned-contract-probe"
        var inspections=0;var legacy=0;var opens=0;var retained=false
        val captured=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        override fun accepts(location:Location)=true
        override fun observedPathCapabilities()=if(owned)setOf(ObservedPathVerb.READ_OWNED)else setOf(ObservedPathVerb.READ)
        override fun observedPathInterpretations()=interpretations
        override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{inspections++;error("Unowned preliminary inspect")}
        override suspend fun openReadObserved(source:ObservedPathSource,offset:Long):Outcome<ContentReader>{legacy++;error("Legacy forwarding")}
        override suspend fun openReadOwnedObserved(request:ObservedReadRequest,retain:(OwnedObservedRead)->Unit):Outcome<Unit>{
            opens++
            if(!callback)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Probe refuses"))
            val lease=object:OwnedObservedRead {
                override val id=ObservedReadId("00000000-0000-0000-0000-000000000001")
                override fun snapshot()=ObservedReadSnapshot(id,request,ObservedReadState.OPENING)
                override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int=error("No fake bytes")
                override suspend fun finish():Outcome<ObservedReadReceipt> = error("No fake receipt")
                override fun abort(){}
                override suspend fun closeAndJoin():Outcome<Unit> = error("No fake close guarantee")
            }
            retain(lease);retained=true;captured.complete(Unit);release.await();return Outcome.Success(Unit)
        }
    }
    @Test fun zeroOffsetContextAndPortGatesNeverInvokeAcquisitionOrLegacyInspection()=runBlocking {
        val probe=Probe();val files=BackendFileWorkspace(BackendRegistry(listOf(probe)))
        val cases=listOf(request(0),request(offset=1),request().let{it.copy(source=it.source.copy(interpretation=ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION))})
        for(input in cases){assertEquals(FailureCode.UNSUPPORTED,(files.openReadObserved(input){error("Unexpected owner")} as Outcome.Failed).failure.code)}
        assertEquals(0,probe.opens);assertEquals(0,probe.legacy);assertEquals(0,probe.inspections)
        val legacy=Probe(owned=false);assertTrue(BackendFileWorkspace(BackendRegistry(listOf(legacy))).openReadObserved(request()){error("Unexpected owner")} is Outcome.Failed);assertEquals(0,legacy.opens)
    }
    @Test fun advertisedOwnedPortCanStillRefuseWithoutAnyLegacyFallback()=runBlocking {
        val probe=Probe();val result=BackendFileWorkspace(BackendRegistry(listOf(probe))).openReadObserved(request()){error("No acquisition")}
        assertEquals(FailureCode.UNSUPPORTED,(result as Outcome.Failed).failure.code);assertEquals(1,probe.opens);assertEquals(0,probe.legacy);assertEquals(0,probe.inspections)
    }
    @Test fun defaultBackendOwnedPortDoesNotForwardAnAdvertisedLegacyReader()=runBlocking {
        var legacy=0
        val backend=object:StorageBackend by LocalStorageBackend(){override val id="legacy-only";override fun accepts(location:Location)=true
            override fun observedPathCapabilities()=setOf(ObservedPathVerb.READ,ObservedPathVerb.READ_OWNED)
            // Exercise the interface default explicitly: Local now implements genuine owned
            // reads, so Kotlin's generated delegation would test that concrete path instead.
            override suspend fun openReadOwnedObserved(request:ObservedReadRequest,retain:(OwnedObservedRead)->Unit):Outcome<Unit> =
                super<StorageBackend>.openReadOwnedObserved(request,retain)
            override suspend fun openReadObserved(source:ObservedPathSource,offset:Long):Outcome<ContentReader>{legacy++;error("Unsafe default forward")}}
        assertTrue(BackendFileWorkspace(BackendRegistry(listOf(backend))).openReadObserved(request()){error("Default owner")} is Outcome.Failed);assertEquals(0,legacy)
    }
    @Test fun acceptedOpeningOwnerRemainsCapturedWhenCallerCancelsBeforeReply()=runBlocking {
        val probe=Probe(callback=true);val files=BackendFileWorkspace(BackendRegistry(listOf(probe)))
        var owned:OwnedObservedRead?=null;val operation=launch{files.openReadObserved(request()){owned=it}}
        probe.captured.await();operation.cancelAndJoin()
        assertTrue(probe.retained);assertNotNull(owned);assertEquals(ObservedReadState.OPENING,owned!!.snapshot().state)
        assertEquals(0,probe.legacy);assertEquals(0,probe.inspections)
        // Probe owns no FD or socket. Concrete cancellation/join/close evidence belongs to backend implementations.
    }
    @Test fun successWithoutAnActualAcceptedOpeningHolderIsNotSuccess()=runBlocking {
        val backend=object:StorageBackend by LocalStorageBackend(){override val id="broken-ownership-probe";override fun accepts(location:Location)=true
            override fun observedPathCapabilities()=setOf(ObservedPathVerb.READ_OWNED)
            override suspend fun openReadOwnedObserved(request:ObservedReadRequest,retain:(OwnedObservedRead)->Unit):Outcome<Unit> = Outcome.Success(Unit)}
        var callback=false;val result=BackendFileWorkspace(BackendRegistry(listOf(backend))).openReadObserved(request()){callback=true}
        assertEquals(FailureCode.IO,(result as Outcome.Failed).failure.code);assertFalse(callback)
    }

    @Test fun acceptedButUnopenedHolderCannotFabricateReadyReaderSuccess()=runBlocking {
        val probe=Probe(callback=true);val files=BackendFileWorkspace(BackendRegistry(listOf(probe)));var captured:OwnedObservedRead?=null
        val opening=async{files.openReadObserved(request()){captured=it}}
        probe.captured.await();probe.release.complete(Unit)
        assertEquals(FailureCode.IO,(opening.await() as Outcome.Failed).failure.code)
        assertNotNull(captured);assertEquals(ObservedReadState.OPENING,captured!!.snapshot().state)
    }

}
