package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant

class ObservedEditorTest {
 private fun <T> Outcome<T>.ok()=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture failed ${failure.code}")}
 private suspend fun fixture(block:suspend(Path,OwnedReadDiskWorkspace,FileWorkspace)->Unit){
  val root=Files.createTempDirectory("observed-editor-");try{val disk=DiskBackend().apply{weakEvidence=true};val base=BackendFileWorkspace(BackendRegistry(listOf(disk)));block(root,OwnedReadDiskWorkspace(disk,base),base)}finally{root.toFile().deleteRecursively()}
 }
 private suspend fun request(files:OwnedReadDiskWorkspace,path:Path,cap:Long=128):ObservedReadRequest {
  val entry=files.observation(files.disk.location(path));return ObservedReadRequest(ObservedPathSource(entry.location,PathObservation.from(entry)),Instant.EPOCH,cap)
 }
 @Test fun realWeakBytesPersistExactOriginHistoryAndNeverEnableLegacySave()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"café\r\noriginal");val choice=request(files,path);val store=root.resolve("drafts")
  var editor=EditorService(files,FileDraftStore(store));val id=editor.openObservedDraft(choice).ok()
  assertEquals("café\r\noriginal",editor.snapshot(id).ok().text);assertTrue(files.live.isEmpty())
  editor.edit(id,TextRange(0,4),"tea").ok();val first=editor.snapshot(id).ok()
  assertEquals(choice,first.observedOrigin!!.read.request);assertNull(first.source.evidence.objectToken)
  assertEquals(FailureCode.UNSUPPORTED,(editor.save(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK) as Outcome.Failed).failure.code)
  editor.close();editor=EditorService(files,FileDraftStore(store))
  try{val reopened=editor.snapshot(id).ok();assertEquals(first,reopened);assertEquals("café\r\noriginal",editor.undo(id).ok().text);assertEquals(choice,editor.snapshot(id).ok().observedOrigin!!.read.request)}finally{editor.close()}
 }}
 @Test fun unavailableOwnedPortAndZeroCapNeverFallbackOrCreateDraft()=runBlocking{fixture{root,files,base->
  val path=Files.writeString(root.resolve("source"),"abc");val chosen=request(files,path)
  // Explicitly exercise the facade default. The integrated Local backend now implements
  // READ_OWNED, so delegating this method to base would test a different concrete port.
  val unavailable=object:FileWorkspace by base {
   override suspend fun openReadObserved(request:ObservedReadRequest,retain:(OwnedObservedRead)->Unit)=
    super<FileWorkspace>.openReadObserved(request,retain)
  }
  val editor=EditorService(unavailable,FileDraftStore(root.resolve("drafts")))
  try{assertEquals(FailureCode.UNSUPPORTED,(editor.openObservedDraft(chosen) as Outcome.Failed).failure.code);assertTrue(editor.drafts().ok().isEmpty())}finally{editor.close()}
  val observed=EditorService(files,FileDraftStore(root.resolve("zero")))
  try{assertEquals(FailureCode.UNSUPPORTED,(observed.openObservedDraft(chosen.copy(maxObservedBytes=0)) as Outcome.Failed).failure.code);assertEquals(0,files.opens);assertTrue(observed.drafts().ok().isEmpty())}finally{observed.close()}
 }}
 @Test fun exactCapIsPartialAndNeverResetsOrAutomaticallyReopens()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"abc");val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
  try{assertEquals(FailureCode.UNSUPPORTED,(editor.openObservedDraft(request(files,path,3)) as Outcome.Failed).failure.code);assertEquals(1,files.opens);assertTrue(files.live.isEmpty());assertTrue(editor.drafts().ok().isEmpty())
   val id=editor.openObservedDraft(request(files,path,4)).ok();val origin=editor.snapshot(id).ok().observedOrigin!!;assertEquals(3L,origin.read.observedBytes);assertTrue(origin.read.eofObserved);assertEquals(2L,origin.read.readCalls)
  }finally{editor.close()}
 }}
 @Test fun originalFactsChangedBeforeOrDuringActualReadRefuseAndClose()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"abc");val chosen=request(files,path);val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
  try{files.beforeAcquire={Files.writeString(path,"changed original")};assertEquals(FailureCode.CHANGED,(editor.openObservedDraft(chosen) as Outcome.Failed).failure.code);assertTrue(files.live.isEmpty())
   files.beforeAcquire=null;val next=request(files,path);var changed=false;files.beforeRead={if(!changed){changed=true;Files.writeString(path,"changed during actual read with different length")}}
   assertEquals(FailureCode.CHANGED,(editor.openObservedDraft(next) as Outcome.Failed).failure.code);assertTrue(files.live.isEmpty());assertTrue(editor.drafts().ok().isEmpty())
  }finally{editor.close()}
 }}
 @Test fun invalidReadCountStopsImportAndClosesActualChannel()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"abc");files.invalidCount=-2;val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
  try{assertEquals(FailureCode.IO,(editor.openObservedDraft(request(files,path)) as Outcome.Failed).failure.code);assertTrue(files.live.isEmpty());assertTrue(editor.drafts().ok().isEmpty());assertEquals(1,files.opens)}finally{editor.close()}
 }}
 @Test fun cancellationRetainsFailedCloseActualHolderAndRetryNeverReopens()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"abc");val gate=CompletableDeferred<Unit>();files.afterOpen={gate.complete(Unit);awaitCancellation()};files.failClose=true
  val editor=EditorService(files,FileDraftStore(root.resolve("drafts")));val chosen=request(files,path)
  val opening=launch{editor.openObservedDraft(chosen)};gate.await();opening.cancelAndJoin()
  assertEquals(1,files.opens);assertEquals(1,files.live.size);assertTrue(files.live.values.single().channel!!.isOpen)
  val attention=editor.observedReadAttention().single();assertEquals(ObservedReadState.CLOSE_FAILED,attention.reader!!.state)
  assertTrue(editor.drafts().ok().isEmpty());files.failClose=false;editor.retryObservedReadClose(attention.handle).ok()
  assertTrue(editor.observedReadAttention().isEmpty());assertTrue(files.live.isEmpty());assertEquals(1,files.opens);editor.close()
 }}
 @Test fun newlyAvailableTokensNeverPromoteOriginalObservedDraft()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"abc");val chosen=request(files,path);files.beforeRead={files.disk.weakEvidence=false}
  val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
  try{val snap=editor.snapshot(editor.openObservedDraft(chosen).ok()).ok();assertNull(snap.source.evidence.objectToken);assertNotNull(snap.observedOrigin!!.read.after!!.evidence.objectToken);assertNull(snap.observedOrigin.afterOwnRead.expected.evidence.objectToken)
   assertEquals(FailureCode.UNSUPPORTED,(editor.save(snap.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK) as Outcome.Failed).failure.code)
  }finally{editor.close()}
 }}
 @Test fun discardedCommittedDraftRemainsDiscoverableAfterActualStoreReopen()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"retained original bytes");val state=root.resolve("drafts")
  val actual=FileDraftStore(state);val committed=CompletableDeferred<DraftId>()
  val gated=object:DraftStore by actual{override suspend fun commit(record:DraftRecord){actual.commit(record);committed.complete(record.id);awaitCancellation()}}
  val editor=EditorService(files,gated);val chosen=request(files,path)
  val opening=launch{editor.openObservedDraft(chosen)};val id=committed.await();opening.cancelAndJoin();editor.close()
  assertTrue(files.live.isEmpty());val reopened=EditorService(files,FileDraftStore(state))
  try{assertEquals(listOf(id),reopened.drafts().ok());val recovered=reopened.snapshot(id).ok();assertEquals("retained original bytes",recovered.text);assertEquals(chosen,recovered.observedOrigin!!.read.request)}finally{reopened.close()}
 }}
 @Test fun failedCloseRegistryBoundsActualOwnersAndNeverStartsSeventeenthAcquisition()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"abc");val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
  files.failClose=true
  repeat(16){assertEquals(FailureCode.IO,(editor.openObservedDraft(request(files,path)) as Outcome.Failed).failure.code)}
  assertEquals(16,files.opens);assertEquals(16,files.live.size);assertEquals(16,editor.observedReadAttention().size)
  assertEquals(FailureCode.UNSUPPORTED,(editor.openObservedDraft(request(files,path)) as Outcome.Failed).failure.code);assertEquals(16,files.opens)
  try{editor.close();fail("Unsettled channels reported closed")}catch(_:EditorFailure){}
  files.failClose=false
  for(owner in editor.observedReadAttention())editor.retryObservedReadClose(owner.handle).ok()
  assertTrue(files.live.isEmpty());editor.close()
 }}

 @Test fun laterNoOpCloseSuccessCannotEraseStickyUnconfirmedActualChannel()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"abc");val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
  files.failClose=true;assertEquals(FailureCode.IO,(editor.openObservedDraft(request(files,path)) as Outcome.Failed).failure.code)
  val attention=editor.observedReadAttention().single();files.falseCloseSuccess=true
  assertEquals(FailureCode.IO,(editor.retryObservedReadClose(attention.handle) as Outcome.Failed).failure.code)
  assertEquals(attention.handle,editor.observedReadAttention().single().handle);assertTrue(files.live.values.single().channel!!.isOpen)
  files.falseCloseSuccess=false;files.failClose=false;editor.retryObservedReadClose(attention.handle).ok();assertTrue(files.live.isEmpty());editor.close()
 }}

 @Test fun perSaveChoiceCannotDropOriginallyAvailableStrongTokens()=runBlocking{fixture{root,files,base->
  files.disk.weakEvidence=false;val path=Files.writeString(root.resolve("source"),"abc");val chosen=request(files,path)
  val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
  try{val id=editor.openObservedDraft(chosen).ok();val original=editor.snapshot(id).ok().observedOrigin!!.afterOwnRead
   assertNotNull(original.expected.evidence.objectToken)
   val parent=base.inspect(files.disk.location(root)).ok();val weakened=original.copy(expected=original.expected.copy(evidence=original.expected.evidence.copy(objectToken=null,revisionToken=null)))
   val consent=ObservedPathConsent(listOf(weakened),ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH)
   assertEquals(FailureCode.UNSUPPORTED,(editor.prepareObservedSave(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,consent) as Outcome.Failed).failure.code)
   assertTrue(editor.inputPreparationAttention().isEmpty());assertTrue(base.jobs() is Outcome.Failed)
  }finally{editor.close()}
 }}

 @Test fun directServiceShutdownCancelsAndJoinsBlockedActualAcquisitionBeforeTakingMutex()=runBlocking{fixture{root,files,_->
  val path=Files.writeString(root.resolve("source"),"abc");val captured=CompletableDeferred<Unit>();files.afterOpen={captured.complete(Unit);awaitCancellation()}
  val state=root.resolve("drafts");val editor=EditorService(files,FileDraftStore(state));val chosen=request(files,path)
  val opening=launch{editor.openObservedDraft(chosen)};captured.await()
  val queued=async{editor.openObservedDraft(chosen)}
  withTimeout(5000){editor.close();opening.join()}
  assertEquals(FailureCode.IO,(queued.await() as Outcome.Failed).failure.code);assertEquals(1,files.opens)
  assertTrue(opening.isCancelled);assertTrue(files.live.isEmpty());assertTrue(editor.observedReadAttention().isEmpty())
  val reopened=FileDraftStore(state);try{assertTrue(reopened.ids().isEmpty())}finally{reopened.close()}
 }}

}
