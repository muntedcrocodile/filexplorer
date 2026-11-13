package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant

class ObservedSaveTest {
 private fun <T> Outcome<T>.ok()=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture failed ${failure.code}")}
 private inner class Fixture {
  val root=Files.createTempDirectory("observed-save-");val target=Files.writeString(root.resolve("source"),"old café\r\n")
  val disk=DiskBackend();val port=ObservedSaveDiskBackend(disk,target);val registry=BackendRegistry(listOf(port))
  lateinit var engine:DurableJobEngine;lateinit var files:OwnedReadDiskWorkspace;lateinit var editor:EditorService;var id:DraftId by kotlin.properties.Delegates.notNull()
  suspend fun start(){engine=DurableJobEngine.open(registry,FileJobJournal(root.resolve("jobs")),JobPolicy())
   files=OwnedReadDiskWorkspace(disk,BackendFileWorkspace(registry,engine));editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
   val e=files.observation(disk.location(target));id=editor.openObservedDraft(ObservedReadRequest(ObservedPathSource(e.location,PathObservation.from(e)),Instant.EPOCH,1024)).ok()
  }
  suspend fun consent():ObservedPathConsent {
   val e=files.observation(disk.location(target));val parent=files.inspect(disk.location(root)).ok()
   return ObservedPathConsent(listOf(ObservedPathSource(e.location,PathObservation.from(e))),ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,ObservedPathLimits(maxBytes=4096))
  }
  suspend fun settle():EditorSnapshot=withTimeout(10000){var s:EditorSnapshot;do{delay(5);s=editor.reconcileSave(id).ok()}while(s.save!!.state !in setOf(SaveState.COMPLETED,SaveState.NEEDS_ATTENTION));s}
 }
 private suspend fun fixture(block:suspend(Fixture)->Unit){val f=Fixture();try{f.start();block(f)}finally{f.editor.close();f.engine.shutdown();f.root.toFile().deleteRecursively()}}
 @Test fun realPreparedInputAndDefaultPolicyJobPublishExactBytesRetainRecoveryInputAndReopen()=runBlocking{fixture{f->
  f.editor.edit(f.id,TextRange(0,3),"new").ok();val original=f.editor.snapshot(f.id).ok().observedOrigin!!.read
  val chosen=f.consent();val prepared=f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,chosen).ok()
  assertTrue(f.files.jobs().ok().isEmpty());assertEquals(0,f.port.writes);assertEquals("old café\r\n".toByteArray().size.toLong(),Files.size(f.target));assertNotNull(prepared.inputSource.expected.objectToken)
  assertEquals(chosen,prepared.request.observedPath);assertFalse(prepared.request.requireAtomic)
  val input=Paths.get((prepared.inputSource.location as Location.Local).navigationPath.value);assertArrayEquals("new café\r\n".toByteArray(),Files.readAllBytes(input))
  var capture:JobAdmissionAttempt?=null
  val submitted=f.editor.submitObservedSave(prepared){request->withContext(JobAdmissionCapture(attempted={capture=it}){}){f.files.submit(request)}}.ok()
  assertNotNull("Actual submission must have reached a durable attempt",capture);val actual=f.engine.inspectAdmissionAttempt(capture!!).ok();assertEquals(submitted.save!!.jobId,actual.committedJob)
  val completed=f.settle();assertEquals(SaveState.COMPLETED,completed.save!!.state);assertFalse(completed.dirty);assertEquals("new café\r\n",Files.readString(f.target));assertTrue(Files.exists(input))
  assertEquals(original,completed.observedOrigin!!.read);assertNull(completed.source.evidence.objectToken);assertNotNull(completed.observedOrigin.operative)
  val job=f.files.jobs().ok().single();assertEquals(sha("new café\r\n".toByteArray()),job.items.single().checkpoint!!.verification!!.digest)
  f.editor.close();f.editor=EditorService(f.files,FileDraftStore(f.root.resolve("drafts")));assertEquals(completed,f.editor.snapshot(f.id).ok())
 }}
 @Test fun separateAtomicChoiceStaleOriginalAndInsufficientReadbackCapRefuseBeforePrivateStage()=runBlocking{fixture{f->
  val choice=f.consent()
  assertEquals(FailureCode.UNSUPPORTED,(f.editor.prepareObservedSave(f.id,SavePolicy.REQUIRE_ATOMIC,choice) as Outcome.Failed).failure.code)
  assertEquals(FailureCode.UNSUPPORTED,(f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,choice.copy(limits=choice.limits.copy(maxBytes=1))) as Outcome.Failed).failure.code)
  Files.writeString(f.target,"different occupant bytes")
  assertEquals(FailureCode.CHANGED,(f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent()) as Outcome.Failed).failure.code)
  assertTrue(f.editor.inputPreparationAttention().isEmpty());assertTrue(f.files.jobs().ok().isEmpty());assertEquals(0,f.port.writes)
 }}
 @Test fun newerDraftEditsSurviveActualSaveJobAndImmutableInputIsNeverTruncated()=runBlocking{fixture{f->
  val writing=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();f.port.beforeWrite={writing.complete(Unit);release.await()}
  f.editor.edit(f.id,TextRange(0,3),"save").ok();val prepared=f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent()).ok()
  f.editor.submitObservedSave(prepared){f.files.submit(it)}.ok();writing.await();f.editor.edit(f.id,TextRange(0,4),"newer").ok();release.complete(Unit)
  val complete=f.settle();assertTrue(complete.dirty);assertEquals("newer café\r\n",complete.text);assertEquals("save café\r\n",Files.readString(f.target));assertArrayEquals("save café\r\n".toByteArray(),Files.readAllBytes(Paths.get((prepared.inputSource.location as Location.Local).navigationPath.value)))
 }}
 @Test fun cancelledAdmissionReplyNeedsActualWitnessAndCannotReplayOrReleaseInput()=runBlocking{fixture{f->
  val prepared=f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent()).ok();val committed=CompletableDeferred<JobAdmissionAttempt>()
  val submit=launch{f.editor.submitObservedSave(prepared){request->var capture:JobAdmissionAttempt?=null
   withContext(JobAdmissionCapture(attempted={capture=it}){}){f.files.submit(request)}.ok();committed.complete(capture!!);awaitCancellation()}}
  val actual=committed.await();submit.cancelAndJoin();val unknown=f.editor.reconcileSave(f.id).ok();assertEquals(SaveState.NEEDS_ATTENTION,unknown.save!!.state);assertNull(unknown.save.jobId)
  var replay=false;assertEquals(FailureCode.AMBIGUOUS_OUTCOME,(f.editor.submitObservedSave(prepared){replay=true;f.files.submit(it)} as Outcome.Failed).failure.code);assertFalse(replay)
  val id=f.engine.inspectAdmissionAttempt(actual).ok().committedJob!!;f.editor.confirmObservedAdmission(prepared,id).ok();assertEquals(SaveState.COMPLETED,f.settle().save!!.state)
  assertTrue(Files.exists(Paths.get((prepared.inputSource.location as Location.Local).navigationPath.value)))
 }}
 @Test fun corruptedPublishedBytesNeverBecomeSavedAndRecoveryInputRemains()=runBlocking{fixture{f->
  f.editor.edit(f.id,TextRange(0,3),"new").ok();val prepared=f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent()).ok();f.port.afterFinish={Files.writeString(f.target,"corrupted actual output")}
  f.editor.submitObservedSave(prepared){f.files.submit(it)}.ok();val result=f.settle();assertEquals(SaveState.NEEDS_ATTENTION,result.save!!.state);assertTrue(result.dirty)
  assertArrayEquals("new café\r\n".toByteArray(),Files.readAllBytes(Paths.get((prepared.inputSource.location as Location.Local).navigationPath.value)))
 }}
 @Test fun cancelledPreparedReturnKeepsExactCommittedOwnerAndNeverSubmits()=runBlocking{fixture{f->
  f.editor.close();val actual=FileDraftStore(f.root.resolve("drafts"));val committed=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  val gated=object:DraftStore by actual{override suspend fun commit(record:DraftRecord){actual.commit(record);if(record.save?.state==SaveState.PREPARED){committed.complete(Unit);release.await()}}}
  f.editor=EditorService(f.files,gated);val consent=f.consent()
  val preparation=async{f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,consent)}
  committed.await();preparation.cancel();release.complete(Unit)
  try{preparation.await();fail("Cancelled preparation delivered")}catch(_:CancellationException){}
  val retained=f.editor.preparedObservedSaves().single();assertEquals(consent,retained.request.observedPath);assertTrue(Files.exists(Paths.get((retained.inputSource.location as Location.Local).navigationPath.value)))
  assertTrue(f.files.jobs().ok().isEmpty());assertEquals(SaveState.PREPARED,f.editor.snapshot(f.id).ok().save!!.state)
  f.editor.close();f.editor=EditorService(f.files,FileDraftStore(f.root.resolve("drafts")));val restored=f.editor.snapshot(f.id).ok()
  assertEquals(consent,restored.save!!.observedAuthorization!!.consent);assertEquals(SaveState.PREPARED,restored.save.state);assertTrue(f.files.jobs().ok().isEmpty())
 }}
 @Test fun failedPrivateCommitRetainsActualInputAttentionWithoutUserEffect()=runBlocking{fixture{f->
  f.editor.close();val actual=FileDraftStore(f.root.resolve("drafts"))
  val failing=object:DraftStore by actual{override suspend fun commit(record:DraftRecord){if(record.save?.state==SaveState.PREPARED)throw java.io.IOException("Controlled private commit failure");actual.commit(record)}}
  f.editor=EditorService(f.files,failing)
  assertEquals(FailureCode.IO,(f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent()) as Outcome.Failed).failure.code)
  val attention=f.editor.inputPreparationAttention().single();assertEquals(EditorInputPhase.ATTENTION,attention.phase);assertNotNull(attention.failure)
  val input=attention.input!!;assertTrue(Files.exists(Paths.get((input.location as Location.Local).navigationPath.value)));assertTrue(f.files.jobs().ok().isEmpty());assertEquals(0,f.port.writes)
  val held=f.editor
  try{held.close();fail("Unknown editor commit retired")}catch(error:EditorFailure){assertEquals(FailureCode.CONFLICT,error.failure.code)}
  // The controlled fault was outside this concrete legacy store. Separately
  // close its actual primary; the original logical Editor remains held.
  actual.close()
  f.editor=EditorService(f.files,FileDraftStore(f.root.resolve("drafts")));assertTrue(f.editor.inputPreparationAttention().single().recovered);assertNull(f.editor.snapshot(f.id).ok().save)
 }}
 @Test fun callerConsentListMutationAfterActualStageCannotChangePreparedAuthority()=runBlocking{fixture{f->
  f.editor.close();val actual=FileDraftStore(f.root.resolve("drafts"));val staged=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  val gated=object:DraftStore by actual{override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit):PrivateEditorInput{val input=actual.stageOwned(bytes,retain);staged.complete(Unit);release.await();return input}}
  f.editor=EditorService(f.files,gated);val chosen=f.consent();val mutable=chosen.sources.toMutableList();val call=async{f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,chosen.copy(sources=mutable))}
  staged.await();mutable.clear();release.complete(Unit);val prepared=call.await().ok();assertEquals(chosen,prepared.request.observedPath);assertTrue(f.files.jobs().ok().isEmpty())
 }}

 @Test fun actualJournalReopenNeverInfersLostInvocationFromUniqueMatchingRequest()=runBlocking{fixture{f->
  f.editor.edit(f.id,TextRange(0,3),"new").ok();val prepared=f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent()).ok()
  val admitted=CompletableDeferred<JobId>();val submitting=launch{f.editor.submitObservedSave(prepared){request->val actual=f.files.submit(request).ok();admitted.complete(actual);awaitCancellation()}}
  val actual=admitted.await();submitting.cancelAndJoin()
  withTimeout(10000){while(f.files.jobs().ok().single().state!=JobState.COMPLETED)delay(5)}
  f.editor.close();f.engine.shutdown();f.engine=DurableJobEngine.open(f.registry,FileJobJournal(f.root.resolve("jobs")),JobPolicy())
  f.files=OwnedReadDiskWorkspace(f.disk,BackendFileWorkspace(f.registry,f.engine));f.editor=EditorService(f.files,FileDraftStore(f.root.resolve("drafts")))
  val restored=f.editor.reconcileSave(f.id).ok();assertEquals(SaveState.NEEDS_ATTENTION,restored.save!!.state);assertNull(restored.save.jobId);assertTrue(restored.dirty)
  assertEquals(actual,f.files.jobs().ok().single().id);assertEquals(prepared.request,f.files.jobs().ok().single().request)
  assertEquals(FailureCode.CHANGED,(f.editor.confirmObservedAdmission(prepared,actual) as Outcome.Failed).failure.code)
  assertTrue(Files.exists(Paths.get((prepared.inputSource.location as Location.Local).navigationPath.value)))
 }}

 @Test fun completedActualWriteWithLostRevisionCannotWeakenTheNextSaveBaseline()=runBlocking{fixture{f->
  f.editor.close();f.port.retainTargetEvidence=true
  f.editor=EditorService(f.files,FileDraftStore(f.root.resolve("drafts")))
  val chosen=f.files.observation(f.disk.location(f.target))
  f.id=f.editor.openObservedDraft(ObservedReadRequest(ObservedPathSource(chosen.location,PathObservation.from(chosen)),Instant.EPOCH,1024)).ok()
  val original=f.editor.snapshot(f.id).ok().observedOrigin!!.read
  assertNotNull(original.request.source.expected.evidence.revisionToken)
  f.editor.edit(f.id,TextRange(0,3),"new").ok()
  val prepared=f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent()).ok()
  f.port.dropResultRevision=true
  f.editor.submitObservedSave(prepared){f.files.submit(it)}.ok()
  val result=f.settle();val actualJob=f.files.jobs().ok().single()
  assertEquals(JobState.COMPLETED,actualJob.state);assertEquals("new café\r\n",Files.readString(f.target))
  assertEquals(SaveState.NEEDS_ATTENTION,result.save!!.state);assertTrue(result.dirty)
  assertEquals(original,result.observedOrigin!!.read);assertNull(result.observedOrigin.operative)
  assertTrue(Files.exists(Paths.get((prepared.inputSource.location as Location.Local).navigationPath.value)))
  f.editor.close();f.editor=EditorService(f.files,FileDraftStore(f.root.resolve("drafts")))
  assertEquals(result,f.editor.snapshot(f.id).ok());assertEquals(1,f.files.jobs().ok().size)
 }}

}
