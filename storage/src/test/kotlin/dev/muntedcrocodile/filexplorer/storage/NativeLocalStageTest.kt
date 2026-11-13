package dev.muntedcrocodile.filexplorer.storage
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Actual Native file/task/FD + real effect session. Controlled persist is NOT
 * Parent Engine full-image durability or App cohort acceptance. Adapter unexposed. */
class NativeLocalStageTest{
 private class ReservationFailure(val marker:Any):RuntimeException()
 private class ReservationCancellation(val marker:Any):CancellationException()
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 @Test fun actualStageBytesOriginalObjectAndTypedClosePrecedeMetadataAcknowledgement()=stageScenario(false)
 @Test fun failedReservationCallbackCannotBecomeReadyOrCreateNamespace()=stageScenario(true)
 @Test fun cancelledReservationRetainsPrimaryAndCannotCreateNamespace()=stageScenario(true,true)
 private fun stageScenario(failReservation:Boolean,cancelReservation:Boolean=false)=runBlocking{
  val root=Files.createTempDirectory("native-stage-owner-");val private=Files.createDirectory(root.resolve("private"));val user=Files.createDirectory(root.resolve("user"))
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(private){};val lock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
  val store=Any();val catalog=Any();val owner=Any();val binding=member.bindStore(lock,store);val context=gate.initializeEvidence{}
  val managed=ManagedContentCatalogSession.open(member,binding,store,catalog,context){}
  val routes=LocalPrivateReadRouter.create(gate,context);routes.register(managed);var io:NativeLocalIo?=null
  val backend=LocalStorageBackend.configuredNativeUserAndPrivate(gate,context,routes){io=it}
  val effects=JobEffectSession.open(member,binding,store,owner){};val membership=effects.registerBackend(backend);io!!.bindBackendEffects(backend,membership);effects.start(owner)
  var stage:NativeLocalStage?=null;lateinit var use:JobEffectUse;lateinit var scope:Job;var acknowledged=0;var constructingRefused=false
  try{
   val parent=io!!.inspect(Location.Local(AbsolutePath(user.toString()))){}.ok()
   val directory=DirectoryBinding(DirectoryIdentity(parent.location,checkNotNull(parent.evidence.objectToken)))
   val request=JobLocalIoRequest("STAGE",parent.location as Location.Local,rawName="stage",operationId="operation",parent=directory,guarantee=MutationGuarantee.CHECKED).owned()
   coroutineScope{scope=currentCoroutineContext()[Job]!!;use=effects.begin(owner,Any(),JobId("job"),ItemId("item"),scope)
    withContext(use){
     val captured=io!!.captureEffect(backend).ok()!!
     val slot=io!!.reads.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok()
     stage=NativeLocalStage(io!!,slot,backend,request){acknowledged++}
     assertTrue(stage!!.closeAndJoin() is Outcome.Failed) // Unstarted bind never implies no owner or blocks forever.
     // Own fields prevent coroutine debug stack-recovery cloning.
     val injected=if(cancelReservation)ReservationCancellation(Any())else ReservationFailure(Any())
     val bindingFailure=runCatching{captured.call(backend,{
      constructingRefused=runBlocking{stage!!.closeAndJoin() is Outcome.Failed}
      if(failReservation)throw injected
     },{}){stage!!.bind(membership.capture(backend).ok()!!)}}.exceptionOrNull()
     assertTrue(constructingRefused)
     if(failReservation){
      assertSame(injected,bindingFailure)
      val acquisitionFailure=runCatching{stage!!.acquire()}.exceptionOrNull()
      assertTrue(acquisitionFailure is StorageFailure);assertEquals(FailureCode.IO,(acquisitionFailure as StorageFailure).failure.code)
      assertFalse(stage!!.namespaceAttempted);assertNull(stage!!.actualStage);assertFalse(Files.exists(user.resolve("stage")))
     }else{
      assertNull(bindingFailure)
      val objectRef=stage!!.acquire();assertTrue(stage!!.owns(objectRef));assertFalse(stage!!.owns(objectRef.copy()))
      val bytes="actual 家 😀".toByteArray();stage!!.write(bytes);assertEquals(bytes.size.toLong(),stage!!.checkpoint().sizeBytes.valueOrNull())
      assertArrayEquals(bytes,Files.readAllBytes(user.resolve("stage")))
     }
     stage!!.closeAndJoin().ok()
     assertEquals(0,acknowledged);assertTrue(io!!.inspectOwnedIo().ok().entries.isEmpty())
    }
   }
   effects.publishIo(owner,use,scope){records->
    val record=records.single();assertEquals(request,record.request);assertEquals(stage!!.actualStage?.location,record.returnedAddress)
    assertTrue(record.localRetirementConfirmed);assertEquals(0,acknowledged)
   }.ok()
   assertEquals(1,acknowledged);assertEquals(!failReservation,Files.exists(user.resolve("stage"))) // metadata ACK does NOT delete namespace.
   effects.close(owner).ok()
  }finally{stage?.closeAndJoin();io!!.closeAndJoin().ok();gate.closeAndJoin().ok();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}}
 }
}
