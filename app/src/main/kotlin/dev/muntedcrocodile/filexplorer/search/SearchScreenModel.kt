package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.util.UUID

/** Application-owned live search, not a durable file job or atomic tree snapshot. Each screen
 * binds its original runtime. No raw user-path IO, automatic requery or runtime-policy change. */
class SearchScreenModel(private val owner:ApplicationRuntimeOwner){
 companion object{const val MAX_SCREENS=4;const val MAX_RUNNING=2}
 private class RetentionStop:CancellationException("Native search retention limit")
 private class Screen(val runtime:ApplicationRuntime,var snapshot:SearchScreenSnapshot){var run:Run?=null;var closing=false}
 private class Run(val screen:Screen,var snapshot:SearchRunSnapshot){
  lateinit var job:Job;val wake=Channel<Unit>(Channel.CONFLATED);var persistentUnits=256L;var progressUnits=0L
  var cancelled=false;var limited=false;var completed=false
 }
 private val lock=Any();private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val screens=linkedMapOf<SearchScreenHandle,Screen>();private var opening=0;private var running=0;private var inspecting=0
 private var disposed=false;private val shutdownLock=kotlinx.coroutines.sync.Mutex()
 private val mutable=MutableStateFlow<Map<SearchScreenHandle,SearchScreenSnapshot>>(emptyMap())
 val states:StateFlow<Map<SearchScreenHandle,SearchScreenSnapshot>> = mutable.asStateFlow()
 private fun publish(){mutable.value=java.util.Collections.unmodifiableMap(screens.mapValues{it.value.snapshot})}
 private fun update(run:Run,change:(SearchRunSnapshot)->SearchRunSnapshot){synchronized(lock){if(run.screen.run===run){run.snapshot=change(run.snapshot);run.screen.snapshot=run.screen.snapshot.copy(run=run.snapshot);publish()}}}
 private fun failure(code:FailureCode,message:String)=Outcome.Failed(Failure(code,message))
 private fun screen(id:SearchScreenHandle)=screens[id]
 private fun run(id:SearchRunHandle)=screens.values.mapNotNull{it.run}.singleOrNull{it.snapshot.id==id}
 private fun uuid()=UUID.randomUUID().toString()
 suspend fun prepare(root:SourceObject):Outcome<SearchScreenHandle>{
  val selected=root.copy();currentCoroutineContext().ensureActive()
  if(selected.location is Location.Archive)return failure(FailureCode.UNSUPPORTED,"Archive traversal is not part of native search")
  if(locationUnits(selected.location)+evidenceUnits(selected.expected)>4L*1024*1024)return failure(FailureCode.UNSUPPORTED,"Selected root observation exceeds native retention bound")
  synchronized(lock){if(disposed)return failure(FailureCode.DISCONNECTED,"Search screen owner closed");if(screens.size+opening>=MAX_SCREENS)return failure(FailureCode.UNSUPPORTED,"Close an owned search screen before preparing another");opening++}
  try{return withContext(Dispatchers.IO){
   val configuration=owner.state.value.configuration?:RuntimeConfiguration()
   when(val requested=owner.open(configuration)){
    is Outcome.Failed->requested
    is Outcome.Success->synchronized(lock){
     if(disposed)return@synchronized failure(FailureCode.DISCONNECTED,"Search screen owner closed")
     val id=SearchScreenHandle(uuid());screens[id]=Screen(requested.value,SearchScreenSnapshot(id,selected));publish();Outcome.Success(id)
    }
   }
  }}finally{synchronized(lock){opening--}}
 }
 fun setDraft(id:SearchScreenHandle,fields:SearchFormFields):Outcome<Unit>{
  val owned=try{fields.owned()}catch(_:IllegalArgumentException){return failure(FailureCode.INVALID_INPUT,"Search form exceeds bounded input limits")}catch(_:java.util.ConcurrentModificationException){return failure(FailureCode.INVALID_INPUT,"Search form changed while being copied")}
  return synchronized(lock){val s=screen(id)?:return@synchronized failure(FailureCode.NOT_FOUND,"Prepared search not found");s.snapshot=s.snapshot.copy(draft=owned);publish();Outcome.Success(Unit)}
 }
 fun attach(id:SearchScreenHandle):Outcome<Unit> = synchronized(lock){
  val s=screen(id)?:return@synchronized failure(FailureCode.NOT_FOUND,"Prepared search not found")
  if(s.closing)return@synchronized failure(FailureCode.DISCONNECTED,"Search screen is closing")
  if(s.snapshot.attachedViews>=4)return@synchronized failure(FailureCode.UNSUPPORTED,"Search observer limit reached")
  s.snapshot=s.snapshot.copy(attachedViews=s.snapshot.attachedViews+1);s.run?.wake?.trySend(Unit);publish();Outcome.Success(Unit)
 }
 fun detach(id:SearchScreenHandle){synchronized(lock){val s=screen(id)?:return;s.snapshot=s.snapshot.copy(attachedViews=(s.snapshot.attachedViews-1).coerceAtLeast(0));s.run?.let{it.snapshot=it.snapshot.copy(pausedForView=true);s.snapshot=s.snapshot.copy(run=it.snapshot)};publish()}}
 suspend fun startDraft(id:SearchScreenHandle,expectedPrevious:SearchRunHandle?=null):Outcome<SearchRunHandle>{
  val fields=synchronized(lock){screen(id)?.snapshot?.draft}?:return failure(FailureCode.NOT_FOUND,"Prepared search not found")
  val options=try{fields.options()}catch(_:IllegalArgumentException){return failure(FailureCode.INVALID_INPUT,"Invalid search filters or raw bounds")}catch(_:ArithmeticException){return failure(FailureCode.INVALID_INPUT,"Search integer bound out of range")}catch(_:java.time.format.DateTimeParseException){return failure(FailureCode.INVALID_INPUT,"Use an exact ISO8601 instant for mtime filters")}
  return start(id,options,expectedPrevious)
 }
 suspend fun start(id:SearchScreenHandle,options:NativeSearchOptions,expectedPrevious:SearchRunHandle?=null):Outcome<SearchRunHandle>{
  val frozen=try{options.owned()}catch(_:IllegalArgumentException){return failure(FailureCode.INVALID_INPUT,"Invalid bounded search options")}catch(_:java.util.ConcurrentModificationException){return failure(FailureCode.INVALID_INPUT,"Search options changed while being copied")}
  currentCoroutineContext().ensureActive()
  return withContext(Dispatchers.IO){synchronized(lock){
   if(disposed)return@synchronized failure(FailureCode.DISCONNECTED,"Search screen owner closed")
   val s=screen(id)?:return@synchronized failure(FailureCode.NOT_FOUND,"Prepared search not found")
   if(s.closing)return@synchronized failure(FailureCode.DISCONNECTED,"Search screen is closing")
   val previous=s.run
   if(previous?.snapshot?.active==true)return@synchronized failure(FailureCode.CONFLICT,"Cancel and join the current run before starting another")
   if(previous!=null&&expectedPrevious!=previous.snapshot.id)return@synchronized failure(FailureCode.CONFLICT,"Explicitly acknowledge replacing the exact prior run observations")
   if(running>=MAX_RUNNING)return@synchronized failure(FailureCode.UNSUPPORTED,"At most two native search runs may be active")
   val handle=SearchRunHandle(uuid());val r=Run(s,SearchRunSnapshot(handle,frozen,retainedUnits=256));running++
   r.job=scope.launch(start=CoroutineStart.LAZY){execute(r)}
   s.run=r;s.snapshot=s.snapshot.copy(run=r.snapshot);publish()
   r.job.invokeOnCompletion{completed(r)}
   r.job.start();Outcome.Success(handle)
  }}
 }
 private fun completed(r:Run){synchronized(lock){
  if(r.completed)return;r.completed=true;running--
  val phase=if(r.snapshot.summary!=null)SearchRunPhase.FINISHED else if(r.limited)SearchRunPhase.RETENTION_LIMIT else if(r.cancelled||r.job.isCancelled)SearchRunPhase.CANCELLED else r.snapshot.phase
  update(r){it.copy(active=false,phase=phase,pausedForView=false)}
 }}
 private suspend fun awaitDisplay(r:Run){
  while(true){
   currentCoroutineContext().ensureActive()
   val ready=synchronized(lock){
    val detached=r.screen.snapshot.attachedViews==0
    val waiting=detached||r.snapshot.sequence-r.snapshot.acknowledged>=r.snapshot.options.retention.unacknowledged
    update(r){it.copy(pausedForView=waiting)};!waiting
   }
   if(ready)return
   r.wake.receive() // never hold lock while waiting; cancel/runtime shutdown wakes this suspension
  }
 }
 private fun limit(r:Run):Nothing{
  synchronized(lock){r.limited=true;update(r){it.copy(phase=SearchRunPhase.RETENTION_LIMIT,failure=Failure(FailureCode.UNSUPPORTED,"Native result retention bound reached; partial observations retained, no completion summary"))}}
  throw RetentionStop()
 }
 private suspend fun receive(r:Run,event:SearchEvent){
  currentCoroutineContext().ensureActive()
  val observation:SearchObservation?;val cost:Long
  when(event){
   is SearchEvent.Match->{val copy=event.value.owned();observation=SearchObservation.Match(0,copy);cost=entryUnits(copy.entry)+(copy.content?.let{locationUnits(it.verifiedSource.location)+evidenceUnits(it.verifiedSource.evidence)+64}?:0)}
   is SearchEvent.Incomplete->{val copy=event.issue.copy(failure=event.issue.failure?.copy());observation=SearchObservation.Issue(0,copy);cost=copy.units()}
   is SearchEvent.ContentProgress->{observation=null;cost=128+locationUnits(event.location)}
   is SearchEvent.Finished->{observation=null;cost=0}
  }
  val exceeded=synchronized(lock){
   val retained=r.snapshot.options.retention
   (observation!=null&&r.snapshot.observations.size>=retained.rows)||
    (if(event is SearchEvent.ContentProgress)r.persistentUnits+cost else r.persistentUnits+r.progressUnits+cost)>retained.units
  }
  if(exceeded){synchronized(lock){r.limited=true};currentCoroutineContext().cancel(RetentionStop());limit(r)}
  synchronized(lock){
   val seq=Math.addExact(r.snapshot.sequence,1)
   when(event){
    is SearchEvent.Match->{r.persistentUnits+=cost;val row=(observation as SearchObservation.Match).copy(ordinal=seq);update(r){it.copy(sequence=seq,observations=java.util.Collections.unmodifiableList(it.observations+row),retainedUnits=r.persistentUnits+r.progressUnits)}}
    is SearchEvent.Incomplete->{r.persistentUnits+=cost;val row=(observation as SearchObservation.Issue).copy(ordinal=seq);update(r){it.copy(sequence=seq,observations=java.util.Collections.unmodifiableList(it.observations+row),retainedUnits=r.persistentUnits+r.progressUnits)}}
    is SearchEvent.ContentProgress->{r.progressUnits=cost;update(r){it.copy(sequence=seq,progress=event.copy(),retainedUnits=r.persistentUnits+cost)}}
    is SearchEvent.Finished->{r.persistentUnits+=cost;update(r){it.copy(sequence=seq,summary=event.summary.copy(),phase=SearchRunPhase.FINISHED,retainedUnits=r.persistentUnits+r.progressUnits)}}
   }
  }
  if(event !is SearchEvent.Finished)awaitDisplay(r)
 }
 private suspend fun execute(r:Run){
  try{
   val result=r.screen.runtime.withServices{
    update(r){it.copy(phase=SearchRunPhase.RUNNING)};awaitDisplay(r)
    val o=r.snapshot.options
    search.search(r.screen.snapshot.root,SearchRequest(r.screen.snapshot.root.location,o.name,o.filters,o.content,o.limits)){receive(r,it)}
   }
   when(result){
    is Outcome.Failed->update(r){it.copy(phase=SearchRunPhase.FAILED,failure=result.failure.copy())}
    is Outcome.Success->if(r.snapshot.summary!=result.value)update(r){it.copy(phase=SearchRunPhase.FAILED,failure=Failure(FailureCode.IO,"Search completion lacked matching actual Finished event"))}
   }
  }catch(e:CancellationException){
   update(r){it.copy(phase=if(it.summary!=null)SearchRunPhase.FINISHED else if(r.limited)SearchRunPhase.RETENTION_LIMIT else SearchRunPhase.CANCELLED,
    failure=if(r.limited)it.failure else Failure(FailureCode.DISCONNECTED,"Search cancelled/original runtime closed; retained observations are partial unless actual Finished exists"))}
  }catch(_:Throwable){update(r){it.copy(phase=SearchRunPhase.FAILED,failure=Failure(FailureCode.IO,"Original search runtime/query unavailable; no automatic retry"))}}
 }
 fun acknowledge(id:SearchRunHandle,sequence:Long):Outcome<Unit> = synchronized(lock){
  val r=run(id)?:return@synchronized failure(FailureCode.NOT_FOUND,"Search run not found")
  if(sequence<0||sequence>r.snapshot.sequence)return@synchronized failure(FailureCode.INVALID_INPUT,"Unobserved search sequence cannot be acknowledged")
  update(r){it.copy(acknowledged=maxOf(it.acknowledged,sequence))};r.wake.trySend(Unit);Outcome.Success(Unit)
 }
 suspend fun cancel(id:SearchRunHandle):Outcome<Unit> = withContext(NonCancellable+Dispatchers.IO){
  val r=synchronized(lock){run(id)}?:return@withContext failure(FailureCode.NOT_FOUND,"Search run not found")
  synchronized(lock){r.cancelled=true}
  if(r.snapshot.summary==null)r.job.cancel(CancellationException("Explicit search cancellation"))
  r.wake.trySend(Unit);r.job.join();Outcome.Success(Unit)
 }
 suspend fun inspectResult(id:SearchRunHandle,ordinal:Long):Outcome<DirectoryEntry>{
  val selected=synchronized(lock){
   val r=run(id)?:return failure(FailureCode.NOT_FOUND,"Search run not found")
   val match=r.snapshot.observations.filterIsInstance<SearchObservation.Match>().singleOrNull{it.ordinal==ordinal}?.value?:return failure(FailureCode.NOT_FOUND,"Retained exact result not found")
   if(inspecting>=2)return failure(FailureCode.UNSUPPORTED,"At most two exact-result inspections may be active")
   inspecting++;r to match
  }
  val(r,match)=selected
  try{return r.screen.runtime.withServices{
   when(val actual=files.inspect(match.entry.location)){
    is Outcome.Failed->actual
    is Outcome.Success->when{
     actual.value.location!=match.entry.location||actual.value.evidence!=match.entry.evidence||actual.value.metadata.type!=match.entry.metadata.type->failure(FailureCode.CHANGED,"Search result changed; original observation is not refreshed")
     entryUnits(actual.value)>r.snapshot.options.retention.units->failure(FailureCode.UNSUPPORTED,"Inspected metadata exceeds the selected native retention bound")
     else->Outcome.Success(actual.value.copy(metadata=actual.value.metadata.copy(),evidence=actual.value.evidence.copy()))
    }
   }
  }}catch(e:CancellationException){throw e}catch(_:Throwable){return failure(FailureCode.DISCONNECTED,"Original result runtime unavailable; prepare a new search explicitly")}
  finally{synchronized(lock){inspecting--}}
 }
 suspend fun close(id:SearchScreenHandle):Outcome<Unit> = withContext(NonCancellable+Dispatchers.IO){
  val s=synchronized(lock){screen(id)?.also{it.closing=true}}?:return@withContext failure(FailureCode.NOT_FOUND,"Search screen not found")
  val active=synchronized(lock){s.run?.also{it.cancelled=true}};active?.let{r->if(r.snapshot.summary==null)r.job.cancel(CancellationException("Explicit search close"));r.wake.trySend(Unit);r.job.join()}
  synchronized(lock){screens.remove(id);publish()};Outcome.Success(Unit)
 }
 suspend fun shutdown()=withContext(NonCancellable+Dispatchers.IO){
  shutdownLock.lock()
  try{ synchronized(lock){if(disposed)return@withContext;disposed=true}
   for(id in states.value.keys.toList())close(id)
   scope.coroutineContext[Job]!!.cancelAndJoin()
  }finally{shutdownLock.unlock()}
 }
}
