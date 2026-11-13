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

/** Actual Native journal/catalog/draft codec/CONTROL retirement, with a controlled
 * real held host target. This is not generic production Local or Android proof. */
class GateDraftStrongSaveTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 @Test fun seventyOriginalStrongSavesRetireOnlyAfterNativeDurableEventAndEditorDisposition()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-draft-strong-save-")
  val target=Files.writeString(root.resolve("target"),"original")
  val privateRoot=Files.createDirectory(root.resolve("private"));val gate=PrivateIoGate.open{}
  val member=gate.enrollRoot(privateRoot){};val context=gate.initializeEvidence{}
  val journal=OwnedFileJobJournal.open(member.child("jobs",true){}){}
  val draftMember=member.child("drafts",true){};val store=GateDraftStore.open(draftMember){}
  val disk=DiskBackend();var native:StorageBackend?=null;var genericPrivate=0
  val port=object:StorageBackend by disk {
   override fun supportsPrivateOwnedStrictRead()=native?.supportsPrivateOwnedStrictRead()==true
   override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit)=checkNotNull(native).openReadPrivateOwnedStrict(request,admission,retain)
   override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{
    if(disk.path(location).startsWith(privateRoot)){genericPrivate++;error("No generic private inspection")}
    return disk.inspect(location)
   }
   override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader>{
    if(disk.path(location).startsWith(privateRoot)){genericPrivate++;error("No generic private reader")}
    return disk.openRead(location,expected,offset)
   }
  }
  val registry=BackendRegistry(listOf(port));lateinit var engine:DurableJobEngine
  var events=0
  engine=DurableJobEngine.openManaged(registry,OwnedJobJournal(journal),journal.managedInputsWithRetirement(context,onSessionReady={session->
   val routes=LocalPrivateReadRouter.create(gate,context);routes.register(session);native=LocalStorageBackend.configuredPrivateOnly(gate,context,routes)
  },onInputRetired={event->
   assertTrue(store.captureInputRetirement(engine,event));events++
   assertTrue(store.privateInputFacts().any{it.phase==PrivateInputPhase.DISPOSING})
  }),JobPolicy(MutationGuarantee.CHECKED),onOwnerOpened={engine=it;store.bindRetirementIssuer(it)})
  val files=BackendFileWorkspace(registry,engine)
  val view=object:DraftStore by store {
   override suspend fun stage(bytes:ByteArray):PrivateEditorInput=error("No naked stage")
   override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit)=store.stageThrough(files,bytes,retain)
   override suspend fun validate(input:PrivateEditorInput)=store.validateThrough(files,input)
   override fun close(){} // Actual primary is retired after Engine auxiliaries.
  }
  val editor=EditorService(files,view)
  try{
   val id=(editor.open(disk.location(target)).ok() as OpenedDocument.Editable).id
   var old="original"
   repeat(70){index->
    val text="strong $index 界🐊"
    editor.edit(id,TextRange(0,old.length),text).ok()
    val admitted=editor.save(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK).ok()
    val actualId=checkNotNull(admitted.save?.jobId)
    val job=withTimeout(10000){while(true){val row=engine.jobs().ok().single{it.id==actualId};if(row.state in setOf(JobState.COMPLETED,JobState.NEEDS_ATTENTION))return@withTimeout row;delay(2)};error("unreachable")}
    assertEquals(JobState.COMPLETED,job.state)
    val completed=editor.reconcileSave(id).ok();val attempt=checkNotNull(completed.save);val input=attempt.input
    assertEquals(SaveState.COMPLETED,attempt.state)
    assertEquals(text,Files.readString(target));assertNull(store.managedInput(input.copy()))
    val review=withTimeout(5000){while(true){val actual=editor.reviewPrivateInputDisposition(input.id).ok();if(actual.refusal==null)return@withTimeout actual;editor.closePrivateInputReview(actual).ok();delay(2)};error("unreachable")}
    assertEquals(ManagedDiscardEligibility.VERIFIED_COMPLETED_JOB,review.eligibility)
    editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
    assertNull(editor.snapshot(id).ok().save)
    // Actual disposed rows remain inspectable until separate CONTROL metadata ACK;
    // they are not failed/open preparation tasks or authority to skip compaction.
    assertTrue(editor.inputPreparationAttention().none{it.phase==EditorInputPhase.ATTENTION||it.phase==EditorInputPhase.PREPARING})
    assertEquals(PrivateInputPhase.DISPOSED,store.privateInputFacts().single{it.inputId==input.id}.phase)
    old=text
   }
   assertEquals(70,events);assertEquals(0,genericPrivate);assertEquals("strong 69 界🐊",Files.readString(target))
   assertTrue(store.compactRetiredMetadata().ok()>0);assertTrue(store.privateInputFacts().isEmpty())
   assertTrue(Files.list(privateRoot.resolve("drafts")).use{paths->paths.noneMatch{it.fileName.toString().startsWith("input-authority-")}})
   editor.close();engine.shutdown();store.close()
   val reopened=GateDraftStore.open(draftMember){}
   try{assertEquals("strong 69 界🐊",reopened.load(id)!!.text);assertTrue(reopened.privateInputFacts().isEmpty())}finally{reopened.close()}
  }finally{editor.close();engine.shutdown();store.close();gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
}
