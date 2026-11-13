package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/** Actual native binding + canonical channel/task/registry integration. Controlled
 * publication callbacks here are NOT genuine durable engine envelope saves. */
class CanonicalJobEffectIntegrationTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private inner class Fixture{
        val root=Files.createTempDirectory("canonical-job-effect-")
        val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
        val fileLock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
        val store=Any();val owner=Any();val session=JobEffectSession.open(member,member.bindStore(fileLock,store),store,owner){}
        val backend=object:StorageBackend by LocalStorageBackend(){override val id="canonical-effect-test"}
        val membership=session.registerBackend(backend);val registry=OwnedIoRegistry(backend.id)
        val manager=CanonicalIoOwners(backend.id,registry)
        val location=Location.Remote(RemoteEndpoint(EndpointId("canonical-effects"),RemoteProtocol.SFTP,"example.invalid",22),AbsolutePath("/chosen"))
        val request=CanonicalIoRequest(CanonicalIoKind.CREATE,location,rawName="雪 data",creationKind=CreationKind.EMPTY_FILE,operationId="operation")
        init{manager.bindJobEffects(backend,membership).ok();session.start(owner)}
        suspend fun unit(action:suspend()->Unit):Pair<JobEffectUse,Job>{
            lateinit var use:JobEffectUse;lateinit var scope:Job
            coroutineScope{scope=currentCoroutineContext()[Job]!!;use=session.begin(owner,Any(),JobId("job"),ItemId("item"),scope);withContext(use){action()}}
            return use to scope
        }
        suspend fun close(){fileLock.close();gate.closeAndJoin().ok();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    @Test fun exactScopeActualClosedSlotAndPublicationPrecedeMetadataAcknowledgement()=runBlocking {
        val f=Fixture();val data=Files.createTempFile("canonical-effect-bytes-", ".private")
        var channel:FileChannel?=null;var closes=0
        try{
            val address=f.location.copy(path=AbsolutePath("/chosen/雪 data"))
            val (use,scope)=f.unit{
                val original=f.manager.captureJobUse(f.backend);assertNotNull(original)
                val owner=f.manager.reserve(f.request,original).ok()
                owner.call{
                    assertNull(currentCoroutineContext()[JobEffectUse]) // Positive context was NOT inherited.
                    val actual=acquire({FileChannel.open(data,StandardOpenOption.WRITE)},{closes++;it.close()})
                    channel=actual;actual.write(ByteBuffer.wrap(byteArrayOf(3,5,8)));actual.force(true);returnedAddress(address)
                }
                f.manager.retire(owner).ok();assertFalse(channel!!.isOpen);assertEquals(1,closes)
            }
            assertTrue(scope.isCompleted);assertEquals(1,f.manager.inspectCanonicalIo().ok().effects.size)
            val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            val publishing=async{f.session.publish(f.owner,use,scope){records->
                assertEquals(1,records.size);val actual=records.single()
                assertEquals("job",actual.job.value);assertEquals("item",actual.item.value)
                assertEquals(address,actual.returnedAddress);assertTrue(actual.localRetirementConfirmed);assertTrue(actual.executionScopeJoined)
                assertEquals("CREATE",actual.request.kind);assertEquals(f.request.location,actual.request.location)
                assertEquals(f.request.rawName,actual.request.rawName);assertEquals(f.request.operationId,actual.request.operationId)
                entered.complete(Unit);release.await() // Parent engine alone supplies its actual full-image save.
            }}
            entered.await();assertEquals(1,f.manager.inspectCanonicalIo().ok().effects.size)
            release.complete(Unit);publishing.await().ok();assertTrue(f.manager.inspectCanonicalIo().ok().effects.isEmpty())
            assertTrue(f.registry.inspectOwnedIo().ok().entries.isEmpty());assertArrayEquals(byteArrayOf(3,5,8),Files.readAllBytes(data))
            f.session.close(f.owner).ok()
        }finally{channel?.close();Files.delete(data);f.close()}
    }
    @Test fun boundMutationWithoutOriginalScopeRefusesBeforeAnyRegistryOrProducerAllocation()=runBlocking {
        val f=Fixture()
        try{
            assertNull(f.manager.captureJobUse(f.backend))
            val result=f.manager.reserve(f.request)
            assertEquals(FailureCode.UNSUPPORTED,(result as Outcome.Failed).failure.code)
            assertTrue(f.registry.inspectOwnedIo().ok().entries.isEmpty());assertTrue(f.manager.inspectCanonicalIo().ok().effects.isEmpty())
            f.session.close(f.owner).ok()
        }finally{f.close()}
    }
    @Test fun actualFailedCloseKeepsKnownForeignAddressAndNeverAcknowledgesEffectMetadata()=runBlocking {
        val f=Fixture();val data=Files.createTempFile("canonical-effect-close-fault-", ".private")
        val foreign=f.location.copy(endpoint=f.location.endpoint.copy(id=EndpointId("foreign-report")),path=AbsolutePath("/known-result"))
        var channel:FileChannel?=null;var closes=0
        try{
            val (use,scope)=f.unit{
                val owner=f.manager.reserve(f.request,f.manager.captureJobUse(f.backend)).ok()
                try{owner.call{
                    channel=acquire({FileChannel.open(data,StandardOpenOption.WRITE)},{closes++;it.close();error("Actual after-close failure")})
                    channel!!.write(ByteBuffer.wrap(byteArrayOf(19)));channel!!.force(true);returnedAddress(foreign)
                };fail("Foreign report refused after retention")}catch(_:IllegalArgumentException){}
                assertTrue(f.manager.retire(owner) is Outcome.Failed)
            }
            assertFalse(channel!!.isOpen);assertEquals(1,closes)
            val result=f.session.publish(f.owner,use,scope){records->
                assertEquals(foreign,records.single().returnedAddress);assertFalse(records.single().localRetirementConfirmed)
            }
            assertTrue(result is Outcome.Failed);assertEquals(foreign,f.manager.inspectCanonicalIo().ok().effects.single().returnedAddress)
            assertEquals(ObservedReadState.CLOSE_FAILED,f.manager.inspectCanonicalIo().ok().entries.single().phase)
            assertTrue(f.session.close(f.owner) is Outcome.Failed);assertArrayEquals(byteArrayOf(19),Files.readAllBytes(data))
        }finally{channel?.close();Files.delete(data);f.close()}
    }
    @Test fun copiedJobContextCannotCreateAnActualCanonicalUseOrAllocateASlot()=runBlocking {
        val f=Fixture()
        try{
            val (use,scope)=f.unit{
                val copied=currentCoroutineContext()[JobEffectUse]!!
                val independent=CoroutineScope(SupervisorJob()+Dispatchers.IO)
                try{independent.async(copied){
                    try{f.manager.captureJobUse(f.backend);fail("Copied positive context refused")}
                    catch(error:CanonicalIoException){assertEquals(FailureCode.CHANGED,error.failure.code)}
                }.await()}finally{independent.cancel()}
            }
            assertTrue(f.registry.inspectOwnedIo().ok().entries.isEmpty());f.session.publish(f.owner,use,scope){}.ok();f.session.close(f.owner).ok()
        }finally{f.close()}
    }
    @Test fun alreadyPublishedOriginalUseCannotStartAnEffectOrConsumeUntouchedCapacity()=runBlocking {
        val f=Fixture();var captured:CanonicalJobUse?=null
        try{
            val (use,scope)=f.unit{captured=f.manager.captureJobUse(f.backend)}
            f.session.publish(f.owner,use,scope){assertTrue(it.isEmpty())}.ok()
            // The exact use was genuinely captured while live, then its original
            // execution unit finished and published. Holding that private reference
            // cannot mint another unit or leave an untouched reservation occupied.
            repeat(128){
                val answer=f.manager.reserve(f.request,captured)
                assertEquals(FailureCode.CHANGED,(answer as Outcome.Failed).failure.code)
                assertTrue(f.registry.inspectOwnedIo().ok().entries.isEmpty())
                val custody=f.manager.inspectCanonicalIo().ok()
                assertTrue(custody.entries.isEmpty());assertTrue(custody.effects.isEmpty())
            }
            f.session.close(f.owner).ok()
        }finally{f.close()}
    }
}
