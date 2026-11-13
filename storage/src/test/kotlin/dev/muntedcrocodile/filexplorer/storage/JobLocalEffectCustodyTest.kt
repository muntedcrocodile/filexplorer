package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.*

/** Actual Native journal binding and real user file; the controlled persist callback
 * is not proof of the Parent Engine's full-image save. */
class JobLocalEffectCustodyTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 @Test fun actualLocalAddressUsesOriginalMemberSlotAndOnlyPostPersistAcknowledgementRetiresMetadata()=runBlocking<Unit>{
  val root=Files.createTempDirectory("local-effect-custody-");val private=Files.createDirectory(root.resolve("private"));val user=Files.createDirectory(root.resolve("user"))
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(private){}
  val lock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val store=Any();val owner=Any()
  val session=JobEffectSession.open(member,member.bindStore(lock,store),store,owner){}
  val backend=object:StorageBackend by LocalStorageBackend(){override val id="local-effect-unit"}
  val registry=OwnedIoRegistry(backend.id);val membership=session.registerBackend(backend);membership.bindRegistry(backend,registry);session.start(owner)
  val parent=Location.Local(AbsolutePath(user.toString()));val created=parent.copy(navigationPath=AbsolutePath(user.resolve("exact 家").toString()))
  val request=JobLocalIoRequest("CREATE",parent,rawName="exact 家",creationKind=CreationKind.EMPTY_FILE,guarantee=MutationGuarantee.CHECKED).owned()
  var ack=0;lateinit var use:JobEffectUse;lateinit var scope:Job
  try{
   coroutineScope{
    scope=currentCoroutineContext()[Job]!!;use=session.begin(owner,Any(),JobId("job"),ItemId("item"),scope)
    withContext(use){
     val captured=membership.capture(backend).ok()!!;val slot=registry.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok();var state=ObservedReadState.OPEN
     registry.attach(slot){OwnedIoCustodyFact(slot.id,backend.id,OwnedIoOperation.WRITER_PREFLIGHT,null,null,null,null,parent,state,null)}
     val entry=captured.reserve(backend,slot,request,{ack++}){}
     FileChannel.open(user.resolve("exact 家"),CREATE_NEW,WRITE).use{channel->channel.write(ByteBuffer.wrap(byteArrayOf(1,2,3)));channel.force(true)}
     entry.returnedAddress(created);state=ObservedReadState.CLOSED;entry.localRetirementConfirmed(registry.closedWithReceipt(slot))
    }
   }
   val reached=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
   val publish=async{session.publishIo(owner,use,scope){rows->
    val row=rows.single();assertEquals(request,row.request);assertEquals(created,row.returnedAddress)
    assertTrue(row.localRetirementConfirmed&&row.executionScopeJoined);assertEquals(0,ack)
    try{(rows as MutableList).clear();fail("Frozen publication records")}catch(_:UnsupportedOperationException){}
    reached.complete(Unit);release.await()
   }}
   reached.await();assertEquals(0,ack);assertTrue(session.close(owner) is Outcome.Failed)
   release.complete(Unit);assertTrue(publish.await() is Outcome.Success);assertEquals(1,ack)
   assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(user.resolve("exact 家")))
   assertTrue(session.close(owner) is Outcome.Success)
  }finally{lock.close();check(gate.closeAndJoin() is Outcome.Success);root.toFile().deleteRecursively()}
 }
 @Test fun completeLocalFactsAreFrozenAndCopiedStageFieldsNeverBecomeOwnerAuthority(){
  val at=Location.Local(AbsolutePath("/user/stage"));val evidence=ObjectEvidence("object","revision",Metadata.Reported(3L),unknown())
  val stage=StagedObject("local","operation",at,evidence)
  val mutable=mutableListOf(DirectoryIdentity(Location.Local(AbsolutePath("/user")),"child"))
  val parent=DirectoryBinding(DirectoryIdentity(Location.Local(AbsolutePath("/")),"anchor"),mutable)
  val request=JobLocalIoRequest("PUBLISH",at,evidence,rawName="exact",operationId="operation",stage=stage,
   parent=parent,destination=DestinationExpectation.Absent,guarantee=MutationGuarantee.CHECKED).owned()
  mutable.clear();assertEquals(1,request.parent!!.descendants.size);assertEquals(stage,request.stage)
  assertNotSame(stage,request.stage) // Facts copy; no live stage holder is manufactured.
  assertTrue(JobLocalIoRequest("RELEASE_STAGE",at,operationId="operation",stage=stage).owned().hasEffect)
  try{JobLocalIoRequest("PUBLISH",at,evidence,rawName="exact",operationId="operation",stage=stage,guarantee=MutationGuarantee.CHECKED).owned();fail("Missing target expectation") }catch(_:IllegalArgumentException){}
  try{request.copy(parent=DirectoryBinding(DirectoryIdentity(Location.Document("content://grant","node"),"foreign"))).owned();fail("Foreign address family") }catch(_:IllegalArgumentException){}
 }
}
