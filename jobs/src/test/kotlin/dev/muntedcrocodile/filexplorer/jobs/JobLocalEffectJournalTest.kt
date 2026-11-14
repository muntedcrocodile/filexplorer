package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.file.Files
import java.time.Instant

/** Actual Native authoritative journal and original Engine worker, with the existing
 * controlled host-disk target. This does not select the production Local mutator. */
class JobLocalEffectJournalTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 private inner class Fixture {
  val root=Files.createTempDirectory("local-effect-engine-")
  val user=Files.createDirectory(root.resolve("user"));val disk=DiskBackend()
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(Files.createDirectory(root.resolve("private"))){}
  var journal=OwnedFileJobJournal.open(member){}
  val registry=OwnedIoRegistry(disk.id)
  lateinit var membership:JobEffectBackendMember
  lateinit var engine:DurableJobEngine
  val metadataAcknowledged=CompletableDeferred<Unit>()
  var acknowledgements=0;var creates=0;var persisted:JobIoEffectRecord?=null
  val backend=object:StorageBackend by disk {
   override suspend fun create(parent:DirectoryBinding,rawName:String,kind:CreationKind,guarantee:MutationGuarantee):Outcome<MutationReceipt> {
    val use=membership.capture(this).ok()!!
    val slot=registry.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok();var state=ObservedReadState.OPEN
    registry.attach(slot){OwnedIoCustodyFact(slot.id,id,OwnedIoOperation.WRITER_PREFLIGHT,null,null,null,null,parent.parent.location,state,null)}
    val entry=use.reserve(this,slot,JobLocalIoRequest("CREATE",parent.parent.location as Location.Local,
     rawName=rawName,creationKind=kind,parent=parent,guarantee=guarantee),{
      val bytes=journal.load()!!;assertEquals(14,ByteBuffer.wrap(bytes,32,4).int)
      persisted=JournalCodec.decodeImage(bytes).effects.single().also { assertTrue(it.localRetirementConfirmed&&it.executionScopeJoined) }
      acknowledgements++
      metadataAcknowledged.complete(Unit)
     }){}
    creates++
    val result=disk.create(parent,rawName,kind,guarantee)
    if(result is Outcome.Success)result.value.observed?.let{entry.returnedAddress(it.location)}
    // The actual controlled backend returned only after its held file/directory closes.
    state=ObservedReadState.CLOSED
    entry.localRetirementConfirmed(registry.closedWithReceipt(slot))
    return result
   }
  }
  suspend fun open(){
   val factory=journal.jobEffects(onSessionReady={session->
    membership=session.registerBackend(backend);membership.bindRegistry(backend,registry)
   })
   engine=DurableJobEngine.openWithEffects(BackendRegistry(listOf(backend)),OwnedJobJournal(journal),factory)
  }
  suspend fun runCreate():JobId {
   val at=Location.Local(AbsolutePath(user.toString()));val parent=disk.inspect(at).ok()
   val request=OperationRequest.Create(at,"exact 家",CreationKind.EMPTY_FILE,
    DirectoryBinding(DirectoryIdentity(at,parent.evidence.objectToken!!)))
   val id=engine.submitWithPolicy(request,JobPolicy(MutationGuarantee.CHECKED)).ok()
   val completed=withTimeout(5000){
    metadataAcknowledged.await() // Typed effect closure/full-image ACK is not whole-job completion.
    while(true){
     val actual=engine.jobs().ok().single{it.id==id}
     if(actual.state !in setOf(JobState.QUEUED,JobState.RUNNING))return@withTimeout actual
     delay(2)
    }
    error("unreachable")
   }
   assertEquals(JobState.COMPLETED,completed.state)
   return id
  }
  suspend fun close(){engine.shutdown();gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 @Test fun originalNativeJournalSaveAndTypedSlotRetirementPrecedeLocalMetadataAckAndReopenMintsNoOwner()=runBlocking {
  val f=Fixture();f.open()
  try {
   val id=f.runCreate();val facts=f.engine.inspectJobEffects(id).ok().single()
   assertEquals(f.persisted,facts);assertEquals(1,f.acknowledgements);assertEquals(1,f.creates)
   assertEquals(Location.Local(AbsolutePath(f.user.resolve("exact 家").toString())),facts.returnedAddress)
   assertEquals(0L,Files.size(f.user.resolve("exact 家")))
   val bytes=f.journal.load()!!;val image=JournalCodec.decodeImage(bytes)
   try{JournalCodec.encodeImage(image,13);fail("Local record dropped into old schema")}catch(_:IllegalArgumentException){}
   f.engine.shutdown();f.journal=OwnedFileJobJournal.open(f.member){}
   f.engine=DurableJobEngine.openWithEffects(BackendRegistry(emptyList()),OwnedJobJournal(f.journal),f.journal.jobEffects())
   assertEquals(listOf(facts),f.engine.inspectJobEffects(id).ok());assertEquals(1,f.creates);assertEquals(1,f.acknowledgements)
   try{JournalCodec.decode(bytes);fail("Legacy projection dropped custody")}catch(_:IllegalArgumentException){}
  } finally { f.close() }
 }
 @Test fun schema14PreservesEveryLocalCallArgumentAndForeignReturnedFactsWithoutMintingAuthority()=runBlocking {
  val f=Fixture();f.open()
  try {
   f.runCreate();val image=JournalCodec.decodeImage(f.journal.load()!!);val original=image.effects.single()
   val at=original.returnedAddress as Location.Local
   val evidence=ObjectEvidence("original-object","original-revision",Metadata.Reported(3L),Metadata.Reported(Instant.EPOCH))
   val stage=StagedObject(f.backend.id,"operation",at,evidence)
   val parent=(original.request as JobLocalIoRequest).parent!!
   val requests=listOf(
    original.request,
    JobLocalIoRequest("WRITE",at,operationId="operation",stage=stage,resume=ResumePoint(evidence,2,Digest(ChecksumAlgorithm.SHA256,"a".repeat(64)))),
    JobLocalIoRequest("PUBLISH",at,evidence,rawName="published 家",operationId="operation",stage=stage,parent=parent,destination=DestinationExpectation.Existing(evidence),guarantee=MutationGuarantee.CHECKED),
    JobLocalIoRequest("SET_MODE",at,evidence,mode=PosixMode(0)),
    JobLocalIoRequest("SET_OWNER",at,evidence,uid=10001,gid=10002),
    JobLocalIoRequest("SET_MODIFIED",at,evidence,modified=Instant.ofEpochSecond(123,456)),
    JobLocalIoRequest("CREATE_LINK",parent.parent.location as Location.Local,rawName="symbolic",parent=parent,guarantee=MutationGuarantee.CHECKED,linkTarget=LinkTarget.Symbolic("../exact 家")),
    JobLocalIoRequest("CREATE_LINK",parent.parent.location as Location.Local,rawName="hard",parent=parent,guarantee=MutationGuarantee.CHECKED,linkTarget=LinkTarget.Hard(SourceObject(at,evidence))),
    JobLocalIoRequest("CLEANUP_PUBLISHED_STAGE",at,evidence,operationId="operation",stage=stage,parent=parent,guarantee=MutationGuarantee.CHECKED,published=SourceObject(at.copy(navigationPath=AbsolutePath(at.navigationPath.value+"-published")),evidence)),
    JobLocalIoRequest("RELEASE_STAGE",at,operationId="operation",stage=stage),
    JobLocalIoRequest("SYNC_DIRECTORY",parent.parent.location as Location.Local,parent=parent))
   val remote=Location.Remote(RemoteEndpoint(EndpointId("foreign"),RemoteProtocol.SFTP,"host",22),AbsolutePath("/unexpected"))
   val records=requests.mapIndexed{index,request->original.copy(entry="entry-$index",request=request.owned(),returnedAddress=if(index%2==0)at else Location.Archive(remote,"foreign-member"))}
   val combined=image.copy(effects=records+original.copy(entry="remote-entry",request=JobRemoteIoRequest("CREATE",remote,rawName="remote",creationKind=CreationKind.EMPTY_FILE),returnedAddress=at))
   val bytes=JournalCodec.encodeImage(combined,14)
   assertEquals(combined,JournalCodec.decodeImage(bytes))
   try{JournalCodec.encodeImage(combined,13);fail("Mixed effects silently projected")}catch(_:IllegalArgumentException){}
   assertEquals(1,f.creates);assertEquals(1,f.acknowledgements) // Codec facts cannot execute or acknowledge.
  } finally { f.close() }
 }
}
