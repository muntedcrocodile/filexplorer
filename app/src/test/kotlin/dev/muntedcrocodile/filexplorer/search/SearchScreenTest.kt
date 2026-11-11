package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.jobs.FileJobJournal
import dev.muntedcrocodile.filexplorer.connections.CredentialKeys
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.util.concurrent.LinkedBlockingQueue
import javax.crypto.SecretKey

private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Unexpected ${failure.code}")}
class SearchScreenTest {
 private class Fixture {
  val parent=Files.createTempDirectory("native-search-");val user=Files.createDirectory(parent.resolve("user"));val disk=DiskBackend()
  var inspectGate:(suspend ()->Unit)?=null
  var assemblyGate:(suspend (String)->Unit)?=null
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({parent.resolve("private")},{listOf(object:dev.muntedcrocodile.filexplorer.storage.StorageBackend by disk{override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{inspectGate?.invoke();return disk.inspect(location)}})},{FileJobJournal(it.resolve("host"))},object:CredentialKeys{
   override fun create(id:String):SecretKey=error("No implicit crypto");override fun existing(id:String):SecretKey=error("No implicit crypto")
  },checkpoint={assemblyGate?.invoke(it)}))
  val model=SearchScreenModel(owner)
  suspend fun root()=disk.inspect(disk.location(user)).ok().let{SourceObject(it.location,it.evidence)}
  suspend fun prepare()=model.prepare(root()).ok()
  suspend fun done(id:SearchScreenHandle)=withTimeout(5000){model.states.first{it[id]?.run?.active==false}[id]!!.run!!}
  suspend fun close(){model.shutdown();owner.shutdown();Files.walk(parent).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 }
 private suspend fun fixture(block:suspend CoroutineScope.(Fixture)->Unit)=coroutineScope{val f=Fixture();try{withTimeout(15000){block(f)}}finally{f.close()}}
 private fun CoroutineScope.display(f:Fixture,id:SearchScreenHandle)=launch(start=CoroutineStart.UNDISPATCHED){
  f.model.attach(id).ok();try{f.model.states.collect{it[id]?.run?.let{r->when(val ack=f.model.acknowledge(r.id,r.sequence)){is Outcome.Success->{};is Outcome.Failed->{assertEquals(FailureCode.NOT_FOUND,ack.failure.code);assertNotEquals(r.id,f.model.states.value[id]?.run?.id)}}}}}finally{f.model.detach(id)}
 }
 private fun SearchRunSnapshot.matches()=observations.filterIsInstance<SearchObservation.Match>().map{it.value}

 @Test fun explicitStartUsesActualNamesWholeNameDialectsRawFiltersAndNoContentByDefault()=runBlocking{fixture{f->
  Files.writeString(f.user.resolve(".日本%20.txt"),"long actual bytes");Files.writeString(f.user.resolve("plain.txt"),"x");Files.writeString(f.user.resolve("other"),"bytes")
  var reads=0;f.disk.beforeRead={_,_->reads++};val id=f.prepare();assertEquals(0,f.disk.listedDirectories);assertNull(f.model.states.value[id]!!.run)
  val view=display(f,id)
  suspend fun run(name:NameQuery,filters:MetadataFilters=MetadataFilters()):SearchRunSnapshot{
   val previous=f.model.states.value[id]!!.run?.id;f.model.start(id,NativeSearchOptions(name,filters),previous).ok();return f.done(id)
  }
  val literal=run(NameQuery.Literal("日本%20"));assertEquals(listOf(".日本%20.txt"),literal.matches().map{it.entry.rawName});assertTrue(literal.summary!!.complete)
  assertEquals(setOf(".日本%20.txt","plain.txt"),run(NameQuery.Glob("*.txt")).matches().map{it.entry.rawName}.toSet())
  assertTrue(run(NameQuery.Regex("txt")).matches().isEmpty()) // RE2 whole-name, not substring.
  assertEquals(listOf(".日本%20.txt"),run(NameQuery.Regex(".*[.]txt"),MetadataFilters(setOf(EntryType.REGULAR_FILE),minimumBytes=5)).matches().map{it.entry.rawName})
  assertEquals(0,reads);view.cancelAndJoin()
 }}
 @Test fun incompleteEnumerationIsDifferentFromExhaustiveEmptyAndNeverFabricatesMatches()=runBlocking{fixture{f->
  val id=f.prepare();val view=display(f,id);f.model.start(id,NativeSearchOptions()).ok();val empty=f.done(id);assertTrue(empty.summary!!.complete);assertTrue(empty.matches().isEmpty())
  f.disk.incompleteList=true;f.model.start(id,NativeSearchOptions(),empty.id).ok();val partial=f.done(id);assertFalse(partial.summary!!.complete);assertTrue(partial.matches().isEmpty());assertEquals(SearchIssueCode.ACCESS_OR_LISTING,(partial.observations.single() as SearchObservation.Issue).value.code)
  view.cancelAndJoin()
 }}
 @Test fun chosenRootChangeRefusesBeforeAnyListing()=runBlocking{fixture{f->
  val id=f.prepare();Files.writeString(f.user.resolve("new child"),"changed root");val view=display(f,id);f.model.start(id,NativeSearchOptions()).ok();val r=f.done(id)
  assertEquals(SearchRunPhase.FAILED,r.phase);assertEquals(FailureCode.CHANGED,r.failure!!.code);assertEquals(0,f.disk.listedDirectories);assertNull(r.summary);view.cancelAndJoin()
 }}
 @Test fun orderedActualContentIsBoundedAndWeakEvidenceNeverBecomesAReadToken()=runBlocking{fixture{f->
  Files.write(f.user.resolve("text"),byteArrayOf(0xff.toByte(),0xfe.toByte())+"hello needle".toByteArray(Charsets.UTF_16LE));var reads=0;var closes=0
  f.disk.beforeRead={_,_->reads++};f.disk.afterReadClose={closes++}
  val id=f.prepare();val view=display(f,id);f.model.start(id,NativeSearchOptions(content=LiteralContentQuery("needle",maxBytesPerFile=64,maxTotalBytes=64))).ok()
  val found=f.done(id);assertTrue(found.summary!!.complete);assertEquals(1,found.matches().size);assertEquals(6L,found.matches().single().content!!.firstUtf16Offset);assertEquals(26L,found.summary.observedContentBytes);assertTrue(reads>0);assertEquals(1,closes)
  f.model.start(id,NativeSearchOptions(content=LiteralContentQuery("absent",maxBytesPerFile=5,maxTotalBytes=5)),found.id).ok();val bounded=f.done(id)
  assertFalse(bounded.summary!!.complete);assertTrue(bounded.summary.observedContentBytes<=5);assertTrue(bounded.observations.filterIsInstance<SearchObservation.Issue>().any{it.value.code==SearchIssueCode.CONTENT_BUDGET})
  view.cancelAndJoin();f.model.close(id).ok();f.disk.weakEvidence=true;val weak=f.prepare();val weakView=display(f,weak);val before=reads
  f.model.start(weak,NativeSearchOptions(content=LiteralContentQuery("needle"))).ok();val refused=f.done(weak)
  assertFalse(refused.summary!!.complete);assertEquals(before,reads);assertTrue(refused.observations.filterIsInstance<SearchObservation.Issue>().any{it.value.code==SearchIssueCode.WEAK_CONTENT_EVIDENCE});weakView.cancelAndJoin()
 }}
 @Test fun detachedAndUnacknowledgedSinkPausesThenCancelJoinsWithoutDeadlock()=runBlocking{fixture{f->
  repeat(12){Files.writeString(f.user.resolve("f$it"),"x")};val id=f.prepare();val run=f.model.start(id,NativeSearchOptions(retention=SearchRetention(unacknowledged=1))).ok()
  assertEquals(0,f.disk.listedDirectories);assertTrue(f.model.states.value[id]!!.run!!.active)
  f.model.attach(id).ok();val first=withTimeout(5000){f.model.states.first{(it[id]?.run?.sequence?:0)>0}[id]!!.run!!}
  assertEquals(1L,first.sequence);assertEquals(1,first.observations.size);assertNull(first.summary)
  f.model.detach(id);f.model.acknowledge(run,first.sequence).ok();f.model.cancel(run).ok();val cancelled=f.done(id)
  assertEquals(SearchRunPhase.CANCELLED,cancelled.phase);assertEquals(1,cancelled.observations.size);assertNull(cancelled.summary)
 }}
 @Test fun runtimeShutdownJoinsActualBlockedReaderAndOldScreenCannotUseNewRuntime()=runBlocking{fixture{f->
  Files.writeString(f.user.resolve("text"),"needle");val entered=CompletableDeferred<Unit>();var closes=0
  f.disk.beforeRead={_,_->entered.complete(Unit);awaitCancellation()};f.disk.afterReadClose={closes++}
  val id=f.prepare();val view=display(f,id);f.model.start(id,NativeSearchOptions(content=LiteralContentQuery("needle"))).ok();entered.await()
  f.owner.shutdown().ok();val cancelled=f.done(id);assertEquals(SearchRunPhase.CANCELLED,cancelled.phase);assertEquals(1,closes)
  f.owner.open().ok();f.disk.beforeRead=null;val lists=f.disk.listedDirectories
  f.model.start(id,NativeSearchOptions(),cancelled.id).ok();val stale=f.done(id);assertEquals(SearchRunPhase.FAILED,stale.phase);assertEquals(lists,f.disk.listedDirectories);assertNull(stale.summary);view.cancelAndJoin()
 }}
 @Test fun runtimeShutdownAlsoCancelsDetachedRunWithoutListing()=runBlocking{fixture{f->
  val id=f.prepare();f.model.start(id,NativeSearchOptions()).ok()
  // Enter the original runtime before shutdown, with sink deliberately detached.
  withTimeout(5000){while(f.model.states.value[id]!!.run!!.phase!=SearchRunPhase.RUNNING)yield()}
  f.owner.shutdown().ok();val r=f.done(id);assertFalse(r.active);assertNull(r.summary);assertEquals(0,f.disk.listedDirectories)
 }}
 @Test fun retentionStopKeepsEarlierFactsAndHasNoFabricatedFinishedOrFurtherContent()=runBlocking{fixture{f->
  repeat(6){Files.writeString(f.user.resolve("f$it"),"needle")};var reads=0;f.disk.beforeRead={_,_->reads++};val id=f.prepare();val view=display(f,id)
  f.model.start(id,NativeSearchOptions(content=LiteralContentQuery("needle"),retention=SearchRetention(rows=1))).ok();val r=f.done(id)
  assertEquals(SearchRunPhase.RETENTION_LIMIT,r.phase);assertEquals(1,r.matches().size);assertNull(r.summary);assertTrue(reads<=4);assertEquals(1,f.disk.listedDirectories);view.cancelAndJoin()
 }}
 @Test fun formAndFilterSetsAreOwnedAndPriorRunReplacementIsExplicit()=runBlocking{fixture{f->
  Files.writeString(f.user.resolve("file"),"bytes");Files.createDirectory(f.user.resolve("directory"));val id=f.prepare()
  val types=mutableSetOf(EntryType.REGULAR_FILE);f.model.setDraft(id,SearchFormFields(query="file",types=types)).ok();types.clear();types+=EntryType.DIRECTORY
  assertEquals(setOf(EntryType.REGULAR_FILE),f.model.states.value[id]!!.draft.types)
  val view=display(f,id);f.model.startDraft(id).ok();val first=f.done(id);assertEquals(listOf("file"),first.matches().map{it.entry.rawName})
  assertEquals(FailureCode.CONFLICT,(f.model.start(id,NativeSearchOptions()) as Outcome.Failed).failure.code);assertEquals(first.id,f.model.states.value[id]!!.run!!.id)
  assertTrue(f.model.setDraft(id,SearchFormFields(query="x".repeat(8193))) is Outcome.Failed)
  f.model.setDraft(id,SearchFormFields(contentEnabled=true,contentLiteral="",depth="invalid")).ok();assertTrue(f.model.startDraft(id,first.id) is Outcome.Failed);assertEquals(first.id,f.model.states.value[id]!!.run!!.id);view.cancelAndJoin()
 }}
 @Test fun originalResultEvidenceIsRetainedAndChangedResultInspectionRefuses()=runBlocking{fixture{f->
  val path=Files.writeString(f.user.resolve("file"),"original");val id=f.prepare();val view=display(f,id);val run=f.model.start(id,NativeSearchOptions()).ok();val result=f.done(id);val row=result.observations.single() as SearchObservation.Match
  assertEquals(row.value.entry,f.model.inspectResult(run,row.ordinal).ok());Files.writeString(path,"different bytes")
  assertEquals(FailureCode.CHANGED,(f.model.inspectResult(run,row.ordinal) as Outcome.Failed).failure.code);assertEquals(row,f.model.states.value[id]!!.run!!.observations.single());view.cancelAndJoin()
 }}
 @Test fun boundedScreenAndRunningCustodyRemainsDiscoverableAndReusable()=runBlocking{fixture{f->
  val ids=List(4){f.prepare()};assertTrue(f.model.prepare(f.root()) is Outcome.Failed)
  val a=f.model.start(ids[0],NativeSearchOptions()).ok();f.model.start(ids[1],NativeSearchOptions()).ok();assertTrue(f.model.start(ids[2],NativeSearchOptions()) is Outcome.Failed)
  assertEquals(a,f.model.states.value[ids[0]]!!.run!!.id);f.model.cancel(a).ok();f.model.start(ids[2],NativeSearchOptions()).ok();f.model.close(ids[0]).ok();assertNotNull(f.prepare());assertEquals(0,f.disk.listedDirectories)
 }}
 @Test fun cancelledCloseMarksScreenBeforeJoiningReaderAndRejectsNewRun()=runBlocking{fixture{f->
  Files.writeString(f.user.resolve("text"),"needle");val reading=CompletableDeferred<Unit>();val cleaning=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  f.disk.beforeRead={_,_->reading.complete(Unit);try{awaitCancellation()}finally{withContext(NonCancellable){cleaning.complete(Unit);release.await()}}}
  val id=f.prepare();val view=display(f,id);f.model.start(id,NativeSearchOptions(content=LiteralContentQuery("needle"))).ok();reading.await()
  val close=launch{f.model.close(id).ok()};cleaning.await()
  assertEquals(FailureCode.DISCONNECTED,(f.model.start(id,NativeSearchOptions()) as Outcome.Failed).failure.code)
  close.cancel();release.complete(Unit);close.join();assertFalse(f.model.states.value.containsKey(id));view.cancelAndJoin()
 }}
 @Test fun retentionUnitAccountingIncludesFullRawMetadataFailureAndAddressStrings()=runBlocking{fixture{f->
  Files.writeString(f.user.resolve("file"),"bytes");val id=f.prepare();val view=display(f,id)
  f.model.start(id,NativeSearchOptions(retention=SearchRetention(units=256))).ok();val stopped=f.done(id)
  assertEquals(SearchRunPhase.RETENTION_LIMIT,stopped.phase);assertTrue(stopped.observations.isEmpty());assertNull(stopped.summary);assertEquals(256L,stopped.retainedUnits);view.cancelAndJoin()
  val base=f.disk.inspect(f.disk.location(f.user.resolve("file"))).ok()
  val reported=entryUnits(base)
  val explained=base.copy(metadata=base.metadata.copy(owner=Metadata.Synthetic(Principal(1,"n".repeat(3000)),"x".repeat(5000)),symlinkTarget=Metadata.Reported("y".repeat(7000))))
  assertTrue(entryUnits(explained)>=reported+14000)
  assertTrue(SearchIssue(SearchIssueCode.CONTENT_READ,base.location,Failure(FailureCode.IO,"f".repeat(8000),base.location)).units()>=8000+2*locationUnits(base.location))
 }}
 @Test fun unknownRawFilterPolicyIsExplicitAndNameDraftChangesDoNotRerun()=runBlocking{fixture{f->
  Files.writeString(f.user.resolve("file"),"bytes");f.disk.unknownSize=true;val id=f.prepare();val view=display(f,id)
  f.model.start(id,NativeSearchOptions(filters=MetadataFilters(minimumBytes=1))).ok();val incomplete=f.done(id);assertFalse(incomplete.summary!!.complete);assertTrue(incomplete.matches().isEmpty())
  f.model.start(id,NativeSearchOptions(filters=MetadataFilters(minimumBytes=1,unknown=UnknownFilter.INCLUDE_AS_UNKNOWN)),incomplete.id).ok();val included=f.done(id)
  assertTrue(included.summary!!.complete);assertEquals(setOf(FilterFact.UNKNOWN_INCLUDED),included.matches().single().filterFacts)
  val lists=f.disk.listedDirectories;f.model.setDraft(id,SearchFormFields(query="new draft only")).ok();assertEquals(lists,f.disk.listedDirectories);assertEquals(included.id,f.model.states.value[id]!!.run!!.id)
  view.cancelAndJoin()
 }}
 @Test fun presentationEscapesExactRawAddressAndNeverCallsPartialAnExhaustiveNoMatch()=runBlocking{fixture{f->
  Files.writeString(f.user.resolve("line\n日本%20"),"bytes");val id=f.prepare();val view=display(f,id);f.model.start(id,NativeSearchOptions()).ok();val r=f.done(id)
  val shown=r.observations.single().description();assertTrue(shown.contains("line\\n日本%20"));assertTrue(shown.contains(f.user.toString()))
  assertTrue(r.copy(summary=null,phase=SearchRunPhase.CANCELLED).description().contains("No actual Finished"))
  assertTrue(r.copy(summary=r.summary!!.copy(complete=false)).description().contains("never an exhaustive no-match"));view.cancelAndJoin()
 }}
 @Test fun startOwnsSuppliedFilterSetBeforeDispatchAndAcknowledgementCannotNameFutureEvents()=runBlocking{fixture{f->
  Files.writeString(f.user.resolve("file"),"bytes");Files.createDirectory(f.user.resolve("directory"));val id=f.prepare();val types=mutableSetOf(EntryType.REGULAR_FILE)
  val started=async(start=CoroutineStart.UNDISPATCHED){f.model.start(id,NativeSearchOptions(filters=MetadataFilters(types))).ok()}
  types.clear();types+=EntryType.DIRECTORY;val handle=started.await()
  assertEquals(setOf(EntryType.REGULAR_FILE),f.model.states.value[id]!!.run!!.options.filters.types)
  assertEquals(FailureCode.INVALID_INPUT,(f.model.acknowledge(handle,Long.MAX_VALUE) as Outcome.Failed).failure.code)
  val view=display(f,id);val actual=f.done(id);assertEquals(listOf("file"),actual.matches().map{it.entry.rawName});view.cancelAndJoin()
 }}
 @Test fun closedScreensAndCompletedRunsDoNotBecomeLifetimeCapacityLimits()=runBlocking{fixture{f->
  repeat(140){val id=f.prepare();val run=f.model.start(id,NativeSearchOptions()).ok();f.model.cancel(run).ok();f.model.close(id).ok()}
  assertTrue(f.model.states.value.isEmpty());assertEquals(0,f.disk.listedDirectories);assertNotNull(f.prepare())
 }}
 @Test fun exactResultInspectionsAreBoundedAndCancellationReleasesTheirAdmission()=runBlocking{fixture{f->
  Files.writeString(f.user.resolve("file"),"bytes");val id=f.prepare();val view=display(f,id);f.model.start(id,NativeSearchOptions()).ok();val done=f.done(id);val row=done.observations.single()
  val count=java.util.concurrent.atomic.AtomicInteger();val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  f.inspectGate={if(count.incrementAndGet()==2)entered.complete(Unit);release.await()}
  val first=async{f.model.inspectResult(done.id,row.ordinal)};val second=async{f.model.inspectResult(done.id,row.ordinal)};entered.await()
  assertEquals(FailureCode.UNSUPPORTED,(f.model.inspectResult(done.id,row.ordinal) as Outcome.Failed).failure.code);assertEquals(2,count.get())
  first.cancelAndJoin();release.complete(Unit);second.await().ok();f.inspectGate=null;f.model.inspectResult(done.id,row.ordinal).ok();view.cancelAndJoin()
 }}
 /** Deterministically hold RETURN delivery, not a fast IO/suspension timing assumption. */
 private class Delivery:CoroutineDispatcher(){val queue=LinkedBlockingQueue<Runnable>();override fun dispatch(context:kotlin.coroutines.CoroutineContext,block:Runnable){queue.put(block)}
  fun next()=queue.poll(5,java.util.concurrent.TimeUnit.SECONDS)?:error("Return dispatch did not arrive")
 }
 @Test fun discardedPrepareAndStartReturnsRemainInspectableWithActualJobCustody()=runBlocking{fixture{f->
  val acquired=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  f.assemblyGate={point->if(point=="jobs"){acquired.complete(Unit);release.await()}}
  val selected=f.root();val delivery=Delivery();val task=launch(delivery){f.model.prepare(selected);error("Return should be discarded")}
  delivery.next().run();acquired.await() // Initial caller dispatch has returned BEFORE releasing actual acquisition.
  release.complete(Unit);val returned=delivery.next();task.cancel();returned.run();task.join()
  val id=f.model.states.value.keys.single();assertNull(f.model.states.value[id]!!.run)
  val runtime=f.owner.open().ok();val registered=CompletableDeferred<Unit>();val returnGate=CompletableDeferred<Unit>()
  val started=launch(delivery){runtime.withServices{val run=f.model.start(id,NativeSearchOptions());registered.complete(Unit);returnGate.await();run};error("Return should be discarded")}
  delivery.next().run();registered.await();returnGate.complete(Unit)
  val reply=delivery.next();started.cancel();reply.run();started.join()
  val actual=f.model.states.value[id]!!.run!!;assertTrue(actual.active);f.model.cancel(actual.id).ok();assertNull(f.done(id).summary);f.model.close(id).ok();assertTrue(f.model.states.value.isEmpty())
 }}
}
