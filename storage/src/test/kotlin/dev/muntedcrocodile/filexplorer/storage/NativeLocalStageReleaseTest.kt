package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Actual Native temporary files and original effect session. Controlled persistence
 * does not establish parent Engine full-image durability or App activation. */
class NativeLocalStageReleaseTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 @Test fun exactStageReleaseJoinsAndAcknowledgesBeforeNamespaceRetires()=scenario(false,false)
 @Test fun replacedStageRefusesAndRetainsActualNamespace()=scenario(true,false)
 @Test fun afterCloseFailureRetainsNamespaceAndDoesNotRetryActualClose()=scenario(false,true)
 @Test fun seventyAcknowledgedReleasesReuseSameNamespaceAndSharedRegistry()=scenario(false,false,70)
 private fun scenario(replace:Boolean,closeFault:Boolean,cycles:Int=1)=runBlocking{
  val root=Files.createTempDirectory("native-stage-release-");val private=Files.createDirectory(root.resolve("private"));val user=Files.createDirectory(root.resolve("user"))
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(private){};val lock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
  val store=Any();val catalog=Any();val owner=Any();val binding=member.bindStore(lock,store);val context=gate.initializeEvidence{}
  val managed=ManagedContentCatalogSession.open(member,binding,store,catalog,context){}
  val routes=LocalPrivateReadRouter.create(gate,context);routes.register(managed);var io:NativeLocalIo?=null
  val backend=LocalStorageBackend.configuredNativeUserAndPrivate(gate,context,routes){io=it}
  val effects=JobEffectSession.open(member,binding,store,owner){};val membership=effects.registerBackend(backend);io!!.bindBackendEffects(backend,membership);effects.start(owner)
  var stageOwner:NativeLocalStage?=null;var actor:NativeLocalStageRelease?=null
  var closeAttempts=0;val rawTokens=ArrayList<Long>();lateinit var job:Job;lateinit var use:JobEffectUse
  try{
   repeat(cycles){
   val parent=io!!.inspect(Location.Local(AbsolutePath(user.toString()))){}.ok()
   val dir=DirectoryBinding(DirectoryIdentity(parent.location,checkNotNull(parent.evidence.objectToken)))
   coroutineScope{job=currentCoroutineContext()[Job]!!;use=effects.begin(owner,Any(),JobId("job"),ItemId("item"),job)
    withContext(use){
     val captured=io!!.captureEffect(backend).ok()!!
     val request=JobLocalIoRequest("STAGE",parent.location as Location.Local,rawName="stage",operationId="operation",parent=dir,guarantee=MutationGuarantee.CHECKED)
     val stage=io!!.stages.create(backend,request,captured){stageOwner=it}.ok()
     stageOwner!!.write(byteArrayOf(1,2,3));stageOwner!!.checkpoint()
     assertTrue(io!!.stages.hasRetainedNamespace());assertSame(stageOwner,io!!.stages.owners().single())
     assertTrue(io!!.stages.release(backend,stage.copy(),captured,{fail("Copied stage acquired actor")}) is Outcome.Failed)
     if(replace){Files.move(user.resolve("stage"),user.resolve("original"));Files.write(user.resolve("stage"),byteArrayOf(9))}
     val result=io!!.stages.release(backend,stage,captured,{actor=it}){slot->
      closeAttempts++;rawTokens+=slot;val code=NativePrivateIo.closeSlot0(slot)
      if(closeFault&&actor?.unlinkAcknowledged==true)5 else code
     }
     if(replace||closeFault){
      assertTrue(result is Outcome.Failed);assertTrue(io!!.stages.hasRetainedNamespace())
      val attempts=closeAttempts
      assertTrue(io!!.stages.release(backend,stage,captured,{fail("Release replay acquired actor")}) is Outcome.Failed)
      actor!!.closeAndJoin();assertEquals(attempts,closeAttempts)
      if(replace){assertArrayEquals(byteArrayOf(9),Files.readAllBytes(user.resolve("stage")));assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(user.resolve("original")))}
      else assertFalse(Files.exists(user.resolve("stage"))) // Physical unlink is not logical retirement after uncertain close.
     }else{
      result.ok();assertFalse(io!!.stages.hasRetainedNamespace());assertFalse(Files.exists(user.resolve("stage")))
      assertTrue(stageOwner!!.closeConfirmed);assertTrue(actor!!.namespaceConfirmed)
     }
    }
   }
   var persisted=false
   val published=effects.publishIo(owner,use,job){records->
    persisted=true
    assertEquals(setOf("STAGE","RELEASE_STAGE"),records.map{it.request.kind}.toSet());assertEquals(2,records.size)
    assertTrue(records.single{it.request.kind=="STAGE"}.localRetirementConfirmed)
    assertEquals(!closeFault,records.single{it.request.kind=="RELEASE_STAGE"}.localRetirementConfirmed)
    if(!replace&&!closeFault)assertFalse(io!!.stages.hasRetainedNamespace())
   }
   if(closeFault){assertTrue(published is Outcome.Failed);assertTrue(persisted);assertTrue(effects.close(owner) is Outcome.Failed)}
   else published.ok()
   }
   if(!closeFault)effects.close(owner).ok()
  }finally{
   actor?.closeAndJoin();stageOwner?.closeAndJoin()
   if(replace||closeFault){
    assertTrue(io!!.closeAndJoin() is Outcome.Failed)
    // Test-only cleanup of exact Native fixture tokens after controlled faults.
    // This is not production typed retirement or permission to retry FD integers.
    gate.closeAndJoin()
    for(token in rawTokens+listOf(lock.resource.token,member.resource.token))NativePrivateIo.closeSlot0(token)
    NativePrivateIo.closeGate0(gate.nativeId)
   }else{io!!.closeAndJoin().ok();gate.closeAndJoin().ok()}
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
}
