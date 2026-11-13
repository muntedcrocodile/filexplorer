package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/** Actual native member/owner binding, host channel/tasks and controlled publication.
 * The publication lambda here is NOT a genuine job-journal durability proof. */
class JobEffectCustodyTest{
 private inner class Fixture(start:Boolean=true){
  val root=Files.createTempDirectory("job-effect-binding-")
  val gate=PrivateIoGate.open{}
  val member=gate.enrollRoot(root){}
  val lock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
  val store=Any();val binding=member.bindStore(lock,store);val issuer=Any()
  lateinit var retained:JobEffectSession
  val session=JobEffectSession.open(member,binding,store,issuer){retained=it}
  val backend=object:StorageBackend by LocalStorageBackend(){override val id="effect-test"
   override fun accepts(location:Location)=true
   override suspend fun inspect(location:Location):Outcome<DirectoryEntry> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"No protocol"))
   override suspend fun capabilities(location:Location):Outcome<LocationCapabilities> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"No protocol"))
   override suspend fun parent(location:Location):Outcome<ParentNavigation> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"No protocol"))
   override suspend fun list(location:Location,emit:suspend(ListingEvent)->Unit):Outcome<Unit> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"No protocol"))
  }
  val membership=session.registerBackend(backend)
  val endpoint=RemoteEndpoint(EndpointId("effect-endpoint"),RemoteProtocol.SFTP,"host",22)
  val address=Location.Remote(endpoint,AbsolutePath("/chosen"))
  val request=JobRemoteIoRequest("CREATE",address,rawName="Unicode café",creationKind=CreationKind.EMPTY_FILE)
  val registry=OwnedIoRegistry(backend.id)
  private val slots=java.util.IdentityHashMap<JobEffectEntry,OwnedIoRegistry.Slot>()
  var lastEntry:JobEffectEntry?=null
  private val phases=java.util.IdentityHashMap<OwnedIoRegistry.Slot,ObservedReadState>()
  fun reserve(captured:CapturedJobEffectUse,ack:()->Unit):JobEffectEntry{
   val slot=registry.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok()
   phases[slot]=ObservedReadState.OPEN
   registry.attach(slot){OwnedIoCustodyFact(slot.id,backend.id,OwnedIoOperation.WRITER_PREFLIGHT,null,null,null,null,address,phases[slot]!!,null)}
   return captured.reserve(backend,slot,request,ack){actual->slots[actual]=slot;lastEntry=actual}
  }
  fun retire(entry:JobEffectEntry){val slot=checkNotNull(slots[entry]);phases[slot]=ObservedReadState.CLOSED;entry.localRetirementConfirmed(registry.closedWithReceipt(slot))}
  init{assertSame(retained,session);membership.bindRegistry(backend,registry);if(start)session.start(issuer)}
  fun close(){lock.close();gate.closeAndJoinForTest();root.toFile().deleteRecursively()}
 }
 private fun PrivateIoGate.closeAndJoinForTest()=runBlocking{assertTrue(closeAndJoin() is Outcome.Success)}
 private suspend fun Fixture.unit(action:suspend(JobEffectUse)->Unit):Pair<JobEffectUse,Job>{
  lateinit var use:JobEffectUse;lateinit var scope:Job
  coroutineScope{scope=currentCoroutineContext()[Job]!!;use=session.begin(issuer,Any(),JobId("job"),ItemId("item"),scope);withContext(use){action(use)}}
  return use to scope
 }
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 @Test fun actualJoinedChannelAndPublicationAcknowledgementPrecedeMetadataTransfer()=runBlocking{
  val f=Fixture();val data=Files.createTempFile("actual-effect-data-","")
  try{
   var acknowledged=0;lateinit var entry:JobEffectEntry
   val(use,scope)=f.unit{
    val captured=f.membership.capture(f.backend).ok()!!
    entry=f.reserve(captured){acknowledged++}
    val channel=FileChannel.open(data,StandardOpenOption.WRITE)
    try{channel.write(java.nio.ByteBuffer.wrap(byteArrayOf(1,2,3)));channel.force(true)}finally{channel.close()}
    entry.returnedAddress(f.address.copy(path=AbsolutePath("/chosen/Unicode café")))
    f.retire(entry)
   }
   val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
   val publish=async{f.session.publish(f.issuer,use,scope){records->
    assertEquals(1,records.size);assertTrue(records.single().localRetirementConfirmed);assertTrue(records.single().executionScopeJoined)
    assertEquals("/chosen/Unicode café",records.single().returnedAddress!!.path.value)
    entered.complete(Unit);release.await();assertEquals(0,acknowledged)
   }}
   entered.await();assertEquals(0,acknowledged);release.complete(Unit);assertTrue(publish.await() is Outcome.Success)
   assertEquals(1,acknowledged);assertTrue(f.session.close(f.issuer) is Outcome.Success)
  }finally{Files.deleteIfExists(data);f.close()}
 }
 @Test fun copiedPositiveContextCannotCaptureButActualExplicitReferenceSurvivesIndependentTask()=runBlocking{
  val f=Fixture()
  try{
   val(use,scope)=f.unit{actual->
    val captured=f.membership.capture(f.backend).ok()!!
    val independent=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    try{
     independent.async(actual){assertTrue(f.membership.capture(f.backend) is Outcome.Failed)}.await()
     independent.async{f.retire(f.reserve(captured){})}.await()
    }finally{independent.cancel()}
   }
   assertTrue(f.session.publish(f.issuer,use,scope){} is Outcome.Success)
   assertTrue(f.session.close(f.issuer) is Outcome.Success)
  }finally{f.close()}
 }
 @Test fun activeOriginalScopeRefusesPublicationAndForeignMemberBeforeAnyAcknowledgement()=runBlocking{
  val f=Fixture()
  try{
   val(use,scope)=f.unit{actual->
    assertTrue(f.membership.capture(object:StorageBackend by f.backend{}) is Outcome.Failed)
    try{f.session.publish(f.issuer,actual,currentCoroutineContext()[Job]!!){};fail("Active scope accepted")}catch(_:IllegalStateException){}
   }
   assertTrue(f.session.publish(f.issuer,use,scope){} is Outcome.Success)
  }finally{f.close()}
 }
 @Test fun missingTypedRetirementPersistsOriginalFactsButCannotReleaseEffectCustody()=runBlocking{
  val f=Fixture()
  try{
   var acknowledged=false
   val(use,scope)=f.unit{
    f.reserve(f.membership.capture(f.backend).ok()!!){acknowledged=true}
   }
   var persisted=false
   val result=f.session.publish(f.issuer,use,scope){records->persisted=true;assertFalse(records.single().localRetirementConfirmed)}
   assertTrue(persisted);assertTrue(result is Outcome.Failed);assertFalse(acknowledged)
   assertTrue(f.session.close(f.issuer) is Outcome.Failed)
  }finally{f.close()} // Test-only native binding teardown; logical session stays held.
 }
 @Test fun publicationFailureNeverInvokesBackendAcknowledgementOrBecomesNoopSuccess()=runBlocking{
  val f=Fixture()
  try{
   var acknowledged=false
   val(use,scope)=f.unit{f.retire(f.reserve(f.membership.capture(f.backend).ok()!!){acknowledged=true})}
   val primary=java.io.IOException("Controlled post-save unknown acknowledgement")
   try{f.session.publish(f.issuer,use,scope){throw primary};fail("Failure swallowed")}catch(error:java.io.IOException){assertSame(primary,error)}
   assertFalse(acknowledged);assertTrue(f.session.close(f.issuer) is Outcome.Failed)
   try{f.session.publish(f.issuer,use,scope){};fail("Unknown publication retried")}catch(_:IllegalStateException){}
  }finally{f.close()}
 }
 @Test fun failedMetadataCallbackKeepsOriginalUseButIndependentAcknowledgementsStillRun()=runBlocking{
  val f=Fixture()
  try{
   val first=java.io.IOException("Controlled metadata publication failure");var second=false
   val(use,scope)=f.unit{
    val captured=f.membership.capture(f.backend).ok()!!
    f.retire(f.reserve(captured){throw first})
    f.retire(f.reserve(captured){second=true})
   }
   try{f.session.publish(f.issuer,use,scope){};fail("Callback failure swallowed")}catch(error:java.io.IOException){assertSame(first,error)}
   assertTrue(second);assertTrue(f.session.close(f.issuer) is Outcome.Failed)
  }finally{f.close()}
 }

 @Test fun anotherActualClosedSlotReceiptCannotUpgradeThisOriginalEntry()=runBlocking{
  val f=Fixture()
  try{
   val(use,scope)=f.unit{
    val entry=f.reserve(f.membership.capture(f.backend).ok()!!){}
    val other=OwnedIoRegistry(f.backend.id)
    val slot=other.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok()
    val foreign=other.closedWithReceipt(slot) // Genuine unused close, different actual issuer/slot.
    try{entry.localRetirementConfirmed(foreign);fail("Foreign closure upgraded original entry")}catch(_:IllegalArgumentException){}
    f.retire(entry)
   }
   assertTrue(f.session.publish(f.issuer,use,scope){assertTrue(it.single().localRetirementConfirmed)} is Outcome.Success)
  }finally{f.close()}
 }

 @Test fun originalPreissuedRootFactoryEnrollsActualLateDelegateAndExplicitlyForwardsCapturedUse()=runBlocking{
  val f=Fixture(false)
  try{
   val originalRoot=Any();val factory=f.session.reserveBackendIssuer(originalRoot)
   f.session.start(f.issuer)
   val delegate=object:StorageBackend by f.backend{override val id="actual-late-delegate"}
   try{factory.register(Any(),delegate);fail("Foreign Root enrolled delegate")}catch(_:IllegalArgumentException){}
   val member=factory.register(originalRoot,delegate);val registry=OwnedIoRegistry(delegate.id);member.bindRegistry(delegate,registry)
   val(use,scope)=f.unit{
    val captured=member.capture(delegate).ok()!!
    val independent=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    try{
     independent.async{
      assertNull(member.capture(delegate).ok()) // No ambient positive caller Job/use copied.
      captured.call(delegate){
       assertSame(captured,member.capture(delegate).ok())
       val slot=registry.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok()
       registry.attach(slot){OwnedIoCustodyFact(slot.id,delegate.id,OwnedIoOperation.WRITER_PREFLIGHT,null,null,null,null,f.address,ObservedReadState.CLOSED,null)}
       val entry=captured.reserve(delegate,slot,f.request){}
       assertTrue(factory.retireMetadata(originalRoot,delegate,member) is Outcome.Failed)
       entry.localRetirementConfirmed(registry.closedWithReceipt(slot))
      }
     }.await()
    }finally{independent.cancel()}
   }
   assertTrue(f.session.publish(f.issuer,use,scope){} is Outcome.Success)
   assertTrue(factory.retireMetadata(originalRoot,delegate,member) is Outcome.Success)
   try{f.session.registerBackend(delegate);fail("Late direct enrollment bypassed original Root issuer")}catch(_:IllegalStateException){}
  }finally{f.close()}
 }

 @Test fun forwardedRootAttemptAcknowledgementRunsOnlyForEffectAfterActualSave()=runBlocking{
  val f=Fixture()
  try{
   var rootAcknowledgements=0;var backendAcknowledgements=0
   val(use,scope)=f.unit{
    val original=f.membership.capture(f.backend).ok()!!
    original.call(f.backend,{rootAcknowledgements++}){
     val carried=f.membership.capture(f.backend).ok()!!
     assertNotSame(original,carried)
     f.retire(f.reserve(carried){backendAcknowledgements++})
    }
   }
   assertEquals(0,rootAcknowledgements);assertEquals(0,backendAcknowledgements)
   f.session.publish(f.issuer,use,scope){assertEquals(0,rootAcknowledgements);assertEquals(0,backendAcknowledgements)}.ok()
   assertEquals(1,backendAcknowledgements);assertEquals(1,rootAcknowledgements)
  }finally{f.close()}
 }

 @Test fun rootReservationHookCannotLoseIndexedEntryOrRunBeforeOwnerCapture()=runBlocking{
  val f=Fixture()
  try{
   val primary=java.io.IOException("Controlled Root reservation hook failure");var acknowledged=false
   val(use,scope)=f.unit{
    val captured=f.membership.capture(f.backend).ok()!!
    try{captured.call(f.backend,{
        assertNotNull(f.lastEntry);assertTrue(f.session.close(f.issuer) is Outcome.Failed)
        throw primary
      },{acknowledged=true}){
        f.reserve(f.membership.capture(f.backend).ok()!!){}
      };fail("Reservation hook swallowed")
    }catch(error:java.io.IOException){assertTrue(generateSequence(error as Throwable?){it.cause?.takeUnless{next->next===it}}.take(16).any{it===primary})}
    assertFalse(acknowledged)
    f.retire(checkNotNull(f.lastEntry)) // Actual untouched original slot, not another/no-op receipt.
   }
   f.session.publish(f.issuer,use,scope){assertEquals(1,it.size);assertFalse(acknowledged)}.ok()
   assertTrue(acknowledged)
  }finally{f.close()}
 }

}
