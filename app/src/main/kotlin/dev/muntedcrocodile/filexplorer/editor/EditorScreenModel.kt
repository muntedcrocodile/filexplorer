package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Application custody. No Activity, raw user-path IO, automatic save, runtime-policy change
 * or stale facade reattachment. Every document binds the exact runtime that acquired it. */
class EditorScreenModel(private val runtimeOwner:ApplicationRuntimeOwner) {
 companion object{const val WINDOW_CHARS=65536;const val MAX_DOCUMENTS=4}
 private class ScreenFailure(val failure:Failure):Exception()
 private class Entry(val runtime:ApplicationRuntime,val draft:DraftId?,var state:EditorDocumentState){
  val demand=Channel<Unit>(1);var producer:Job?=null;var observer:Job?=null;var observedJob:JobId?=null
  var ownedViewer:ObservedViewerSession?=null
  var observedOpening:ObservedReadRequest?=null
  var preparedSave:PreparedObservedSave?=null;var admission:EditorObservedAdmission?=null
 }
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val shutdownMutex=Mutex();private var shutdownFailed=false
 private val acquisition=Mutex()
 private val lock=Any();private val entries=linkedMapOf<EditorDocumentHandle,Entry>();private var opening=0
 private val privateCopyReviews=linkedMapOf<String,EditorPrivateCopyReview>()
 private val mutable=MutableStateFlow<Map<EditorDocumentHandle,EditorDocumentState>>(emptyMap())
 val documents:StateFlow<Map<EditorDocumentHandle,EditorDocumentState>> = mutable.asStateFlow()
 private data class Task(val work:suspend()->Unit,val done:CompletableDeferred<Unit>?=null,val cancelOnShutdown:Boolean=false)
 private var currentTask:Pair<Task,Job>?=null
 private val tasks=Channel<Task>(32)
 init{scope.launch{for(task in tasks){try{
  coroutineScope{val job=currentCoroutineContext()[Job]!!;synchronized(lock){currentTask=task to job}
   try{task.work()}finally{synchronized(lock){if(currentTask?.second===job)currentTask=null}}}
  task.done?.complete(Unit)
 }catch(f:Throwable){task.done?.completeExceptionally(f)}}}}
 private fun publish(){mutable.value=java.util.Collections.unmodifiableMap(entries.mapValues{it.value.state})}
 private fun update(e:Entry,change:(EditorDocumentState)->EditorDocumentState)=synchronized(lock){if(entries[e.state.handle]===e){e.state=change(e.state);publish()}}
 private fun entry(h:EditorDocumentHandle)=synchronized(lock){entries[h]}?:throw ScreenFailure(Failure(FailureCode.NOT_FOUND,"Prepared editor document not found"))
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ScreenFailure(failure)}
 private fun fail(e:Entry,failure:Throwable){update(e){it.copy(busy=false,failure=when(failure){is ScreenFailure->failure.failure;is CancellationException->Failure(FailureCode.DISCONNECTED,"Original runtime operation cancelled; explicitly restore/reopen");else->Failure(FailureCode.IO,"Editor operation unavailable; retain draft and pending buffer")})}}
 private suspend fun requested():Pair<ApplicationRuntime,RuntimeConfiguration>{val configuration=runtimeOwner.state.value.configuration?:RuntimeConfiguration();return runtimeOwner.open(configuration).ok() to configuration}
 private suspend fun requestedRuntime():ApplicationRuntime=requested().first
 private fun reserve(){synchronized(lock){if(disposed)throw ScreenFailure(Failure(FailureCode.DISCONNECTED,"Editor screen owner closed"));if(entries.size+opening>=MAX_DOCUMENTS)throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Close an owned editor document before opening another"));opening++}}
 private fun register(e:Entry){synchronized(lock){if(disposed)throw ScreenFailure(Failure(FailureCode.DISCONNECTED,"Editor screen owner closed; actual drafts retained"));entries[e.state.handle]=e;publish()}}
 private fun uuid()=UUID.randomUUID().toString()
 private fun edge(text:String,at:Int)=at>0&&at<text.length&&text[at-1].isHighSurrogate()&&text[at].isLowSurrogate()
 private suspend fun lineAt(text:String,offset:Int):Long{var line=1L;var i=0;while(i<offset){if(i%4096==0){currentCoroutineContext().ensureActive();yield()};when(text[i++]){'\r'->{if(i<offset&&text[i]=='\n')i++;line++};'\n'->line++}};return line}
 private suspend fun window(s:EditorSnapshot,start:Int=0,lease:String=uuid(),sequence:Long=0,length:Int=WINDOW_CHARS,firstLine:Long?=null):EditorWindow{
  var from=start.coerceIn(0,s.text.length);if(edge(s.text,from))from--
  var end=minOf(s.text.length,from+length.coerceIn(0,WINDOW_CHARS));if(edge(s.text,end))end--
  return EditorWindow(lease,sequence,s.revision,from.toLong(),s.text.substring(from,end),s.text.length,firstLine?:lineAt(s.text,from))
 }
 private suspend fun project(e:Entry,s:EditorSnapshot,w:EditorWindow){
  e.observedOpening=s.observedOrigin?.read?.request
  var highlightFailure:Failure?=null
  val spans=try{if(w.text.isEmpty())emptyList()else e.runtime.withServices{editor.syntax(s.id,SyntaxCursor(s.revision,w.start.toInt()),minOf(8192,w.text.length)).ok().spans.take(4096)}}
   catch(f:CancellationException){update(e){it.copy(source=s.source,window=w,dirty=s.dirty,save=s.save?.screenStatus(),closed=true,busy=false,failure=Failure(FailureCode.DISCONNECTED,"Original runtime cancelled; actual draft retained"))};throw f}
   catch(f:Throwable){highlightFailure=if(f is ScreenFailure)f.failure else Failure(FailureCode.IO,"Lexical highlight unavailable; actual draft remains retained");emptyList()}
  update(e){it.copy(source=s.source,window=w,format=s.format,dirty=s.dirty,canUndo=s.canUndo,canRedo=s.canRedo,historyLimited=s.historyLimited,save=s.save?.screenStatus(),observed=s.observedOrigin?.read?.let{r->r.request.screenStatus(r.observedBytes,r.eofObserved)},syntax=java.util.Collections.unmodifiableList(spans.toList()),busy=false,failure=highlightFailure ?: s.save?.failure?.copy(location=null),
   notice="Lexical highlight limited to first8192 UTF16 units of window; earlier multiline state unavailable"+(if(s.historyLimited)"; older undo history was bounded"else""))}
 }
 /** Separate explicit mode, never a fallback from failed strong open/editable import.
  * Full original metadata and interpretation are frozen before Application dispatch. */
 suspend fun prepareObserved(request:ObservedReadRequest,purpose:ObservedEditorPurpose,
  choice:EncodingChoice=EncodingChoice.AutoUnicode):Outcome<EditorDocumentHandle>{
  val frozen:ObservedReadRequest;val encoding:EncodingChoice
  try{
   frozen=request.owned();require(frozen.maxObservedBytes in 1..(64L*1024*1024+if(purpose==ObservedEditorPurpose.EDITABLE_DRAFT)1 else 0)&&frozen.offsetBytes==0L)
   encoding=when(choice){is EncodingChoice.Legacy->{require(choice.charsetName.length<=128);choice.copy()};else->choice}
  }catch(_:IllegalArgumentException){return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Observed opening requires an exact bounded choice"))}
  return acquire{ready->
   val runtime=requestedRuntime()
   runtime.withServices{
    if(purpose==ObservedEditorPurpose.EDITABLE_DRAFT){
     val id=acquisition.withLock{
      if(editor.drafts().ok().size>=256)throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Private draft capacity256 reached; restore existing drafts"))
      editor.openObservedDraft(frozen,encoding).ok()
     }
     val s=editor.snapshot(id).ok();val h=EditorDocumentHandle(uuid())
     val e=Entry(runtime,id,EditorDocumentState(h,s.source,id,EditorMode.EDITABLE,window(s),
      readConsent=EditorReadConsent(frozen.maxObservedBytes,0),observed=frozen.screenStatus()))
     register(e);project(e,s,e.state.window);ready.complete(Outcome.Success(h))
    }else{
     val h=EditorDocumentHandle(uuid());val mode=if(purpose==ObservedEditorPurpose.HEX_VIEWER)EditorMode.HEX_VIEWER else EditorMode.TEXT_VIEWER
     val e=Entry(runtime,null,EditorDocumentState(h,ObservedObject(frozen.source.location,frozen.source.expected.evidence),null,mode,
      EditorWindow(uuid(),0,0,0,"",null),viewerLimit=frozen.maxObservedBytes,busy=true,observed=frozen.screenStatus(),
      notice="Explicit non-snapshot observed read; original facts retained; content cap is not wire cost"))
     e.observedOpening=frozen
     e.producer=currentCoroutineContext()[Job]
     try{
      val viewer=editor.openObservedViewer(frozen){actual->e.ownedViewer=actual;register(e)}.ok()
      ready.complete(Outcome.Success(h));stream(e,null,encoding,frozen.maxObservedBytes,viewer)
     }catch(error:Throwable){
      if(e.ownedViewer!=null)fail(e,error)
      throw error
     }
    }
   }
  }
 }
 /** Explicit new acquisition from0 with a fresh cost choice. Retains ALL original source
  * facts/interpretation; a changed source refuses rather than refreshing failed expectations. */
 suspend fun reopenObserved(handle:EditorDocumentHandle,acceptedAt:java.time.Instant,maximumBytes:Long,
  choice:EncodingChoice=EncodingChoice.AutoUnicode):Outcome<EditorDocumentHandle>{
  val old=try{entry(handle)}catch(f:ScreenFailure){return Outcome.Failed(f.failure)}
  val original=old.observedOpening ?: return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original full observed opening is unavailable"))
  val purpose=when(old.state.mode){EditorMode.EDITABLE->ObservedEditorPurpose.EDITABLE_DRAFT;EditorMode.TEXT_VIEWER->ObservedEditorPurpose.TEXT_VIEWER;EditorMode.HEX_VIEWER->ObservedEditorPurpose.HEX_VIEWER}
  if(maximumBytes<0)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Negative observed content cap"))
  return prepareObserved(original.copy(acceptedAt=acceptedAt,maxObservedBytes=maximumBytes),purpose,choice)
 }
 @Volatile private var disposed=false

 private suspend fun acquire(build:suspend(CompletableDeferred<Outcome<EditorDocumentHandle>>)->Unit):Outcome<EditorDocumentHandle>{
  if(disposed)return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"Editor screen owner closed"))
  try{reserve()}catch(f:ScreenFailure){return Outcome.Failed(f.failure)}
  val ready=CompletableDeferred<Outcome<EditorDocumentHandle>>()
  ready.invokeOnCompletion{synchronized(lock){opening--}}
  val producer=scope.launch{try{build(ready)}catch(f:Throwable){if(!ready.isCompleted)ready.complete(Outcome.Failed(if(f is ScreenFailure)f.failure else Failure(FailureCode.IO,"Editor acquisition unavailable; actual drafts remain inspectable")))}}
  producer.invokeOnCompletion{if(!ready.isCompleted)ready.complete(Outcome.Failed(Failure(FailureCode.DISCONNECTED,"Editor screen acquisition ended; actual drafts retained")))}
  return ready.await() // caller cancellation never discards an Application-registered owner
 }
 suspend fun prepareOpen(source:SourceObject,consent:EditorReadConsent,choice:EncodingChoice=EncodingChoice.AutoUnicode):Outcome<EditorDocumentHandle>{
  val selected=source.copy();val ownedConsent=consent.copy();val encoding=when(choice){is EncodingChoice.Legacy->choice.copy();else->choice}
  return acquire{ready->
   val(runtime,configuration)=requested();val configured=configuration.editor
   if(ownedConsent.maximumOpenBytes<configured.editingBytes.toLong()+1)throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Editable opening requires consent for configured limit+1 bytes; viewer reread has its separate cap"))
   runtime.withServices{
    val opened=acquisition.withLock{
     if(editor.drafts().ok().size>=256)throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Private draft capacity256 reached; restore existing drafts; pruning requires separate explicit support"))
     editor.open(selected,encoding).ok()
    }
    when(opened){
     is OpenedDocument.Editable->{val s=editor.snapshot(opened.id).ok();val h=EditorDocumentHandle(uuid());val e=Entry(runtime,s.id,EditorDocumentState(h,s.source,s.id,EditorMode.EDITABLE,window(s),readConsent=ownedConsent));register(e);project(e,s,e.state.window);ready.complete(Outcome.Success(h))}
     is OpenedDocument.ReadOnly->{
      val h=EditorDocumentHandle(uuid());val mode=if(opened.reason in setOf(ReadOnlyReason.BINARY,ReadOnlyReason.INVALID_ENCODING))EditorMode.HEX_VIEWER else EditorMode.TEXT_VIEWER
      val e=Entry(runtime,null,EditorDocumentState(h,opened.viewer.source,null,mode,EditorWindow(uuid(),0,0,0,"",null),viewerLimit=ownedConsent.maximumViewerBytes,readConsent=ownedConsent,notice="Read-only: ${opened.reason}; observed-content cap, not wire cost",busy=true));e.producer=currentCoroutineContext()[Job];register(e);ready.complete(Outcome.Success(h))
      stream(e,opened.viewer,encoding,ownedConsent.maximumViewerBytes)
     }
    }
   }
  }
 }
 suspend fun restoreDraft(id:DraftId):Outcome<EditorDocumentHandle>{
  val actual=DraftId(id.value)
  val runtime=try{requestedRuntime()}catch(f:Throwable){return Outcome.Failed(if(f is ScreenFailure)f.failure else Failure(FailureCode.IO,"Runtime unavailable"))}
  synchronized(lock){entries.values.firstOrNull{it.draft==actual&&it.runtime===runtime&&!it.state.closed}?.let{return Outcome.Success(it.state.handle)}}
  return acquire{ready->runtime.withServices{
   val s=editor.snapshot(actual).ok();val h=EditorDocumentHandle(uuid());val e=Entry(runtime,actual,EditorDocumentState(h,s.source,actual,EditorMode.EDITABLE,window(s)));register(e)
   val saved=s.save
   if(saved?.state==SaveState.PREPARED&&saved.observedAuthorization!=null){
    // Live issuer lookup only, never adoption from reopened pathname/hash/request equality.
    val retained=editor.preparedObservedSaves().singleOrNull{it.draft==actual&&it.inputId==saved.input.id&&!it.wasAttemptedByService}
    val c=jobCustody;val lease=custodyLease
    if(retained!=null&&c!=null&&lease!=null){
     e.preparedSave=retained
     val gate=EditorObservedAdmission(c,lease,retained){facts->update(e){it.copy(admission=facts)}};e.admission=gate
     update(e){it.copy(preparedSave=EditorPreparedSaveFacts(retained.token,retained.draftRevision,
      EditorPrivateInputSummary(retained.inputId,retained.inputBytes,retained.inputDigest),retained.policy),admission=gate.snapshot())}
    }
   }
   project(e,s,e.state.window);ready.complete(Outcome.Success(h))
  }}
 }
 suspend fun drafts():Outcome<List<DraftId>> = try{Outcome.Success(requestedRuntime().withServices{editor.drafts().ok().toList()})}catch(f:Throwable){Outcome.Failed(if(f is ScreenFailure)f.failure else Failure(FailureCode.IO,"Actual drafts unavailable"))}
 /** Pure caller-data snapshot before queueing. Exact new target choice is independent of
  * non-atomic policy; failed original checks are never replaced with weaker observations. */
 suspend fun prepareObservedSave(handle:EditorDocumentHandle,policy:SavePolicy,
  consent:ObservedPathConsent):Outcome<EditorPreparedSaveFacts>{
  if(policy!=SavePolicy.EXPLICIT_NON_ATOMIC_RISK)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Atomic observed save unavailable; separate explicit non-atomic choice required"))
  val frozen=try{
   val i=consent.sources.iterator();require(i.hasNext());val first=i.next();require(!i.hasNext())
   val source=ObservedReadRequest(first,consent.acceptedAt,1).owned().source
   val parent=requireNotNull(consent.parent)
   val p=ObservedReadRequest(ObservedPathSource(parent.location,parent.expected),consent.acceptedAt,1).owned().source
   consent.copy(sources=java.util.Collections.singletonList(source),parent=ObservedPathDirectory(p.location,p.expected))
  }catch(_:IllegalArgumentException){return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Per-save observed target choice exceeds bound"))}
  if(disposed)return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"Editor screen owner closed"))
  val reply=CompletableDeferred<Outcome<EditorPreparedSaveFacts>>()
  val task=Task(work={
   var current:Entry?=null
   try{
    if(disposed)throw ScreenFailure(Failure(FailureCode.DISCONNECTED,"Editor screen owner closed before preparation"))
    val e=entry(handle);current=e
    val id=e.draft ?: throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Viewer cannot become a save source"))
    if(e.state.rejectedBuffer!=null)throw ScreenFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Resolve retained native edits before preparing save"))
    update(e){it.copy(busy=true)}
    val data=e.runtime.withServices{
     val c=jobCustody ?: throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Original runtime admission custody unavailable"))
     val lease=custodyLease ?: throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Original runtime admission lease unavailable"))
     c.ready(lease).ok()
     val prepared=editor.prepareObservedSave(id,policy,frozen).ok()
     // Actual owner/bridge registered BEFORE this inner task's cancellable scalar delivery.
     e.preparedSave=prepared
     val gate=EditorObservedAdmission(c,lease,prepared){facts->update(e){it.copy(admission=facts)}}
     e.admission=gate
     val status=EditorSaveStatus(SaveState.PREPARED,prepared.draftRevision,null,prepared.policy,
      EditorPrivateInputSummary(prepared.inputId,prepared.inputBytes,prepared.inputDigest),null)
     val facts=EditorPreparedSaveFacts(prepared.token,status.draftRevision,status.input,status.policy)
     update(e){it.copy(save=status,preparedSave=facts,admission=gate.snapshot(),busy=false,failure=null)}
     facts
    }
    reply.complete(Outcome.Success(data))
   }catch(error:Throwable){current?.let{fail(it,error)};reply.complete(Outcome.Failed(if(error is ScreenFailure)error.failure else Failure(FailureCode.IO,"Observed preparation unavailable; actual private inputs retained")))}
  },cancelOnShutdown=true)
  if(!tasks.trySend(task).isSuccess)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Editor action queue is full"))
  return reply.await() // cancellation detaches caller only; actual prepared owner remains registered
 }
 /** Original document/runtime only. Caller cancellation detaches its reply while the
  * Application task and actual engine disposition remain retained. */
 private suspend fun <T> privateCopyAction(handle:EditorDocumentHandle,action:suspend RuntimeServices.(Entry)->T):Outcome<T>{
  if(disposed)return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"Editor screen owner closed"))
  val reply=CompletableDeferred<Outcome<T>>()
  val task=Task(work={
   var current:Entry?=null
   try{
    val e=entry(handle);current=e
    if(disposed||e.state.closed)throw ScreenFailure(Failure(FailureCode.DISCONNECTED,"Original document/runtime is closed"))
    if(e.state.rejectedBuffer!=null)throw ScreenFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Resolve retained native edits before private-copy disposition"))
    update(e){it.copy(busy=true)}
    val result=e.runtime.withServices{action(e)}
    update(e){it.copy(busy=false)};reply.complete(Outcome.Success(result))
   }catch(error:Throwable){current?.let{fail(it,error)};reply.complete(Outcome.Failed(if(error is ScreenFailure)error.failure else Failure(FailureCode.IO,"Private-copy operation needs attention; original custody retained")))}
  })
  if(!tasks.trySend(task).isSuccess)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Editor action queue is full"))
  return reply.await()
 }
 suspend fun privateInputCopies(handle:EditorDocumentHandle):Outcome<List<PrivateInputFacts>> = privateCopyAction(handle){e->
  val draft=e.draft ?: throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Viewer has no private save copies"))
  java.util.Collections.unmodifiableList(editor.privateInputLedger().filter{it.draft==draft}.take(64))
 }
 suspend fun privateInputPreparations(handle:EditorDocumentHandle):Outcome<List<EditorInputSnapshot>> = privateCopyAction(handle){e->
  val draft=e.draft?:throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Viewer has no editor preparations"))
  java.util.Collections.unmodifiableList(editor.inputPreparationAttention(draft).take(64))
 }
 suspend fun recoverPrivateInputPreparation(handle:EditorDocumentHandle,ownerId:String):Outcome<PrivateInputFacts> = privateCopyAction(handle){e->
  val draft=e.draft?:throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Viewer has no editor preparations"))
  if(editor.inputPreparationAttention(draft).none{it.id==ownerId})
   throw ScreenFailure(Failure(FailureCode.CHANGED,"Preparation belongs to another document or issuer"))
  editor.recoverInputPreparation(ownerId).ok().also{facts->
   if(facts.draft!=draft)throw ScreenFailure(Failure(FailureCode.CHANGED,"Recovered copy belongs to another document"))
  }
 }
 suspend fun settlePrivateInputPreparation(handle:EditorDocumentHandle,ownerId:String):Outcome<Unit> = privateCopyAction(handle){e->
  val draft=e.draft?:throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Viewer has no editor preparations"))
  if(editor.inputPreparationAttention(draft).none{it.id==ownerId})
   throw ScreenFailure(Failure(FailureCode.CHANGED,"Preparation belongs to another document or issuer"))
  editor.settleUnstartedInputPreparation(ownerId).ok()
 }
 suspend fun reviewPrivateInputCopy(handle:EditorDocumentHandle,inputId:String):Outcome<EditorPrivateCopyReview> = privateCopyAction(handle){e->
  synchronized(lock){
   privateCopyReviews.values.firstOrNull{it.handle==handle&&it.runtime===e.runtime&&it.facts.inputId==inputId}?.let{return@privateCopyAction it}
   if(privateCopyReviews.size>=16)throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Original private-copy review custody is full; close an actual unused review"))
  }
  if(editor.privateInputLedger().none{it.inputId==inputId&&it.draft==e.draft})throw ScreenFailure(Failure(FailureCode.CHANGED,"Private copy belongs to another document"))
  val actual=editor.reviewPrivateInputDisposition(inputId).ok()
  val review=EditorPrivateCopyReview(this@EditorScreenModel,handle,e.runtime,actual)
  synchronized(lock){privateCopyReviews[review.token]=review} // Capture actual reference before validation/delivery.
  if(actual.facts.draft!=e.draft)throw ScreenFailure(Failure(FailureCode.CHANGED,"Private copy belongs to another document"))
  review
 }
 /** Enqueue on the Application actor synchronously before Activity cancellation. Only
  * unused review metadata can retire; original input/task custody is unchanged. */
 fun releasePrivateInputCopyReview(review:EditorPrivateCopyReview):Boolean{
  if(disposed)return false
  return tasks.trySend(Task(work={
   val actual=synchronized(lock){review.owner===this@EditorScreenModel&&privateCopyReviews[review.token]===review}
   if(actual){
    try{val closed=review.runtime.withServices{editor.closePrivateInputReview(review.actual).ok()};if(closed)synchronized(lock){privateCopyReviews.remove(review.token)}}
    catch(_:Throwable){/* Original review remains retained; no new facade/issuer is adopted. */}
   }
  })).isSuccess
 }
 suspend fun closePrivateInputCopyReview(review:EditorPrivateCopyReview):Outcome<Boolean> = privateCopyAction(review.handle){
  synchronized(lock){if(review.owner!==this@EditorScreenModel||privateCopyReviews[review.token]!==review)return@privateCopyAction false}
  val closed=editor.closePrivateInputReview(review.actual).ok()
  if(closed)synchronized(lock){privateCopyReviews.remove(review.token)};closed
 }
 suspend fun discardPrivateInputCopy(review:EditorPrivateCopyReview,acceptedAt:java.time.Instant,acceptLoss:Boolean):Outcome<PrivateInputDispositionReceipt> = privateCopyAction(review.handle){e->
  synchronized(lock){if(review.owner!==this@EditorScreenModel||privateCopyReviews[review.token]!==review)throw ScreenFailure(Failure(FailureCode.CHANGED,"Private-copy review is stale or foreign"))}
  val receipt=editor.discardPrivateInput(review.actual,ExplicitPrivateInputDiscard(acceptedAt,acceptLoss)).ok()
  synchronized(lock){privateCopyReviews.remove(review.token)}
  if(e.preparedSave?.inputId==receipt.inputId){e.preparedSave=null;e.admission=null;update(e){it.copy(preparedSave=null,admission=null)}}
  val state=editor.snapshot(requireNotNull(e.draft)).ok();project(e,state,window(state,e.state.window.start.toInt()))
  receipt
 }
 suspend fun reconcilePrivateInputCopy(handle:EditorDocumentHandle,inputId:String):Outcome<PrivateInputDispositionReceipt> = privateCopyAction(handle){e->
  val facts=editor.privateInputLedger().singleOrNull{it.inputId==inputId&&it.draft==e.draft}
   ?: throw ScreenFailure(Failure(FailureCode.CHANGED,"Private copy belongs to another document"))
  val receipt=editor.reconcilePrivateInputDisposition(facts.inputId).ok()
  if(e.preparedSave?.inputId==receipt.inputId){e.preparedSave=null;e.admission=null;update(e){it.copy(preparedSave=null,admission=null)}}
  val state=editor.snapshot(requireNotNull(e.draft)).ok();project(e,state,window(state,e.state.window.start.toInt()));receipt
 }
 fun dispatch(action:EditorAction):Boolean{
  if(disposed)return false
  val frozen=when(action){is EditorAction.Edit->action.copy();is EditorAction.Find->action.copy(query=when(val q=action.query){is FindQuery.Literal->q.copy();is FindQuery.BoundedRegex->q.copy()});is EditorAction.Replace->action.copy(expected=action.expected.copy(ranges=java.util.Collections.unmodifiableList(action.expected.ranges.take(4097))));else->action}
  val invalid=when(frozen){is EditorAction.Edit->frozen.before.length>WINDOW_CHARS||frozen.after.length>WINDOW_CHARS
   is EditorAction.Find->when(val q=frozen.query){is FindQuery.Literal->q.text.length !in 1..8192;is FindQuery.BoundedRegex->q.pattern.length !in 1..256}
   is EditorAction.Replace->frozen.replacement.length>WINDOW_CHARS||frozen.expected.ranges.size>4096
   is EditorAction.SubmitObserved->frozen.preparedToken.length!=36;else->false}
  if(invalid){val h=when(frozen){is EditorAction.Edit->frozen.handle;is EditorAction.Find->frozen.handle;is EditorAction.Replace->frozen.handle;else->null};h?.let{runCatching{update(entry(it)){state->state.copy(failure=Failure(FailureCode.INVALID_INPUT,"Editor action exceeds its bounded input limit"))}}};return false}
  if(tasks.trySend(Task(work={process(frozen)},cancelOnShutdown=frozen is EditorAction.SubmitObserved)).isSuccess)return true
  if(frozen is EditorAction.Edit)runCatching{val e=entry(frozen.handle);rejected(e,frozen);update(e){it.copy(failure=Failure(FailureCode.UNSUPPORTED,"Editor action queue full; newest native buffer retained for attention"))}}
  return false
 }
 suspend fun awaitIdle(){val done=CompletableDeferred<Unit>();tasks.send(Task({},done));done.await()}
 private fun rejected(e:Entry,a:EditorAction.Edit){update(e){val old=it.rejectedEdit
  if(old?.lease==a.lease&&old.sequence>a.sequence)it
  else{val held=if(old?.lease==a.lease&&old.sequence<a.sequence)a.copy(before=old.before,windowStart=old.windowStart)else a;it.copy(rejectedBuffer=held.after,rejectedEdit=held)}
 }}
 private suspend fun process(a:EditorAction){
  val handle=when(a){is EditorAction.Edit->a.handle;is EditorAction.Undo->a.handle;is EditorAction.Redo->a.handle;is EditorAction.GoToLine->a.handle;is EditorAction.WindowAt->a.handle;is EditorAction.Find->a.handle;is EditorAction.Replace->a.handle;is EditorAction.Format->a.handle;is EditorAction.Newlines->a.handle;is EditorAction.Save->a.handle;is EditorAction.Reconcile->a.handle;is EditorAction.NextPage->a.handle;is EditorAction.DiscardRejected->a.handle;is EditorAction.RetryRejected->a.handle;is EditorAction.SubmitObserved->a.handle}
  val e=try{entry(handle)}catch(_:ScreenFailure){return}
  try{
   if(a is EditorAction.DiscardRejected){update(e){it.copy(rejectedBuffer=null,rejectedEdit=null,failure=null,window=it.window.copy(lease=uuid(),sequence=0))};return}
   if(a is EditorAction.RetryRejected){
    val candidate=e.state.rejectedEdit?:throw ScreenFailure(Failure(FailureCode.NOT_FOUND,"No retained native edit"))
    if(candidate.lease!=a.lease||candidate.sequence!=a.sequence)throw ScreenFailure(Failure(FailureCode.CHANGED,"Retained native edit changed; inspect latest buffer"))
    val id=e.draft?:throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Read-only document cannot apply pending edits"))
    val s=e.runtime.withServices{
     val current=editor.snapshot(id).ok();val start=candidate.windowStart
     if(start<0||start>current.text.length||candidate.before.length>current.text.length-start||current.text.substring(start.toInt(),start.toInt()+candidate.before.length)!=candidate.before)
      throw ScreenFailure(Failure(FailureCode.CHANGED,"Retained edit's original window changed; no automatic replacement"))
     editor.edit(id,TextRange(start.toInt(),start.toInt()+candidate.before.length),candidate.after).ok()
    }
    project(e,s,window(s,candidate.windowStart.toInt(),length=candidate.after.length))
    update(e){if(it.rejectedEdit==candidate)it.copy(rejectedBuffer=null,rejectedEdit=null)else it};return
   }
   if(a is EditorAction.NextPage){if(e.producer?.isActive!=true||!e.state.pageReady)throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"No pending viewer page; explicit reopening repeats content cost"));e.demand.trySend(Unit);return}
   if(a is EditorAction.SubmitObserved){
    if(disposed)throw ScreenFailure(Failure(FailureCode.DISCONNECTED,"Editor screen owner closed before submission"))
    if(e.state.rejectedBuffer!=null)throw ScreenFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Resolve retained native edits before submission"))
    val prepared=e.preparedSave ?: throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"No actual prepared input retained in this screen generation"))
    val gate=e.admission ?: throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Original admission bridge unavailable"))
    if(prepared.token!=a.preparedToken)throw ScreenFailure(Failure(FailureCode.CHANGED,"Prepared input selection changed"))
    update(e){it.copy(busy=true)}
    val s=e.runtime.withServices{editor.submitObservedSave(prepared){request->gate.submit(this,request)}.ok()}
    project(e,s,window(s,e.state.window.start.toInt(),length=e.state.window.text.length));observeSave(e,s);return
   }
   val id=e.draft?:throw ScreenFailure(Failure(FailureCode.UNSUPPORTED,"Read-only viewer; no edit/save conversion"));update(e){it.copy(busy=true)}
   val before=e.state.window
   val s=e.runtime.withServices{
    if(a is EditorAction.Save&&e.state.rejectedBuffer!=null)throw ScreenFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Resolve retained native edits before saving the actual draft"))
    if(a is EditorAction.Edit){
     if(a.lease!=before.lease||a.sequence!=before.sequence+1||a.before!=before.text||a.windowStart!=before.start||editor.snapshot(id).ok().revision!=before.revision){rejected(e,a);throw ScreenFailure(Failure(FailureCode.CHANGED,"Native buffer lease/revision changed; rejected buffer retained"))}
     if(a.before==a.after)return@withServices editor.snapshot(id).ok()
     var lo=0;while(lo<minOf(a.before.length,a.after.length)&&a.before[lo]==a.after[lo])lo++
     while(edge(a.before,lo)||edge(a.after,lo))lo--
     var old=a.before.length;var new=a.after.length;while(old>lo&&new>lo&&a.before[old-1]==a.after[new-1]){old--;new--}
     while(edge(a.before,old)||edge(a.after,new)){old++;new++}
     editor.edit(id,TextRange(before.start.toInt()+lo,before.start.toInt()+old),a.after.substring(lo,new)).ok()
    }else when(a){
     is EditorAction.Undo->editor.undo(id).ok();is EditorAction.Redo->editor.redo(id).ok()
     is EditorAction.Format->editor.changeFormat(id,a.format).ok();is EditorAction.Newlines->editor.changeNewlines(id,a.newline).ok()
     is EditorAction.Save->editor.save(id,a.policy).ok();is EditorAction.Reconcile->{
      val current=editor.snapshot(id).ok();val saved=current.save
      if(saved?.state==SaveState.PREPARED)current else{
       if(saved?.observedAuthorization!=null&&saved.jobId==null){
        val actual=e.admission?.reconcile()?.ok() ?: throw ScreenFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original actual invocation witness unavailable; never infer by equality"))
        val prepared=e.preparedSave ?: throw ScreenFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original prepared owner unavailable"))
        editor.confirmObservedAdmission(prepared,actual).ok()
       }
       editor.reconcileSave(id).ok()
      }
     }
     is EditorAction.Find->{val found=editor.find(id,a.query).ok();update(e){it.copy(findQuery=a.query,find=found.copy(ranges=java.util.Collections.unmodifiableList(found.ranges.toList())),notice=if(found.documentExhaustive)"Document literal matches"else"NONEXHAUSTIVE fixed8192-unit regex windows; boundary matches may be missed",busy=false)};return@withServices editor.snapshot(id).ok()}
     is EditorAction.Replace->{val found=a.expected;if(found!=e.state.find)throw ScreenFailure(Failure(FailureCode.CHANGED,"Chosen find results changed; replacement refused"));if(a.explicitWindowScope)editor.replaceWindowMatches(id,found,a.replacement).ok()else editor.replaceFound(id,found,a.replacement).ok()}
     else->editor.snapshot(id).ok()
    }
   }
   val w=when(a){
    is EditorAction.Edit->window(s,before.start.toInt(),before.lease,a.sequence,a.after.length,before.firstLine).copy(selectionStart=a.caret.coerceIn(0,a.after.length),selectionEnd=a.caret.coerceIn(0,a.after.length))
    is EditorAction.GoToLine->{val offset=e.runtime.withServices{editor.goToLine(id,a.line).ok()};window(s,offset,firstLine=a.line)}
    is EditorAction.WindowAt->window(s,a.offset)
    is EditorAction.Save,is EditorAction.Reconcile,is EditorAction.Find->window(s,before.start.toInt(),before.lease,before.sequence,before.text.length,before.firstLine)
    else->window(s,before.start.toInt(),firstLine=before.firstLine)
   }
   val find=e.state.find;val notice=e.state.notice;project(e,s,w)
   if(a is EditorAction.Edit)update(e){if(it.rejectedEdit?.lease==a.lease&&it.rejectedEdit.sequence==a.sequence)it.copy(rejectedBuffer=null,rejectedEdit=null)else it}
   if(a is EditorAction.Find)update(e){it.copy(find=find,notice=notice)}
   if(a is EditorAction.Save||a is EditorAction.Reconcile)observeSave(e,s)
  }catch(f:Throwable){if(a is EditorAction.Edit)rejected(e,a);fail(e,f)}
 }
 private suspend fun observeSave(e:Entry,s:EditorSnapshot){
  val save=s.save?:return;val id=save.jobId?:return
  if(save.state in setOf(SaveState.COMPLETED,SaveState.NEEDS_ATTENTION)||(e.observedJob==id&&e.observer?.isActive==true))return
  e.observer?.cancelAndJoin();e.observedJob=id
  e.observer=scope.launch{try{e.runtime.withServices{files.observeJob(id){job->
   update(e){it.copy(notice="Actual save job: ${job.state}; not saved until verified reconciliation")}
   if(job.state in setOf(JobState.COMPLETED,JobState.NEEDS_ATTENTION,JobState.FAILED,JobState.CANCELLED,JobState.PARTIALLY_COMPLETED))dispatch(EditorAction.Reconcile(e.state.handle))
  }.ok()}}catch(f:Throwable){fail(e,f)}}
 }
 private suspend fun stream(e:Entry,viewer:StreamedViewer?,choice:EncodingChoice,maximum:Long,observed:ObservedViewerSession?=null){
  val page=StringBuilder();var start=0L;var offset=0L;var firstLine=1L;var line=1L;var previousCR=false
  suspend fun deliver(wait:Boolean){val text=page.toString();update(e){it.copy(window=EditorWindow(uuid(),0,0,start,text,null,firstLine),busy=false,pageReady=wait)};if(wait){e.demand.receive();page.setLength(0);start=offset;firstLine=line;update(e){it.copy(pageReady=false,busy=true)}}}
  try{
   val progress:(Long)->Unit={n->update(e){it.copy(viewerBytes=n,observed=it.observed?.copy(observedBytes=n))}}
   val emitBytes:suspend(ByteArray)->Unit={bytes->
    start=offset;page.setLength(0);for(i in bytes.indices step 16){page.append("%016x  ".format(offset+i));page.append(bytes.copyOfRange(i,minOf(bytes.size,i+16)).joinToString(" "){"%02x".format(it)});page.append('\n')};offset+=bytes.size;deliver(true)
   }
   val emitText:suspend(ViewerTextChunk)->Unit={chunk->
    var at=0
    while(at<chunk.text.length){var n=minOf(WINDOW_CHARS-page.length,chunk.text.length-at);if(edge(chunk.text,at+n))n--;if(n==0){deliver(true);continue};page.append(chunk.text,at,at+n);for(i in at until at+n)when(chunk.text[i]){'\r'->{line++;previousCR=true};'\n'->{if(!previousCR)line++;previousCR=false};else->previousCR=false};at+=n;offset+=n;if(page.length==WINDOW_CHARS)deliver(true)}
   }
   val result:Outcome<*> = if(e.state.mode==EditorMode.HEX_VIEWER){
    if(observed!=null)observed.bytes(4096,progress,emitBytes)else requireNotNull(viewer).bytes(4096,maximum,progress,emitBytes)
   }else if(observed!=null)observed.text(choice,progress,emitText)else requireNotNull(viewer).text(choice,maximum,progress,emitText)
   if(page.isNotEmpty())deliver(false)
   val received=(result as? Outcome.Success)?.value as? ObservedViewerReadResult
   val eof=result is Outcome.Success&&(observed==null||received?.complete==true)
   update(e){it.copy(busy=false,pageReady=false,eof=eof,observed=it.observed?.copy(eofObserved=eof),
    failure=(result as? Outcome.Failed)?.failure ?: if(received?.termination==ObservedViewerTermination.BYTE_LIMIT)Failure(FailureCode.UNSUPPORTED,"Observed content limit reached; partial result, EOF not established")else null)}
  }catch(f:CancellationException){update(e){it.copy(busy=false,pageReady=false,closed=true,failure=Failure(FailureCode.DISCONNECTED,"Original runtime/reader closed; reopen explicitly with fresh consent"))};throw f}
   catch(f:Throwable){fail(e,f)}
 }
 suspend fun shutdown()=shutdownMutex.withLock{
  if(shutdownFailed)throw ScreenFailure(Failure(FailureCode.IO,"Editor screen shutdown retained attention"))
  if(disposed)return@withLock
  synchronized(lock){disposed=true}
  try{
   // Cancel only the currently owned preparation/admission child, not the queue actor,
   // other documents' clients or caller scope. Queued such effects refuse before IO.
   synchronized(lock){currentTask?.takeIf{it.first.cancelOnShutdown}?.second}?.cancelAndJoin()
   awaitIdle()
   for(handle in documents.value.keys.toList())close(handle)
   tasks.close();scope.coroutineContext[Job]!!.cancelAndJoin();synchronized(lock){entries.clear();publish()}
  }catch(f:Throwable){shutdownFailed=true;throw f}
 }
 suspend fun close(handle:EditorDocumentHandle){
  val done=CompletableDeferred<Unit>();tasks.send(Task({val e=synchronized(lock){entries[handle]};if(e!=null){e.producer?.cancelAndJoin();e.observer?.cancelAndJoin();
   val admission=e.admission?.snapshot()
   if(admission?.phase in setOf(EditorAdmissionPhase.SUBMITTING,EditorAdmissionPhase.UNKNOWN)||
    (admission?.phase==EditorAdmissionPhase.ADMITTED&&e.state.save?.jobId==null))
    throw ScreenFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original observed admission remains unresolved; concrete screen/input custody retained"))
   e.ownedViewer?.closeAndJoin()?.ok();synchronized(lock){entries.remove(handle);publish()}}},done));done.await()
 }
}
