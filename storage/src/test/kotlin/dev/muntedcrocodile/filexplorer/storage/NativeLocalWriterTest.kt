package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real Native FD/tasks/effect registry. Controlled publish callback is not the
 * parent Engine durable image or App activation. No Local adapter is enabled. */
class NativeLocalWriterTest{
 private class Cancel(val marker:Any):CancellationException()
 private class ReservationFailure:RuntimeException()
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 @Test fun actualWriteLeaseFreezesCallerBytesAndRecordsDistinctOriginalEffect()=scenario(0)
 @Test fun rootHookFailureRetainsActualWriteEntryAndOriginalStage()=scenario(1)
 @Test fun rootHookCancellationPreservesPrimaryAndClosesSameStage()=scenario(2)
 @Test fun foreignCallbackChildCloseRefusesBeforeWaitAndWriterRemainsUsable()=scenario(3)
 @Test fun nullResumeCannotSilentlyContinueEarlierStageBytes()=scenario(5)
 @Test fun queuedWriteCancellationClosesOriginalHolderWithoutWritingCallerArray()=scenario(4)
 private fun scenario(mode:Int)=runBlocking{
  val root=Files.createTempDirectory("native-writer-");val private=Files.createDirectory(root.resolve("private"));val user=Files.createDirectory(root.resolve("user"))
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(private){};val lock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
  val store=Any();val catalog=Any();val owner=Any();val binding=member.bindStore(lock,store);val context=gate.initializeEvidence{}
  val managed=ManagedContentCatalogSession.open(member,binding,store,catalog,context){}
  val routes=LocalPrivateReadRouter.create(gate,context);routes.register(managed);var io:NativeLocalIo?=null
  val backend=LocalStorageBackend.configuredNativeUserAndPrivate(gate,context,routes){io=it}
  val effects=JobEffectSession.open(member,binding,store,owner){};val membership=effects.registerBackend(backend);io!!.bindBackendEffects(backend,membership);effects.start(owner)
  var original:NativeLocalStage?=null;var writer:NativeLocalWriter?=null;lateinit var use:JobEffectUse;lateinit var job:Job
  var metadataAcknowledged=0
  try{
   val parent=io!!.inspect(Location.Local(AbsolutePath(user.toString()))){}.ok()
   val dir=DirectoryBinding(DirectoryIdentity(parent.location,checkNotNull(parent.evidence.objectToken)))
   coroutineScope{job=currentCoroutineContext()[Job]!!;use=effects.begin(owner,Any(),JobId("job"),ItemId("item"),job)
    withContext(use){
     val captured=io!!.captureEffect(backend).ok()!!
     val stage=io!!.stages.create(backend,JobLocalIoRequest("STAGE",parent.location as Location.Local,rawName="stage",operationId="operation",parent=dir,guarantee=MutationGuarantee.CHECKED),captured){original=it}.ok()
     assertTrue(io!!.stages.openWrite(backend,stage.copy(),null,captured){fail("Copied stage reached callback")} is Outcome.Failed)
     val resume=ResumePoint(stage.initialEvidence,0,Digest(ChecksumAlgorithm.SHA256,"0".repeat(64)))
     assertTrue(io!!.stages.openWrite(backend,stage,resume,captured){fail("Resume acquired writer")} is Outcome.Failed)
     if(mode==5){
      original!!.write(byteArrayOf(1,2,3))
      assertTrue(io!!.stages.openWrite(backend,stage,null,captured){fail("Implicit resume acquired writer")} is Outcome.Failed)
      assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(user.resolve("stage")))
      io!!.stages.release(backend,stage,captured,{}).ok();return@withContext
     }
     val cancellation=Cancel(Any());var delivered=false
     val result=try{
      captured.call(backend,{
       if(mode in 1..2){assertTrue(runBlocking{original!!.closeAndJoin()} is Outcome.Failed)}
       if(mode==3){assertTrue(runBlocking{withContext(Dispatchers.Default){original!!.closeAndJoin()}} is Outcome.Failed)}
       if(mode==1)throw ReservationFailure()
       if(mode==2)throw cancellation
      },{metadataAcknowledged++}){
       io!!.stages.openWrite(backend,stage,null,io!!.captureEffect(backend).ok()!!){writer=it;delivered=true}
      }
     }catch(actual:Cancel){assertEquals(2,mode);assertSame(cancellation,actual);null}
     if(mode in 1..2){
      if(mode!=2)assertTrue(result is Outcome.Failed)
      assertFalse(mode in 1..2&&delivered);assertTrue(original!!.closeConfirmed)
      assertEquals(0,Files.size(user.resolve("stage")))
     }else{
      result!!.ok();assertTrue(delivered)
      assertTrue(io!!.stages.openWrite(backend,stage,null,captured){fail("Second writer")} is Outcome.Failed)
      try{original!!.write(byteArrayOf(9));fail("Direct stage bypassed lease")}catch(_:IllegalStateException){}
      try{writer!!.write(ByteArray(32769));fail("Oversized write")}catch(_:IllegalArgumentException){}
      val entered=CountDownLatch(1);val release=CountDownLatch(1)
      val bytes="actual 家 😀 original".toByteArray();val frozen=bytes.copyOf()
      coroutineScope{
       val blocker=async(Dispatchers.Default){original!!.perform{entered.countDown();check(release.await(5,TimeUnit.SECONDS))}}
       try{
        assertTrue(entered.await(5,TimeUnit.SECONDS))
        val write=async(start=CoroutineStart.UNDISPATCHED){writer!!.write(bytes)} // Copy occurred; actual holder is blocked.
        bytes.fill(8)
        if(mode==4)write.cancel(cancellation)
        release.countDown();blocker.await()
        try{write.await();assertTrue(mode==0||mode==3)}catch(actual:Cancel){assertEquals(4,mode);assertSame(cancellation,actual)}
       }finally{release.countDown()}
      }
      if(mode==0||mode==3){assertArrayEquals(frozen,Files.readAllBytes(user.resolve("stage")));assertEquals(frozen.size.toLong(),writer!!.checkpoint().sizeBytes.valueOrNull())}
      else assertEquals(0,Files.size(user.resolve("stage")))
      writer!!.closeAndJoin().ok();writer!!.closeAndJoin().ok();assertTrue(original!!.closeConfirmed)
     }
     assertTrue(io!!.stages.hasRetainedNamespace());assertEquals(0,metadataAcknowledged)
     io!!.stages.release(backend,stage,captured,{}).ok()
     assertFalse(Files.exists(user.resolve("stage")))
    }
   }
   assertTrue(effects.close(owner) is Outcome.Failed) // Physical closure alone cannot retire the original entries.
   effects.publishIo(owner,use,job){records->
    assertEquals(if(mode==5)2 else 3,records.size);assertEquals(if(mode==5)setOf("STAGE","RELEASE_STAGE")else setOf("STAGE","WRITE","RELEASE_STAGE"),records.map{it.request.kind}.toSet())
    assertTrue(records.all{it.localRetirementConfirmed});assertEquals(0,metadataAcknowledged)
    if(mode!=5)assertEquals("operation",(records.single{it.request.kind=="WRITE"}.request as JobLocalIoRequest).operationId)
   }.ok()
   assertEquals(if(mode==5)0 else 1,metadataAcknowledged);effects.close(owner).ok()
  }finally{original?.closeAndJoin();io!!.closeAndJoin().ok();gate.closeAndJoin().ok();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}}
 }
}
