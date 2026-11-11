package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import dev.muntedcrocodile.filexplorer.connections.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import javax.crypto.SecretKey

class EditorScreenModelTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture failed ${failure.code}: ${failure.message}")}
 private inner class Fixture{
  val root=Files.createTempDirectory("native-editor-model-");val user=Files.createDirectory(root.resolve("files"));val disk=DiskBackend()
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No implicit crypto");override fun existing(id:String):SecretKey=error("No implicit crypto")}
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({root.resolve("private")},{listOf(disk)},{FileJobJournal(it.resolve("host"))},keys))
  val model=EditorScreenModel(owner);lateinit var runtime:ApplicationRuntime;var limits=EditorLimits(1024*1024,1024*1024)
  suspend fun start(policy:MutationGuarantee=MutationGuarantee.CHECKED){runtime=owner.open(RuntimeConfiguration(jobs=JobPolicy(policy),editor=limits)).ok()}
  suspend fun source(text:String,name:String="source")=source(text.toByteArray(),name)
  suspend fun source(bytes:ByteArray,name:String="source"):SourceObject{val path=Files.write(user.resolve(name),bytes);return disk.inspect(disk.location(path)).ok().let{SourceObject(it.location,it.evidence)}}
  suspend fun open(source:SourceObject,view:Long=1048576)=model.prepareOpen(source,EditorReadConsent(limits.editingBytes.toLong()+1,view)).ok()
  fun state(h:EditorDocumentHandle)=model.documents.value.getValue(h)
  suspend fun edit(h:EditorDocumentHandle,text:String){val w=state(h).window;assertTrue(model.dispatch(EditorAction.Edit(h,w.lease,w.sequence+1,w.text,text,text.length,w.start)));model.awaitIdle()}
  suspend fun until(h:EditorDocumentHandle,predicate:(EditorDocumentState)->Boolean):EditorDocumentState=withTimeout(10000){model.documents.first{it[h]?.let(predicate)==true}.getValue(h)}
  suspend fun close(){model.shutdown();owner.shutdown().ok();root.toFile().deleteRecursively()}
 }
 private suspend fun fixture(block:suspend(Fixture)->Unit){val f=Fixture();try{withTimeout(20000){f.start();block(f)}}finally{f.close()}}
 @Test fun exactSourceAndDualConsentFailBeforeReadsWithoutStagingOrPromotion()=runBlocking{fixture{f->
  val source=f.source("original");var reads=0;f.disk.beforeRead={_,_->reads++}
  assertEquals(FailureCode.UNSUPPORTED,(f.model.prepareOpen(source,EditorReadConsent(1,1000)) as Outcome.Failed).failure.code);assertEquals(0,reads)
  Files.writeString(f.disk.path(source.location),"changed")
  assertEquals(FailureCode.CHANGED,(f.model.prepareOpen(source,EditorReadConsent(f.limits.editingBytes+1L,1000)) as Outcome.Failed).failure.code);assertEquals(0,reads)
  assertTrue(f.model.documents.value.isEmpty());assertTrue(f.runtime.withServices{editor.drafts().ok()}.isEmpty())
 }}
 @Test fun orderedImeBurstCommitsExactUnicodeAndStaleLeaseKeepsRejectedNativeBuffer()=runBlocking{fixture{f->
  val h=f.open(f.source("a"));val lease=f.state(h).window.lease
  val values=listOf("a","aβ","aβ😀","aβ😀\r\nnext")
  for(i in 1..3)assertTrue(f.model.dispatch(EditorAction.Edit(h,lease,i.toLong(),values[i-1],values[i],values[i].length)))
  f.model.awaitIdle();assertEquals(values.last(),f.state(h).window.text);assertEquals(3L,f.state(h).window.sequence)
  val draft=f.state(h).draft!!;assertEquals(values.last(),f.runtime.withServices{editor.snapshot(draft).ok().text})
  f.model.dispatch(EditorAction.WindowAt(h,0));f.model.awaitIdle()
  f.model.dispatch(EditorAction.Edit(h,lease,4,values.last(),"stale replacement",1));f.model.awaitIdle()
  assertEquals(FailureCode.CHANGED,f.state(h).failure?.code);assertEquals("stale replacement",f.state(h).rejectedBuffer)
  assertEquals(values.last(),f.runtime.withServices{editor.snapshot(draft).ok().text})
 }}
 @Test fun cancelledCallerCannotDiscardPreparedActualDraftHandle()=runBlocking{fixture{f->
  val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();f.disk.beforeRead={_,_->entered.complete(Unit);release.await()}
  val source=f.source("owned requested bytes");val caller=launch{f.open(source)};entered.await();caller.cancelAndJoin();release.complete(Unit)
  val state=withTimeout(5000){f.model.documents.first{it.isNotEmpty()}.values.single()};f.until(state.handle){!it.busy}
  assertNotNull(state.draft);assertEquals(source.expected,state.source.evidence);assertEquals("owned requested bytes",f.state(state.handle).window.text)
 }}
 @Test fun privateDraftUndoRedoFormatAndSelectionRestoreWithoutSaveReplay()=runBlocking{fixture{f->
  val h=f.open(f.source("one\r\ntwo\n"));f.edit(h,"ONE\r\ntwo\n")
  f.model.dispatch(EditorAction.Newlines(h,Newline.CRLF));f.model.dispatch(EditorAction.Format(h,TextFormat("UTF-16LE",ByteOrderMark.UTF16_LE)));f.model.awaitIdle()
  val id=f.state(h).draft!!;f.model.close(h);f.owner.shutdown().ok();f.runtime=f.owner.open().ok()
  val restored=f.model.restoreDraft(id).ok();assertEquals("ONE\r\ntwo\r\n",f.state(restored).window.text);assertEquals(ByteOrderMark.UTF16_LE,f.state(restored).format?.bom)
  f.model.dispatch(EditorAction.Undo(restored));f.model.awaitIdle();assertEquals(ByteOrderMark.NONE,f.state(restored).format?.bom)
  f.model.dispatch(EditorAction.Redo(restored));f.model.awaitIdle();assertEquals(ByteOrderMark.UTF16_LE,f.state(restored).format?.bom)
  assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
 }}
 @Test fun boundedWindowOffsetsLinesAndSurrogatesNavigateWithoutTruncatingDraft()=runBlocking{fixture{f->
  val text="x".repeat(65535)+"😀\r\nlast";val h=f.open(f.source(text));assertEquals(65535,f.state(h).window.text.length)
  f.model.dispatch(EditorAction.WindowAt(h,65536));f.model.awaitIdle();assertEquals(65535L,f.state(h).window.start);assertTrue(f.state(h).window.text.startsWith("😀"))
  f.model.dispatch(EditorAction.GoToLine(h,2));f.model.awaitIdle();assertEquals("last",f.state(h).window.text);assertEquals(2L,f.state(h).window.firstLine)
  assertEquals(text,f.runtime.withServices{editor.snapshot(f.state(h).draft!!).ok().text})
 }}
 @Test fun literalAndExplicitNonexhaustiveRegexUseRealRevisionBoundedService()=runBlocking{fixture{f->
  val text="x".repeat(8191)+"ab alpha";val h=f.open(f.source(text))
  f.model.dispatch(EditorAction.Find(h,FindQuery.BoundedRegex("ab",RegexScope.EXPLICIT_FIXED_WINDOWS)));f.model.awaitIdle()
  assertEquals(FindScope.FIXED_WINDOWS,f.state(h).find!!.scope);assertFalse(f.state(h).find!!.documentExhaustive);assertTrue(f.state(h).find!!.ranges.isEmpty())
  f.model.dispatch(EditorAction.Find(h,FindQuery.Literal("ab")));f.model.awaitIdle();assertTrue(f.state(h).find!!.documentExhaustive);assertEquals(1,f.state(h).find!!.ranges.size)
  f.model.dispatch(EditorAction.Replace(h,"AB",f.state(h).find!!));f.model.awaitIdle();assertTrue(f.state(h).window.text.contains("AB alpha"))
 }}
 @Test fun atomicRefusalDoesNotStageOrChooseCheckedAndActualSavePreservesNewerEdits()=runBlocking{fixture{f->
  val source=f.source("original");val h=f.open(source);f.edit(h,"first save")
  f.model.dispatch(EditorAction.Save(h));f.model.awaitIdle();assertEquals(FailureCode.UNSUPPORTED,f.state(h).failure?.code);assertNull(f.state(h).save);assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
  val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  f.disk.beforeRead={location,offset->if((location as? Location.Local)?.navigationPath?.value?.contains("/drafts/input-")==true&&offset==0L){entered.complete(Unit);release.await()}}
  f.model.dispatch(EditorAction.Save(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK));f.model.awaitIdle();entered.await()
  f.edit(h,"first save + newer draft");release.complete(Unit)
  val final=f.until(h){it.save?.state==SaveState.COMPLETED};assertTrue(final.dirty);assertEquals("first save + newer draft",final.window.text)
  assertEquals("first save",Files.readString(f.disk.path(source.location)));assertEquals(JobState.COMPLETED,f.runtime.withServices{files.jobs().ok().single().state})
 }}
 @Test fun explicitWeakerSaveStillRefusesUnderOriginalConditionalPolicy()=runBlocking{
  val f=Fixture();try{f.start(MutationGuarantee.CONDITIONAL);val source=f.source("original");val h=f.open(source);f.edit(h,"draft")
   f.model.dispatch(EditorAction.Save(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK));f.model.awaitIdle();val final=f.until(h){it.save?.state==SaveState.NEEDS_ATTENTION}
   assertTrue(final.dirty);assertEquals("draft",final.window.text);assertEquals("original",Files.readString(f.disk.path(source.location)))
   assertEquals(MutationGuarantee.CONDITIONAL,f.owner.state.value.configuration!!.jobs.mutationGuarantee)
  }finally{f.close()}
 }
 @Test fun actualPostPublicationFailureRetainsDraftAndDoesNotResubmit()=runBlocking{fixture{f->
  val source=f.source("original");val h=f.open(source);f.edit(h,"attempted bytes");f.disk.afterPublish={throw java.io.IOException("Owned after-publication failure")}
  f.model.dispatch(EditorAction.Save(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK));f.model.awaitIdle();val attention=f.until(h){it.save?.state==SaveState.NEEDS_ATTENTION}
  assertTrue(attention.dirty);assertNotNull(attention.save?.input);val before=f.runtime.withServices{files.jobs().ok().size}
  f.model.dispatch(EditorAction.Save(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK));f.model.awaitIdle();assertEquals(FailureCode.AMBIGUOUS_OUTCOME,f.state(h).failure?.code)
  assertEquals(before,f.runtime.withServices{files.jobs().ok().size});assertEquals("attempted bytes",f.state(h).window.text)
 }}
 @Test fun actualViewerBackpressureCapsContentAndDoesNotReuseAfterRuntimeReplacement()=runBlocking{
  val f=Fixture();try{f.limits=EditorLimits(8,0);f.start();val source=f.source("a".repeat(200000));var reads=0;var closes=0
   f.disk.beforeRead={_,_->reads++};f.disk.afterReadClose={closes++};val h=f.open(source,70000);f.until(h){it.pageReady}
   val count=reads;repeat(100){yield()};assertEquals(count,reads);assertTrue(f.state(h).viewerBytes<=65536+8192)
   f.model.dispatch(EditorAction.NextPage(h));val limited=f.until(h){it.failure!=null};assertEquals(70000L,limited.viewerBytes);assertFalse(limited.eof);assertEquals(FailureCode.UNSUPPORTED,limited.failure?.code);assertEquals(1,closes)
   val second=f.open(source);f.until(second){it.pageReady};f.owner.shutdown().ok();f.until(second){it.closed};val stopped=reads
   f.runtime=f.owner.open(RuntimeConfiguration(editor=f.limits)).ok();f.model.dispatch(EditorAction.NextPage(second));f.model.awaitIdle();assertEquals(stopped,reads)
   assertTrue(f.state(second).closed)
  }finally{f.close()}
 }
 @Test fun binaryViewerIsReadOnlyAndNativePageBudgetNeverBecomesEofProof()=runBlocking{fixture{f->
  val source=f.source("%PDF-1.4\n"+"x".repeat(100));val h=f.open(source,50);f.until(h){it.pageReady};assertEquals(EditorMode.HEX_VIEWER,f.state(h).mode);assertEquals(50L,f.state(h).viewerBytes)
  f.model.dispatch(EditorAction.Save(h));f.model.awaitIdle();assertEquals(FailureCode.UNSUPPORTED,f.state(h).failure?.code);assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
  f.model.dispatch(EditorAction.NextPage(h));f.until(h){!it.pageReady};assertFalse(f.state(h).eof)
 }}
 @Test fun boundedSimultaneousHandlesAllowMoreThanLifetimeCapAfterExplicitClose()=runBlocking{fixture{f->
  val source=f.source("text");val ids=(1..4).map{f.open(source)}
  assertEquals(FailureCode.UNSUPPORTED,(f.model.prepareOpen(source,EditorReadConsent(f.limits.editingBytes+1L,100)) as Outcome.Failed).failure.code)
  f.model.close(ids.first());val replacement=f.open(source);assertEquals(4,f.model.documents.value.size);assertFalse(ids.first()==replacement)
 }}
 @Test fun aSecondActualSaveObservesItsNewJobRatherThanPreviousObserver()=runBlocking{fixture{f->
  val source=f.source("initial");val h=f.open(source);f.edit(h,"first")
  f.model.dispatch(EditorAction.Save(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK));f.model.awaitIdle();val first=f.until(h){it.save?.state==SaveState.COMPLETED}.save!!.jobId
  f.edit(h,"second");f.model.dispatch(EditorAction.Save(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK));f.model.awaitIdle()
  val second=f.until(h){it.save?.state==SaveState.COMPLETED&&it.save.jobId!=first}
  assertFalse(first==second.save!!.jobId);assertEquals("second",Files.readString(f.disk.path(source.location)));assertEquals(2,f.runtime.withServices{files.jobs().ok().size})
 }}

 @Test fun explicitScreenShutdownJoinsInFlightAcquisitionAndClosesActualReader()=runBlocking{fixture{f->
  val source=f.source("blocked read");val entered=CompletableDeferred<Unit>();var closed=0
  f.disk.beforeRead={_,_->entered.complete(Unit);awaitCancellation()};f.disk.afterReadClose={closed++}
  val pending=async{f.model.prepareOpen(source,EditorReadConsent(f.limits.editingBytes+1L,100))}
  entered.await();f.model.shutdown();assertTrue(pending.await() is Outcome.Failed);assertEquals(1,closed);assertTrue(f.model.documents.value.isEmpty())
  assertTrue(f.runtime.withServices{editor.drafts().ok()}.isEmpty())
 }}
 @Test fun weakObservationNeverBecomesEditableOrImplicitExpectedNullRead()=runBlocking{fixture{f->
  f.disk.weakEvidence=true;val source=f.source("weak observed bytes");val h=f.open(source)
  val state=f.state(h);assertNull(state.draft);assertNull(state.source.evidence.objectToken);assertEquals(source.expected,state.source.evidence);assertFalse(state.mode==EditorMode.EDITABLE)
  // prepareOpen publishes custody before its independently running viewer finishes. Wait
  // for that real strict-read refusal before asserting a later Save action's own result.
  val refused=f.until(h){!it.busy};assertEquals(0L,refused.viewerBytes);assertFalse(refused.eof)
  assertEquals(FailureCode.IO,refused.failure?.code)
  f.model.dispatch(EditorAction.Save(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK));f.model.awaitIdle()
  assertEquals(FailureCode.UNSUPPORTED,f.state(h).failure?.code);assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
 }}

 @Test fun olderAcknowledgementsCannotEraseLatestRejectedNativeBufferAndExplicitRetryUsesOriginalWindow()=runBlocking{fixture{f->
  val h=f.open(f.source("a"));val lease=f.state(h).window.lease
  val blocked=f.source("actual read gate","blocking");val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  f.disk.beforeRead={location,_->if(location==blocked.location){entered.complete(Unit);release.await()}}
  val holder=launch{f.runtime.withServices{editor.open(blocked).ok()}};entered.await()
  var dropped=0
  for(i in 1..40){if(!f.model.dispatch(EditorAction.Edit(h,lease,i.toLong(),"a"+"x".repeat(i-1),"a"+"x".repeat(i),i+1)))dropped++}
  assertTrue(dropped>0);release.complete(Unit);holder.join();f.model.awaitIdle()
  val pending=f.state(h).rejectedEdit!!;assertEquals(40L,pending.sequence);assertEquals("a"+"x".repeat(40),pending.after);assertEquals(pending.after,f.state(h).rejectedBuffer)
  assertTrue(f.state(h).window.sequence<40)
  f.model.dispatch(EditorAction.Save(h));f.model.awaitIdle();assertEquals(FailureCode.AMBIGUOUS_OUTCOME,f.state(h).failure?.code)
  f.model.dispatch(EditorAction.RetryRejected(h,pending.lease,pending.sequence));f.model.awaitIdle()
  assertNull(f.state(h).rejectedBuffer);assertEquals("a"+"x".repeat(40),f.state(h).window.text)
 }}

 @Test fun capturedFindResultsCannotBeReplacedByNewQueryBeforeAsyncReplacement()=runBlocking{fixture{f->
  val h=f.open(f.source("alpha beta"));f.model.dispatch(EditorAction.Find(h,FindQuery.Literal("alpha")));f.model.awaitIdle();val captured=f.state(h).find!!
  f.model.dispatch(EditorAction.Find(h,FindQuery.Literal("beta")));f.model.awaitIdle()
  f.model.dispatch(EditorAction.Replace(h,"WRONG",captured));f.model.awaitIdle();assertEquals(FailureCode.CHANGED,f.state(h).failure?.code);assertEquals("alpha beta",f.state(h).window.text)
 }}
 @Test fun replacementOwnsBoundedCallerFindRangesBeforeItsAsyncDispatch()=runBlocking{fixture{f->
  val h=f.open(f.source("alpha beta"));f.model.dispatch(EditorAction.Find(h,FindQuery.Literal("alpha")));f.model.awaitIdle()
  val ranges=f.state(h).find!!.ranges.toMutableList();val captured=f.state(h).find!!.copy(ranges=ranges)
  val block=f.source("gate","blocked-find");val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  f.disk.beforeRead={location,_->if(location==block.location){entered.complete(Unit);release.await()}}
  val holder=launch{f.runtime.withServices{editor.open(block).ok()}};entered.await()
  assertTrue(f.model.dispatch(EditorAction.Replace(h,"A",captured)));ranges.clear();ranges+=TextRange(6,10)
  release.complete(Unit);holder.join();f.model.awaitIdle();assertEquals("A beta",f.state(h).window.text)
 }}

 @Test fun concurrentScreenShutdownsBothAwaitActualReaderCleanupAcknowledgement()=runBlocking{
  val f=Fixture();try{f.limits=EditorLimits(8,0);f.start();val source=f.source("x".repeat(1000));val entered=CompletableDeferred<Unit>();val closing=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
   f.disk.beforeRead={_,_->entered.complete(Unit);try{awaitCancellation()}finally{withContext(NonCancellable){closing.complete(Unit);release.await()}}}
   f.open(source);entered.await();val first=async{f.model.shutdown()};closing.await();val second=async{f.model.shutdown()};repeat(100){yield()}
   assertFalse(first.isCompleted);assertFalse(second.isCompleted);release.complete(Unit);first.await();second.await();assertTrue(f.model.documents.value.isEmpty())
  }finally{f.close()}
 }

}
