package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.workspace.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.search.SearchService
import dev.muntedcrocodile.filexplorer.archives.ArchiveLimits
import javax.crypto.SecretKey
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

/** Actual GateDraft persistence + original Native catalog/preparation/disposition,
 * controlled host external-file reader only. No Android/remote/generic-Local proof. */
class RuntimeEditorPreparationFenceTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 @Test fun pendingOriginalEditorContextDeclinesBeforeRuntimeDisableAndRecoveryStillUsesSameService()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-editor-stage-recover-")
  val target=Files.writeString(root.resolve("target"),"old text")
  val privateRoot=Files.createDirectory(root.resolve("private"));val gate=PrivateIoGate.open{}
  val member=gate.enrollRoot(privateRoot){};val context=gate.initializeEvidence{}
  val jobs=member.child("jobs",true){};val drafts=member.child("drafts",true){}
  val journal=OwnedFileJobJournal.open(jobs){};val store=GateDraftStore.open(drafts){}
  val disk=DiskBackend();val targetPort=NativeDraftTargetBackend(disk,target).apply{reportAccess=false}
  var nativeLocal:StorageBackend?=null;var genericPrivate=0
  val port=object:StorageBackend by targetPort {
   override fun supportsPrivateOwnedStrictRead()=nativeLocal?.supportsPrivateOwnedStrictRead()==true
   override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit)=checkNotNull(nativeLocal).openReadPrivateOwnedStrict(request,admission,retain)
   override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{
    if(location is Location.Local&&location.navigationPath.value.startsWith(privateRoot.toString()+"/")){genericPrivate++;return Outcome.Failed(Failure(FailureCode.DENIED,"No generic private fixture metadata"))}
    return targetPort.inspect(location)
   }
   override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader>{
    if(location is Location.Local&&location.navigationPath.value.startsWith(privateRoot.toString()+"/")){genericPrivate++;return Outcome.Failed(Failure(FailureCode.DENIED,"No generic private fixture read"))}
    return targetPort.openRead(location,expected,offset)
   }
  }
  lateinit var engine:DurableJobEngine
  val factory=journal.managedInputsWithRetirement(context,onSessionReady={actual->
   val routes=LocalPrivateReadRouter.create(gate,context);routes.register(actual);nativeLocal=LocalStorageBackend.configuredPrivateOnly(gate,context,routes)
  },onInputRetired={assertTrue(store.captureInputRetirement(engine,it))})
  val registry=BackendRegistry(listOf(port))
  engine=DurableJobEngine.openManaged(registry,OwnedJobJournal(journal),factory,onOwnerOpened={engine=it;store.bindRetirementIssuer(it)})
  val files=NativeDraftObservedFiles(disk,BackendFileWorkspace(registry,engine)).apply{reportAccess=false}
  var lose=true;var productions=0
  val stagingFiles=object:FileWorkspace by files {
   override suspend fun prepareManagedInput(bytes:ByteArray,retain:(ManagedInputPreparation)->Unit):Outcome<PreparedManagedInput>{
    productions++;val result=files.prepareManagedInput(bytes,retain)
    if(lose&&result is Outcome.Success){lose=false;throw CancellationException("Controlled actual SEALED delivery loss")}
    return result
   }
  }
  val view=object:DraftStore by store {
   override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit)=store.stageThrough(stagingFiles,bytes,retain)
   override suspend fun recoverOwnedInput(original:OwnedEditorInput,retain:(PrivateEditorInput)->Unit)=store.recoverThrough(files,original,retain)
   override suspend fun validate(input:PrivateEditorInput)=store.validateThrough(files,input)
   override fun close(){} // Test view only; actual primary closes AFTER original Native actors.
  }
  val editor=EditorService(files,view)
  var savedWorkspace:WorkspaceRecord?=null
  val workspace=WorkspaceController.open(files,object:WorkspaceStore{
   override fun load()=savedWorkspace
   override fun commit(record:WorkspaceRecord){savedWorkspace=record}
   override fun close(){}
  }).ok()
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val connections=(Connections.open(root.resolve("connections"),keys) as ConnectionResult.Success).value
  val archives=RuntimeArchives(files,Files.createDirectory(root.resolve("archives")),ArchiveLimits(),policy=JobPolicy())
  val services=RuntimeServices(files,workspace,editor,SearchService(files),archives,connections,JobPolicy(),{Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"No submitted fixture job"))})
  var closeCalls=0
  val actualRuntime=ApplicationRuntime(services){closeCalls++;editor.close();workspace.shutdown();archives.shutdown();connections.close()}
  val owner=ApplicationRuntimeOwner(RuntimeAssembler{actualRuntime})
  val runtime=owner.open().ok()
  try{
   val row=files.observation(disk.location(target));val id=runtime.withServices{editor.openObservedDraft(ObservedReadRequest(ObservedPathSource(row.location,PathObservation.from(row)),Instant.EPOCH,1024)).ok()}
   runtime.withServices{editor.edit(id,TextRange(0,3),"new 界").ok()};val original=runtime.withServices{editor.snapshot(id).ok()}
   val current=files.observation(disk.location(target));val parent=files.inspect(disk.location(root)).ok()
   val chosen=mutableListOf(ObservedPathSource(current.location,PathObservation.from(current)))
   val consent=ObservedPathConsent(chosen,ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,ObservedPathLimits(maxBytes=4096))
   try{runtime.withServices{editor.prepareObservedSave(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,consent)};fail("Lost original staging delivery") }catch(_:CancellationException){}
   chosen.clear() // Original service context must retain its actual frozen user choice.
   val owned=runtime.withServices{editor.inputPreparationAttention(id).single()};assertEquals(EditorInputPhase.ATTENTION,owned.phase)
   val declined=owner.shutdown()
   assertTrue("Original unqualified editor context must decline BEFORE runtime disable/close",declined is Outcome.Failed)
   assertEquals(FailureCode.CONFLICT,(declined as Outcome.Failed).failure.code)
   assertEquals(RuntimePhase.OPEN,owner.state.value.phase);assertSame(runtime,owner.currentRuntime().ok());assertEquals(0,closeCalls)
   val facts=runtime.withServices{editor.recoverInputPreparation(owned.id).ok()}
   assertEquals(PrivateInputPhase.PREPARED,facts.phase);assertEquals(1,productions)
   assertEquals(original,editor.snapshot(id).ok());assertNull(editor.snapshot(id).ok().save);assertTrue(editor.preparedObservedSaves().isEmpty())
   assertTrue(engine.jobs().ok().isEmpty());assertEquals("old text",Files.readString(target));assertEquals(1,files.opens);assertEquals(0,genericPrivate)
   val authority=checkNotNull(store.inputAuthority(facts.inputId));val sidecar=privateRoot.resolve("drafts/input-authority-${facts.inputId}.bin")
   assertTrue(Files.exists(sidecar));assertEquals(facts,DraftPersistenceCodec.inputAuthorityFacts(authority,false))
   val review=editor.reviewPrivateInputDisposition(facts.inputId).ok();assertTrue(review.neverInvokedByThisService);assertNull(review.refusal)
   assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.eligibility)
   editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
   assertEquals(PrivateInputPhase.DISPOSED,store.privateInputFacts().single().phase)
   assertEquals(original,editor.snapshot(id).ok());assertEquals("old text",Files.readString(target));assertEquals(0,genericPrivate)
   assertTrue(editor.inputPreparationAttention(id).isEmpty());assertTrue(Files.exists(sidecar))
   assertEquals(1,store.compactRetiredMetadata().ok());assertFalse(Files.exists(sidecar));assertTrue(store.inputPreparations().isEmpty())
   owner.shutdown().ok();assertEquals(1,closeCalls);assertEquals(RuntimePhase.CLOSED,owner.state.value.phase)
  }finally{
   owner.shutdown();editor.close();engine.shutdown();store.close();gate.closeAndJoin().ok();root.toFile().deleteRecursively()
  }
 }
}
