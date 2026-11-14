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

/** Actual native draft store/journal/catalog + controlled host target metadata/IO.
 * This does not prove generic production Local or a remote protocol/Android. */
class GateDraftObservedSaveTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 @Test fun actualEditorPersistsNativeAuthorityBeforeOriginalManagedSaveAndKeepsHistoricalFacts()=exercise(false)
 @Test fun originalNativeDraftAuthorityAcknowledgesExplicitCompletedCopyDisposition()=exercise(true)
 private fun exercise(discard:Boolean)=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-draft-editor-save-")
  val target=Files.writeString(root.resolve("target"),"old text")
  val privateRoot=Files.createDirectory(root.resolve("private"));val gate=PrivateIoGate.open{}
  val member=gate.enrollRoot(privateRoot){};val context=gate.initializeEvidence{}
  val jobMember=member.child("jobs",true){};val draftMember=member.child("drafts",true){}
  val journal=OwnedFileJobJournal.open(jobMember){}
  val disk=DiskBackend();val targetPort=NativeDraftTargetBackend(disk,target).apply{reportAccess=false}
  var nativeLocal:StorageBackend?=null;var genericPrivate=0
  val port=object:StorageBackend by targetPort {
   override fun supportsPrivateOwnedStrictRead()=nativeLocal?.supportsPrivateOwnedStrictRead()==true
   override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit)=checkNotNull(nativeLocal).openReadPrivateOwnedStrict(request,admission,retain)
   override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{
    if(location is Location.Local&&location.navigationPath.value.startsWith(privateRoot.toString()+"/")){genericPrivate++;return Outcome.Failed(Failure(FailureCode.DENIED,"No generic private fixture IO"))}
    return targetPort.inspect(location)
   }
   override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader>{
    if(location is Location.Local&&location.navigationPath.value.startsWith(privateRoot.toString()+"/")){genericPrivate++;return Outcome.Failed(Failure(FailureCode.DENIED,"No generic private fixture read"))}
    return targetPort.openRead(location,expected,offset)
   }
  }
  val engine=DurableJobEngine.openManaged(BackendRegistry(listOf(port)),OwnedJobJournal(journal),journal.managedInputs(context,onSessionReady={actual->
   val routes=LocalPrivateReadRouter.create(gate,context);routes.register(actual);nativeLocal=LocalStorageBackend.configuredPrivateOnly(gate,context,routes)
  }))
  val files=NativeDraftObservedFiles(disk,BackendFileWorkspace(BackendRegistry(listOf(port)),engine)).apply{reportAccess=false}
  val actual=GateDraftStore.open(draftMember){}
  var viewClosed=false
  val view=object:DraftStore by actual {
   override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit)=actual.stageThrough(files,bytes,retain)
   override suspend fun validate(input:PrivateEditorInput)=actual.validateThrough(files,input)
   override fun close(){viewClosed=true} // fixture reference only; actual primary retired below
  }
  val editor=EditorService(files,view)
  var retainedCap:PreparedManagedInput?=null
  var closed=false
  try{
   val row=files.observation(disk.location(target));val id=editor.openObservedDraft(ObservedReadRequest(ObservedPathSource(row.location,PathObservation.from(row)),Instant.EPOCH,1024)).ok()
   editor.edit(id,TextRange(0,3),"new").ok()
   val current=files.observation(disk.location(target));val parent=files.inspect(disk.location(root)).ok()
   val consent=ObservedPathConsent(listOf(ObservedPathSource(current.location,PathObservation.from(current))),ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,ObservedPathLimits(maxBytes=4096))
   val prepared=editor.prepareObservedSave(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,consent).ok()
   assertEquals(PrivateInputPhase.PREPARED,actual.privateInputFacts().single().phase)
   assertTrue(Files.exists(privateRoot.resolve("drafts/input-authority-${actual.privateInputFacts().single().inputId}.bin")))
   editor.submitObservedSave(prepared){request->prepared.submitOriginalInput(files,request)}.ok()
   withTimeout(10000){while(files.managedInputs().ok().single().phase!=ManagedPreparationPhase.FROZEN)delay(2)}
   val completed=editor.reconcileSave(id).ok();assertEquals(SaveState.COMPLETED,completed.save!!.state)
   assertEquals("new text",Files.readString(target));assertEquals(0,genericPrivate)
   val input=completed.save!!.input
   retainedCap=checkNotNull(actual.managedInput(input)) // same actual cap before any close/reopen
   assertNull(actual.managedInput(input.copy()))
   assertEquals(PrivateInputPhase.COMPLETED,actual.privateInputFacts().single().phase)
   if(discard){
    val review=editor.reviewPrivateInputDisposition(input.id).ok()
    assertNull(review.refusal);assertEquals(ManagedDiscardEligibility.VERIFIED_COMPLETED_JOB,review.eligibility)
    val receipt=editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
    assertEquals(input.id,receipt.inputId);assertEquals(PrivateInputPhase.DISPOSED,actual.privateInputFacts().single().phase)
    assertEquals(receipt,editor.reconcilePrivateInputDisposition(input.id).ok())
    assertNull(editor.snapshot(id).ok().save);assertEquals("new text",Files.readString(target));assertEquals(0,genericPrivate)
   }else{
    // Preserve the asserted historical Editor metadata, but explicitly retire the
    // fixture's actual Native bytes through their original Core issuer.
    engine.quiesceWorkAndJoin().ok()
    val review=files.reviewManagedInputDiscard(checkNotNull(retainedCap)).ok()
    assertEquals(ManagedDiscardEligibility.VERIFIED_COMPLETED_JOB,review.facts.eligibility)
    files.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
   }
   editor.close();assertTrue(viewClosed);engine.shutdown();actual.close()
   val reopened=GateDraftStore.open(draftMember){}
   try{
    val restored=reopened.load(id)!!
    if(discard)assertNull(restored.save)else assertEquals(SaveState.COMPLETED,restored.save!!.state)
    assertTrue(reopened.privateInputFacts().single().recovered)
    assertEquals(if(discard)PrivateInputPhase.DISPOSED else PrivateInputPhase.COMPLETED,reopened.privateInputFacts().single().phase)
    assertNull(reopened.managedInput(input)) // no disk facts -> capability conversion
   }finally{reopened.close()}
   gate.closeAndJoin().ok();closed=true;root.toFile().deleteRecursively()
  }finally{
   if(!closed)held.add(listOf(editor,engine,actual,gate,retainedCap))
  }
 }
 companion object{private val held=ArrayList<Any>()}
}
