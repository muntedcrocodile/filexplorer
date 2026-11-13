package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

/** Actual Native input/disposition/CONTROL metadata chain. Host document observations
 * are scripted around real isolated FileChannels; no generic Local/Android/protocol proof. */
class GateDraftCompactionTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 private inner class Fixture(val deliver:Boolean=true){
  val root=Files.createTempDirectory("gate-draft-compaction-")
  val target=Files.writeString(root.resolve("target"),"old text")
  val privateRoot=Files.createDirectory(root.resolve("private"))
  val gate=PrivateIoGate.open{}
  val member=gate.enrollRoot(privateRoot){}
  val context=gate.initializeEvidence{}
  val jobMember=member.child("jobs",true){};val draftMember=member.child("drafts",true){}
  val journal=OwnedFileJobJournal.open(jobMember){}
  val disk=DiskBackend();val targetPort=NativeDraftTargetBackend(disk,target).apply{reportAccess=false}
  var nativeLocal:StorageBackend?=null
  val port=object:StorageBackend by targetPort {
   override fun supportsPrivateOwnedStrictRead()=nativeLocal?.supportsPrivateOwnedStrictRead()==true
   override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit)=checkNotNull(nativeLocal).openReadPrivateOwnedStrict(request,admission,retain)
  }
  var failClose=false
  val opening=GateDraftOpening{actual->val result=actual.close();if(failClose){failClose=false;Outcome.Failed(Failure(FailureCode.IO,"Owned fixture after actual close"))}else result}
  val store=GateDraftStore.openOwned(draftMember,opening){}
  lateinit var engine:DurableJobEngine
  lateinit var files:NativeDraftObservedFiles
  lateinit var editor:EditorService
  var event:ManagedInputRetirement?=null;var phaseAtEvent:PrivateInputPhase?=null
  suspend fun open(){
   val factory=journal.managedInputsWithRetirement(context,onSessionReady={actual->
    val routes=LocalPrivateReadRouter.create(gate,context);routes.register(actual);nativeLocal=LocalStorageBackend.configuredPrivateOnly(gate,context,routes)
   },onInputRetired={actual->
    event=actual;phaseAtEvent=store.privateInputFacts().last().phase
    if(deliver)assertTrue(store.captureInputRetirement(engine,actual))
   })
   engine=DurableJobEngine.openManaged(BackendRegistry(listOf(port)),OwnedJobJournal(journal),factory,onOwnerOpened={engine=it;store.bindRetirementIssuer(it)})
   files=NativeDraftObservedFiles(disk,BackendFileWorkspace(BackendRegistry(listOf(port)),engine)).apply{reportAccess=false}
   val view=object:DraftStore by store {
    override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit)=store.stageThrough(files,bytes,retain)
    override suspend fun validate(input:PrivateEditorInput)=store.validateThrough(files,input)
    override fun close(){} // Test view only. Actual primary closes AFTER engine auxiliaries.
   }
   editor=EditorService(files,view)
  }
  suspend fun prepare():Pair<DraftId,PrivateEditorInput>{
   val before=files.observation(disk.location(target))
   val id=editor.openObservedDraft(ObservedReadRequest(ObservedPathSource(before.location,PathObservation.from(before)),Instant.EPOCH,1024)).ok()
   editor.edit(id,TextRange(0,3),"new").ok()
   val current=files.observation(disk.location(target));val parent=files.inspect(disk.location(root)).ok()
   val consent=ObservedPathConsent(listOf(ObservedPathSource(current.location,PathObservation.from(current))),ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,ObservedPathLimits(maxBytes=4096))
   editor.prepareObservedSave(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,consent).ok()
   return id to checkNotNull(store.load(id)!!.save).input
  }
  suspend fun dispose(input:PrivateEditorInput){
   val review=editor.reviewPrivateInputDisposition(input.id).ok()
   assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.eligibility)
   editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
   assertEquals(PrivateInputPhase.DISPOSING,phaseAtEvent) // Native event alone was too early for sidecar deletion.
   assertEquals(PrivateInputPhase.DISPOSED,store.privateInputFacts().last().phase)
  }
  fun sidecar(input:PrivateEditorInput)=privateRoot.resolve("drafts/input-authority-${input.id}.bin")
  suspend fun close(){
   editor.close();engine.shutdown()
   try{store.close()}catch(_:Throwable){held+=opening}
   // Explicit exact-owned Native fixture teardown; cannot upgrade an uncertain App opening.
   if(gate.closeAndJoin() is Outcome.Success)root.toFile().deleteRecursively()else held+=this
  }
 }
 @Test fun phaseAndReceiptFactsWithoutOriginalEventCannotRetireButExactLaterHandoffCan()=runBlocking<Unit>{
  val f=Fixture(false);f.open()
  try{
   val (id,input)=f.prepare();f.dispose(input)
   assertNull(f.store.load(id)!!.save);assertTrue(Files.exists(f.sidecar(input)))
   assertEquals(0,f.store.compactRetiredMetadata().ok())
   assertTrue(Files.exists(f.sidecar(input)))
   assertTrue(f.store.captureInputRetirement(f.engine,checkNotNull(f.event)))
   assertEquals(1,f.store.compactRetiredMetadata().ok());assertFalse(Files.exists(f.sidecar(input)))
   assertNull(f.store.managedInput(input));assertTrue(f.store.inputPreparations().isEmpty())
  }finally{f.close()}
 }
 @Test fun actualOrCopiedCommittedReferenceBlocksUntilNativeDraftClearAcknowledgement()=runBlocking<Unit>{
  val f=Fixture();f.open()
  try{
   val (id,input)=f.prepare();val original=f.store.load(id)!!;f.dispose(input)
   val cleared=f.store.load(id)!!
   f.store.commit(original.copy(save=original.save!!.copy(input=input.copy())))
   assertNull(f.store.managedInput(f.store.load(id)!!.save!!.input))
   assertEquals(0,f.store.compactRetiredMetadata().ok());assertTrue(Files.exists(f.sidecar(input)))
   f.store.commit(cleared);assertEquals(1,f.store.compactRetiredMetadata().ok())
   assertFalse(Files.exists(f.sidecar(input)));assertNull(f.store.inputAuthority(input.id))
  }finally{f.close()}
 }
 @Test fun seventyOriginalEditorDispositionsReclaimOnlyAcknowledgedRowsBeyondSixtyFour()=runBlocking<Unit>{
  val f=Fixture();f.open()
  try{
   repeat(70){
    val (_,input)=f.prepare();f.dispose(input)
    assertTrue(Files.exists(f.sidecar(input)))
   }
   assertEquals(6,f.store.inputPreparations().size) // 65th staging reclaimed 64 actual Native ACKed rows.
   assertEquals(6,f.store.compactRetiredMetadata().ok());assertTrue(f.store.privateInputFacts().isEmpty())
   assertTrue(Files.list(f.privateRoot.resolve("drafts")).use{it.noneMatch{p->p.fileName.toString().startsWith("input-authority-")}})
  }finally{f.close()}
 }
 @Test fun wrapperCloseUncertaintyAfterActualMetadataUnlinkKeepsIndexAndPrimaryWithoutRetry()=runBlocking<Unit>{
  val f=Fixture();f.open()
  try{
   val (_,input)=f.prepare();f.dispose(input);f.failClose=true
   try{f.store.compactRetiredMetadata();fail()}catch(_:java.io.IOException){}
   assertFalse(Files.exists(f.sidecar(input)));assertEquals("HELD",f.opening.snapshot().phase)
   assertTrue(f.opening.snapshot().ownerRetained);assertEquals(1,f.store.inputPreparations().size)
   repeat(2){assertTrue(f.opening.close() is Outcome.Failed)}
   try{f.store.compactRetiredMetadata();fail()}catch(_:IllegalStateException){}
   assertEquals(1,f.store.inputPreparations().size)
  }finally{held+=f;f.close()}
 }
 companion object{private val held=ArrayList<Any>()}
}
