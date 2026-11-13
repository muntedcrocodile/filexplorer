package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.net.Socket

/** Real native authoritative journal, actual structured worker, host file writer/socket.
 * Protocol address/metadata projection is controlled; no authenticated server/device claim. */
class JobEffectJournalTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 private inner class Fixture(val holdTransport:Boolean=false){
  val root=Files.createTempDirectory("effect-engine-");val user=Files.createDirectory(root.resolve("user"))
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(Files.createDirectory(root.resolve("private"))){}
  val journal=OwnedFileJobJournal.open(member){}
  val disk=InterpretedDiskBackend(user,RemoteProtocol.SMB3)
  val actual=OwnedInterpretedDiskBackend(disk)
  val registry=OwnedIoRegistry(actual.id)
  lateinit var membership:JobEffectBackendMember
  var acknowledgements=0;var savedBeforeAcknowledgement=false
  var physical:Socket?=null;var entry:JobEffectEntry?=null;var slot:OwnedIoRegistry.Slot?=null
  var phase=ObservedReadState.OPENING;var selfCloseRefused=false
  lateinit var engine:DurableJobEngine
  val backend=object:StorageBackend by actual{
   override suspend fun openCreateObserved(request:ObservedPathCreateRequest,retain:suspend(ObservedPathOutput)->Unit):Outcome<ObservedPathStreamWriter>{
    val use=membership.capture(this).ok()!!
    val reserved=registry.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok();slot=reserved
    registry.attach(reserved){OwnedIoCustodyFact(reserved.id,id,OwnedIoOperation.WRITER_PREFLIGHT,request.operationId,null,null,null,request.parent.location,phase,null)}
    entry=use.reserve(this,reserved,JobRemoteIoRequest("CREATE",request.parent.location as Location.Remote,
     rawName=request.rawName,creationKind=CreationKind.EMPTY_FILE,operationId=request.operationId)){
      val saved=JournalCodec.decodeImage(journal.load()!!).effects.single()
      assertTrue(saved.localRetirementConfirmed&&saved.executionScopeJoined)
      savedBeforeAcknowledgement=true;acknowledgements++
     }
    physical=Socket() // Actual returned native socket retained before any getter/use.
    phase=ObservedReadState.OPEN
    val writer=actual.openCreateObserved(request){known->entry!!.returnedAddress(known.location as Location.Remote);retain(known)}.ok()
    return Outcome.Success(object:ObservedPathStreamWriter by writer{
     override suspend fun finish():ObservedPathMutationReceipt{
      try{withContext(NonCancellable){engine.shutdown()};fail("Own execution retired engine")}catch(_:IllegalStateException){selfCloseRefused=true}
      return writer.finish()
     }
     override suspend fun closeAndJoin(){writer.closeAndJoin();if(!holdTransport)settleTransport()}
    })
   }
  }
  fun settleTransport(){
   val socket=checkNotNull(physical);socket.close() // Same actual close once, no inspected Boolean.
   physical=null;phase=ObservedReadState.CLOSED
   entry!!.localRetirementConfirmed(registry.closedWithReceipt(checkNotNull(slot)))
  }
  suspend fun open(){
   var captured:JobEffectSession?=null
   val factory=journal.jobEffects(retainSession={captured=it},onSessionReady={ready->
    assertSame(captured,ready);membership=ready.registerBackend(backend);membership.bindRegistry(backend,registry)
   })
   engine=DurableJobEngine.openWithEffects(BackendRegistry(listOf(backend)),OwnedJobJournal(journal),factory)
  }
  fun request():OperationRequest.Create{
   val parent=disk.entry(disk.location(user))
   return OperationRequest.Create(parent.location,"actual Unicode café",CreationKind.EMPTY_FILE,observedPath=
    ObservedPathConsent(emptyList(),ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,
     ObservedPathLimits(maxBytes=1024),disk.kind))
  }
  suspend fun done(id:JobId)=withTimeout(10_000){while(true){
   val result=engine.jobs().ok().single{it.id==id};if(result.state !in setOf(JobState.QUEUED,JobState.RUNNING))return@withTimeout result
   delay(2)
  };error("unreachable")}
  suspend fun close(){engine.shutdown();gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 @Test fun actualNativeSaveAndJoinedExecutionPrecedeOriginalMetadataAcknowledgement()=runBlocking{
  val f=Fixture();f.open()
  try{
   val id=f.engine.submit(f.request()).ok();assertEquals(JobState.COMPLETED,f.done(id).state)
   withTimeout(5000){while(f.acknowledgements==0)delay(2)}
   assertTrue(f.savedBeforeAcknowledgement);assertTrue(f.selfCloseRefused)
   val record=f.engine.inspectJobEffects(id).ok().single()
   assertTrue(record.localRetirementConfirmed&&record.executionScopeJoined)
   assertEquals(f.disk.location(f.user.resolve("actual Unicode café")),record.returnedAddress)
   val bytes=f.journal.load()!!;val image=JournalCodec.decodeImage(bytes)
   assertEquals(11,java.nio.ByteBuffer.wrap(bytes,32,4).int)
   assertEquals(record,image.effects.single())
   try{JournalCodec.encodeImage(image,10);fail("Effects dropped to10")}catch(_:IllegalArgumentException){}
   try{JournalCodec.decode(bytes);fail("Legacy projection dropped custody")}catch(_:IllegalArgumentException){}
   assertEquals(0L,Files.size(f.user.resolve("actual Unicode café")))
  }finally{f.close()}
 }
 @Test fun quiescedOriginalJournalCanReceiveLateTypedTransportSettlementWithoutRepeatingCreate()=runBlocking{
  val f=Fixture(true);f.open()
  try{
   val id=f.engine.submit(f.request()).ok();assertEquals(JobState.COMPLETED,f.done(id).state)
   withTimeout(5000){while(f.engine.inspectJobEffects(id).ok().isEmpty())delay(2)}
   assertFalse(f.engine.inspectJobEffects(id).ok().single().localRetirementConfirmed)
   assertEquals(0,f.acknowledgements);f.engine.quiesceWorkAndJoin().ok()
   try{f.engine.shutdown();fail("Unretired original effect closed journal")}catch(_:java.io.IOException){}
   assertEquals(OwnedFileJournalPhase.READY,f.journal.snapshot().phase)
   assertNotNull(f.journal.load());assertEquals(1,f.actual.creates)
   f.settleTransport();f.engine.reconcileJobEffects().ok()
   assertEquals(1,f.acknowledgements);assertTrue(f.engine.inspectJobEffects(id).ok().single().localRetirementConfirmed)
   assertEquals(1,f.actual.creates);assertEquals(listOf("actual Unicode café"),Files.list(f.user).use{it.map{p->p.fileName.toString()}.toList()})
  }finally{f.close()}
 }
 @Test fun effectEnvelopeCannotReopenThroughLegacyEngineEvenWhenItsHistoryIsEmpty()=runBlocking{
  val f=Fixture();f.open()
  try{
   f.engine.shutdown()
   val before=Files.readAllBytes(f.root.resolve("private/jobs.bin"))
   assertTrue(JournalCodec.decodeImage(before).requiresEffectCustody)
   val reopened=OwnedFileJobJournal.open(f.member){}
   try{DurableJobEngine.open(BackendRegistry(emptyList()),OwnedJobJournal(reopened));fail("Legacy execution downgrade")}catch(error:java.io.IOException){assertTrue(error.message!!.contains("requires concrete effect custody"))}
   assertArrayEquals(before,Files.readAllBytes(f.root.resolve("private/jobs.bin")))
   assertEquals(0,f.actual.creates)
   val original=OwnedFileJobJournal.open(f.member){}
   f.engine=DurableJobEngine.openWithEffects(BackendRegistry(emptyList()),OwnedJobJournal(original),original.jobEffects())
   assertTrue(f.engine.jobs().ok().isEmpty())
  }finally{f.close()}
 }
 @Test fun effectReceiptFlagsAreCanonicalAndGenuineHistoryReopensWithoutLiveAuthority()=runBlocking{
  val f=Fixture();f.open()
  try{
   val id=f.engine.submit(f.request()).ok();f.done(id)
   withTimeout(5000){while(f.acknowledgements==0)delay(2)}
   val image=f.journal.load()!!;val payload=image.copyOfRange(32,image.size)
   payload[payload.lastIndex]=2
   val malformed=java.security.MessageDigest.getInstance("SHA-256").digest(payload)+payload
   try{JournalCodec.decodeImage(malformed);fail("Noncanonical custody flag") }catch(_:IllegalStateException){}
   val expected=f.engine.inspectJobEffects(id).ok()
   f.engine.shutdown()
   val reopened=OwnedFileJobJournal.open(f.member){}
   f.engine=DurableJobEngine.openWithEffects(BackendRegistry(emptyList()),OwnedJobJournal(reopened),reopened.jobEffects())
   assertEquals(expected,f.engine.inspectJobEffects(id).ok())
   assertEquals(1,f.actual.creates)
  }finally{f.close()}
 }

}
