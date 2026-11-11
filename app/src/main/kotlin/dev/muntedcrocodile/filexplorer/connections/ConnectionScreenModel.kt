package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

/** Requested-only Application custody. Actions freeze/register synchronously BEFORE their lazy
 * IO job starts: secret ownership does not depend on an Activity coroutine ever being scheduled. */
class ConnectionScreenModel(private val owner:ApplicationRuntimeOwner){
 companion object{const val MAX_SCREENS=4;const val MAX_ACTIONS=8;const val MAX_HISTORY=32;const val MAX_IMPORTS=4;const val MAX_IMPORT_BYTES=2097152;const val MAX_SELECTIONS=8}
 private class Screen(val runtime:ApplicationRuntime,var state:ConnectionScreenSnapshot,var savedProfiles:Map<String,SavedConnection>){
  val actions=linkedMapOf<ConnectionActionHandle,Action>();val imports=linkedMapOf<ConnectionImportHandle,ImportedConnectionBytes>()
  lateinit var observer:Job;var closing=false
 }
 private class Action(val screen:Screen,var state:ConnectionActionSnapshot,val input:AutoCloseable?,val reservation:Int){lateinit var job:Job;var recorded=false}
 private data class Completion(val context:ConnectionAccountContext?=null,val route:RemoteRouteHandle?=null,val imported:ConnectionImportHandle?=null,val selection:ConnectionSelectionHandle?=null,val root:DirectoryEntry?=null,val openedTab:TabId?=null)
 private class Rejected(val code:ConnectionCode):Exception()
 private val lock=Any();private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val screens=linkedMapOf<ConnectionScreenHandle,Screen>();private var opening=0;private var active=0;private var importReservations=0;private var importOpenings=0;private var closed=false
 private val mutable=MutableStateFlow<Map<ConnectionScreenHandle,ConnectionScreenSnapshot>>(emptyMap())
 val states:StateFlow<Map<ConnectionScreenHandle,ConnectionScreenSnapshot>> = mutable.asStateFlow()
 private fun id()=UUID.randomUUID().toString()
 private fun failed(code:FailureCode,message:String)=Outcome.Failed(Failure(code,message))
 private fun reject(code:ConnectionCode):Nothing=throw Rejected(code)
 private fun publish(){mutable.value=java.util.Collections.unmodifiableMap(screens.mapValues{it.value.state})}
 private fun update(s:Screen,change:(ConnectionScreenSnapshot)->ConnectionScreenSnapshot){synchronized(lock){if(screens[s.state.id]===s){s.state=change(s.state);publish()}}}
 private fun actionState(a:Action,change:(ConnectionActionSnapshot)->ConnectionActionSnapshot){synchronized(lock){a.state=change(a.state);update(a.screen){it.copy(actions=java.util.Collections.unmodifiableList(a.screen.actions.values.map{value->value.state}))}}}
 private fun <T> connection(value:ConnectionResult<T>):T=when(value){is ConnectionResult.Success->value.value;is ConnectionResult.Failed->reject(value.code)}
 private fun <T> operation(value:Outcome<T>):T=when(value){is Outcome.Success->value.value;is Outcome.Failed->throw RemoteFailure(value.failure.copy(message="Requested connection operation failed"))}
 private class RemoteFailure(val failure:Failure):Exception()
 private fun profiles(values:List<SavedConnection>):List<NativeSavedConnection>{
  require(values.size<=128);var units=0L
  val rows=values.map{p->val spec=p.spec;units+=512+spec.host.length+spec.root.length+(spec.share?.length?:0)+spec.sshPins.sumOf{it.length.toLong()}+(spec.privateCa()?.size?:0);require(units<=4194304);NativeSavedConnection(p.context,spec.protocol,spec.host,spec.port,spec.share,spec.root,spec.authentication,java.util.Collections.unmodifiableList(spec.sshPins.toList()),p.remembered,spec.exportedAddress(),spec.privateCa()!=null,
    spec.privateCa()?.let{bytes->val imported=connection(PrivateCaImport.supplied(bytes,PrivateCaImport.Intent.EXPLICIT_USER_IMPORT));try{imported.report.publicCaFingerprints}finally{imported.close();bytes.fill(0)}}?:emptyList())}
  return java.util.Collections.unmodifiableList(rows)
 }
 suspend fun prepare():Outcome<ConnectionScreenHandle>{
  currentCoroutineContext().ensureActive();synchronized(lock){if(closed)return failed(FailureCode.DISCONNECTED,"Connection screens closed");if(screens.size+opening>=MAX_SCREENS)return failed(FailureCode.UNSUPPORTED,"Close an owned connection screen first");opening++}
  try{return withContext(Dispatchers.IO){
   when(val opened=owner.open(owner.state.value.configuration?:RuntimeConfiguration())){
    is Outcome.Failed->opened
    is Outcome.Success->{
     val runtime=opened.value
     val initial=runtime.withServices{val saved=connection(connections.list());saved to profiles(saved)}
     synchronized(lock){
      if(closed)return@synchronized failed(FailureCode.DISCONNECTED,"Connection screens closed")
      val handle=ConnectionScreenHandle(id());val s=Screen(runtime,ConnectionScreenSnapshot(handle,profiles=initial.second),initial.first.associateBy{it.id})
      s.observer=scope.launch(start=CoroutineStart.LAZY){observe(s)};screens[handle]=s;publish();s.observer.start();Outcome.Success(handle)
     }
    }
   }
  }}catch(e:CancellationException){throw e}catch(_:Exception){return failed(FailureCode.IO,"Private connection state unavailable; no empty reset or alternate runtime")}
  finally{synchronized(lock){opening--}}
 }
 private suspend fun observe(s:Screen){
  try{s.runtime.withServices{val owned=remotes?:return@withServices
   owned.states.collect{routes->update(s){it.copy(routes=routes)}}
  }}catch(e:CancellationException){if(!s.closing)update(s){it.copy(runtimeAvailable=false,failure=Failure(FailureCode.DISCONNECTED,"Original runtime stopped; reopen explicitly with a new screen"))}}
  catch(_:Exception){if(!s.closing)update(s){it.copy(runtimeAvailable=false,failure=Failure(FailureCode.DISCONNECTED,"Original runtime unavailable; no automatic retry"))}}
 }
 fun setForm(handle:ConnectionScreenHandle,form:ConnectionForm):Outcome<Unit> {
  val frozen=try{form.owned()}catch(_:Exception){return failed(FailureCode.INVALID_INPUT,"Public connection form exceeds bounds")}
  return synchronized(lock){val s=screens[handle]?:return@synchronized failed(FailureCode.NOT_FOUND,"Connection screen not found");if(s.closing)return@synchronized failed(FailureCode.DISCONNECTED,"Connection screen closing");update(s){it.copy(form=frozen)};Outcome.Success(Unit)}
 }
 private fun submit(handle:ConnectionScreenHandle,kind:ConnectionActionKind,context:ConnectionAccountContext?=null,reserve:Int=0,plan:NativeImportPlan?=null,
  freeze:()->AutoCloseable?={null},work:suspend RuntimeServices.(Screen,AutoCloseable?)->Completion):Outcome<ConnectionActionHandle> = synchronized(lock){
  val s=screens[handle]?:return@synchronized failed(FailureCode.NOT_FOUND,"Connection screen not found")
  if(closed||s.closing||!s.state.runtimeAvailable)return@synchronized failed(FailureCode.DISCONNECTED,"Original connection screen/runtime unavailable")
  if(active>=MAX_ACTIONS)return@synchronized failed(FailureCode.UNSUPPORTED,"Connection action bound reached")
  if(reserve>0&&(screens.values.sumOf{it.imports.size}+importOpenings>=MAX_IMPORTS||screens.values.sumOf{it.imports.values.sumOf{data->data.size}}+importReservations+reserve>MAX_IMPORT_BYTES))return@synchronized failed(FailureCode.UNSUPPORTED,"Release an owned import before another acquisition")
  if(s.actions.size>=MAX_HISTORY){val old=s.actions.entries.firstOrNull{!it.value.state.active&&it.value.state.phase!=ConnectionActionPhase.NEEDS_ATTENTION};if(old==null)return@synchronized failed(FailureCode.UNSUPPORTED,"Retained action attention bound reached");s.actions.remove(old.key)}
  val input=try{freeze()}catch(_:Exception){return@synchronized failed(FailureCode.INVALID_INPUT,"Invalid or unavailable bounded action input")}
  val action=Action(s,ConnectionActionSnapshot(ConnectionActionHandle(id()),kind,context,importPlan=plan),input,reserve)
  action.job=scope.launch(start=CoroutineStart.LAZY){execute(action,work)}
  active++;if(reserve>0){importReservations+=reserve;importOpenings++}
  s.actions[action.state.id]=action;actionState(action){it};action.job.invokeOnCompletion{finished(action)};action.job.start();Outcome.Success(action.state.id)
 }
 private fun recordFailure(a:Action,error:Exception){synchronized(lock){
  if(a.recorded)return
  a.recorded=true
  when(error){
   is Rejected->actionState(a){it.copy(phase=if(error.code in setOf(ConnectionCode.AMBIGUOUS,ConnectionCode.RECOVERY_REQUIRED))ConnectionActionPhase.NEEDS_ATTENTION else ConnectionActionPhase.FAILED,code=error.code)}
   is RemoteFailure->actionState(a){it.copy(phase=if(error.failure.code==FailureCode.AMBIGUOUS_OUTCOME)ConnectionActionPhase.NEEDS_ATTENTION else ConnectionActionPhase.FAILED,failure=error.failure)}
   is RuntimeUnavailable->{update(a.screen){it.copy(runtimeAvailable=false)};actionState(a){it.copy(phase=ConnectionActionPhase.FAILED,failure=Failure(FailureCode.DISCONNECTED,"Original runtime closed; prepare a new screen explicitly"))}}
   is IllegalArgumentException->actionState(a){it.copy(phase=ConnectionActionPhase.FAILED,code=ConnectionCode.INVALID)}
   else->actionState(a){it.copy(phase=ConnectionActionPhase.FAILED,failure=Failure(FailureCode.IO,"Original runtime or bounded input unavailable; no automatic replay"))}
  }
 }}
 private suspend fun execute(a:Action,work:suspend RuntimeServices.(Screen,AutoCloseable?)->Completion){
  try{
   actionState(a){it.copy(phase=ConnectionActionPhase.RUNNING)}
   a.screen.runtime.withServices{
    try{
     val actual=work(a.screen,a.input)
     // Capture BOTH actual success and actual failure BEFORE task.await/scalar delivery can
     // be cancelled. In particular an ambiguous committed effect must not become no-effect.
     synchronized(lock){a.recorded=true;actionState(a){it.copy(phase=ConnectionActionPhase.SUCCEEDED,resultingContext=actual.context,route=actual.route,imported=actual.imported,selection=actual.selection,inspectedRoot=actual.root,openedTab=actual.openedTab)}}
    }catch(e:CancellationException){throw e}catch(e:Exception){recordFailure(a,e);throw e}
   }
  }catch(e:CancellationException){if(!synchronized(lock){a.recorded})actionState(a){it.copy(phase=ConnectionActionPhase.CANCELLED,failure=Failure(FailureCode.CANCELLED,"Action cancelled; inspect actual owned routes/imports and committed profile revision before retry"))}}
  catch(e:Exception){recordFailure(a,e)}
 }
 private fun finished(a:Action){
  a.input?.close()
  synchronized(lock){active--;if(a.reservation>0){importReservations-=a.reservation;importOpenings--};if(!a.recorded&&a.job.isCancelled&&a.state.phase in setOf(ConnectionActionPhase.QUEUED,ConnectionActionPhase.RUNNING))actionState(a){it.copy(phase=ConnectionActionPhase.CANCELLED)};actionState(a){it.copy(active=false)}}
 }
 private fun refresh(s:Screen,services:RuntimeServices){
  services.remotes?.refreshContexts();val saved=connection(services.connections.list());val rows=profiles(saved);synchronized(lock){s.savedProfiles=saved.associateBy{it.id};update(s){it.copy(profiles=rows,failure=null)}}
 }
 private fun afterCommit(s:Screen,services:RuntimeServices){
  // A committed revision remains a real successful effect even if displaying the new list
  // fails its separate bounded-read check. Never lose the actual result or replay the edit.
  try{refresh(s,services)}catch(_:Exception){update(s){it.copy(failure=Failure(FailureCode.IO,"Profile operation committed; metadata display unavailable. Inspect actual action revision before retry"))}}
 }
 private fun sourceCost(source:SourceObject):Long {
  fun location(value:Location):Long=when(value){is Location.Local->value.navigationPath.value.length.toLong();is Location.Document->value.documentUri.length.toLong()+value.grantUri.length;is Location.Remote->value.endpoint.id.value.length.toLong()+value.endpoint.host.length+(value.endpoint.share?.length?:0)+value.path.value.length;is Location.Archive->262145}
  val e=source.expected
  return 256+location(source.location)+(e.objectToken?.length?:0)+(e.revisionToken?.length?:0)+((e.sizeBytes as? Metadata.Synthetic)?.explanation?.length?:0)+((e.modified as? Metadata.Synthetic)?.explanation?.length?:0)
 }
 private fun metadataCost(entry:DirectoryEntry):Long {
  fun fact(value:Metadata<*>):Long=64+(if(value is Metadata.Synthetic)value.explanation.length.toLong()else 0)+when(val raw=value.valueOrNull()){is String->raw.length.toLong();is Principal->(raw.name?.length?:0).toLong();is AbsolutePath->raw.value.length.toLong();is java.math.BigInteger->raw.bitLength().toLong()/3+16;else->32}
  val m=entry.metadata
  return sourceCost(SourceObject(entry.location,entry.evidence))+entry.rawName.length+listOf(m.type,m.mode,m.linkCount,m.owner,m.group,m.sizeBytes,m.modified,m.accessed,m.changed,m.created,m.symlinkTarget,m.resolvedLocalPath,m.inode,m.device,m.allocatedBlocks).sumOf(::fact)
 }
 fun refresh(handle:ConnectionScreenHandle)=submit(handle,ConnectionActionKind.REFRESH){s,_->refresh(s,this);Completion()}
 fun saveMetadata(handle:ConnectionScreenHandle,form:ConnectionForm,approval:TrustApproval):Outcome<ConnectionActionHandle>{
  val chosen=try{form.owned()}catch(_:Exception){return failed(FailureCode.INVALID_INPUT,"Bounded public form required")}
  if(approval!=TrustApproval.EXPLICIT_CALLER_APPROVAL)return failed(FailureCode.INVALID_INPUT,"Explicit public trust approval required")
  return submit(handle,ConnectionActionKind.SAVE_METADATA,chosen.context,freeze={
   val s=screens.getValue(handle)
   val ca=when(chosen.caChoice){NativeCaChoice.PLATFORM->null;NativeCaChoice.IMPORTED->{val bytes=s.imports[chosen.ca]?:throw IllegalArgumentException();require(bytes.report.kind==ConnectionImportKind.PRIVATE_CA);bytes.copyBytes()};NativeCaChoice.KEEP_SAVED->{val target=chosen.context?:throw IllegalArgumentException();val saved=s.savedProfiles[target.profileId]?.takeIf{it.context==target}?:throw IllegalArgumentException();saved.spec.privateCa()?:throw IllegalArgumentException()}}
   try{MetadataInput(chosen,ca)}finally{ca?.fill(0)}
  }){s,input->
   val spec=(input as MetadataInput).spec();val p=connection(if(chosen.context==null)connections.create(spec,approval)else connections.replace(chosen.context.profileId,chosen.context.revision,spec,approval))
   afterCommit(s,this);Completion(context=p.context)
  }
 }
 fun replaceCredentials(handle:ConnectionScreenHandle,context:ConnectionAccountContext,username:String,password:CharArray,domain:String="",key:ConnectionImportHandle?=null,passphrase:CharArray?=null,remember:Boolean=false)=submit(handle,ConnectionActionKind.REPLACE_CREDENTIALS,context,freeze={
  val s=screens.getValue(handle);val bytes=key?.let{val owned=s.imports[it]?:throw IllegalArgumentException();require(owned.report.kind==ConnectionImportKind.PRIVATE_KEY);owned.copyBytes()}
  try{CredentialInput(username,password,domain,bytes,passphrase,remember)}finally{bytes?.fill(0)}
 }){s,input->val credentials=input as CredentialInput;val p=credentials.credential().use{connection(connections.replaceCredentials(context.profileId,context.revision,it,credentials.remember))};afterCommit(s,this);Completion(context=p.context)}
 fun forgetCredentials(handle:ConnectionScreenHandle,context:ConnectionAccountContext)=submit(handle,ConnectionActionKind.FORGET_CREDENTIALS,context){s,_->val p=connection(connections.forgetCredentials(context.profileId,context.revision));afterCommit(s,this);Completion(context=p.context)}
 fun forgetProfile(handle:ConnectionScreenHandle,context:ConnectionAccountContext)=submit(handle,ConnectionActionKind.FORGET_PROFILE,context){s,_->connection(connections.forgetProfile(context.profileId,context.revision));afterCommit(s,this);Completion()}
 fun rotate(handle:ConnectionScreenHandle,context:ConnectionAccountContext)=submit(handle,ConnectionActionKind.ROTATE,context){s,_->val p=connection(connections.rotate(context.profileId,context.revision));afterCommit(s,this);Completion(context=p.context)}
 fun connect(handle:ConnectionScreenHandle,context:ConnectionAccountContext)=submit(handle,ConnectionActionKind.CONNECT,context){_,_->Completion(route=operation((remotes?:throw RemoteFailure(Failure(FailureCode.UNSUPPORTED,"Remote routes unavailable"))).connect(context)))}
 fun disconnect(handle:ConnectionScreenHandle,route:RemoteRouteHandle)=submit(handle,ConnectionActionKind.DISCONNECT){_,_->operation((remotes?:throw RemoteFailure(Failure(FailureCode.UNSUPPORTED,"Remote routes unavailable"))).disconnect(route));Completion()}
 fun inspectRoot(handle:ConnectionScreenHandle,route:RemoteRouteHandle)=submit(handle,ConnectionActionKind.INSPECT_ROOT){_,_->
  val root=operation((remotes?:throw RemoteFailure(Failure(FailureCode.UNSUPPORTED,"Remote routes unavailable"))).withExactRoot(route){Outcome.Success(it)})
  Completion(root=root)
 }
 fun openRoot(handle:ConnectionScreenHandle,route:RemoteRouteHandle)=submit(handle,ConnectionActionKind.OPEN_ROOT){_,_->
  operation((remotes?:throw RemoteFailure(Failure(FailureCode.UNSUPPORTED,"Remote routes unavailable"))).withExactRoot(route){root->
   val identity=root.evidence.objectToken?.let{DirectoryIdentity(root.location,it)}
   when(val opened=workspace.openTab(root.location,identity)){
    is Outcome.Failed->opened
    is Outcome.Success->Outcome.Success(Completion(root=root,openedTab=opened.value))
   }
  })
 }
 fun selectSource(handle:ConnectionScreenHandle,location:Location,kind:ConnectionImportKind):Outcome<ConnectionActionHandle>{
  if(location is Location.Archive)return failed(FailureCode.UNSUPPORTED,"Explicitly materialize a bounded private regular source before import")
  return submit(handle,ConnectionActionKind.SELECT_SOURCE){s,_->
   val entry=operation(files.inspect(location));if(entry.location!=location||entry.metadata.type.valueOrNull()!=EntryType.REGULAR_FILE)throw RemoteFailure(Failure(FailureCode.UNSUPPORTED,"Choose an actual regular source"))
   val source=SourceObject(entry.location,entry.evidence.copy());if(sourceCost(source)>262144)reject(ConnectionCode.LIMIT)
   val selection=ConnectionSelectionSnapshot(ConnectionSelectionHandle(id()),source,kind)
   synchronized(lock){if(s.closing)reject(ConnectionCode.CLOSED);if(s.state.selections.size>=MAX_SELECTIONS)reject(ConnectionCode.LIMIT);update(s){it.copy(selections=java.util.Collections.unmodifiableList(it.selections+selection))}}
   Completion(selection=selection.id)
  }
 }
 private fun retainImport(s:Screen,bytes:ImportedConnectionBytes):ConnectionImportHandle {
  try{return synchronized(lock){if(s.closing||screens[s.state.id]!==s)reject(ConnectionCode.CLOSED);val id=ConnectionImportHandle(id());s.imports[id]=bytes;update(s){it.copy(imports=java.util.Collections.unmodifiableList(s.imports.map{(key,value)->ConnectionImportSnapshot(key,value.report,value.size)}))};id}}
  catch(t:Throwable){bytes.close();throw t}
 }
 fun importSource(handle:ConnectionScreenHandle,selection:ConnectionSelectionHandle,consent:ConnectionImportConsent,evidence:ImportEvidenceChoice=ImportEvidenceChoice.STRONG_SOURCE):Outcome<ConnectionActionHandle>{
  val selected=synchronized(lock){screens[handle]?.state?.selections?.singleOrNull{it.id==selection}}?:return failed(FailureCode.NOT_FOUND,"Original screen-bound import selection unavailable")
  return submit(handle,ConnectionActionKind.IMPORT_SOURCE,reserve=selected.kind.maximumPayloadBytes,plan=NativeImportPlan(selected.source,selected.kind,consent,evidence)){s,_->
   val result=when(selected.kind){ConnectionImportKind.PRIVATE_KEY->PrivateKeyImport.read(files,selected.source,PrivateKeyImport.Intent.EXPLICIT_USER_IMPORT,consent,evidence);ConnectionImportKind.PRIVATE_CA->PrivateCaImport.read(files,selected.source,PrivateCaImport.Intent.EXPLICIT_USER_IMPORT,consent,evidence)}
   Completion(imported=retainImport(s,connection(result)))
  }
 }
 fun importSupplied(handle:ConnectionScreenHandle,kind:ConnectionImportKind,bytes:ByteArray)=submit(handle,ConnectionActionKind.IMPORT_SUPPLIED,reserve=kind.maximumPayloadBytes,freeze={ImportInput(bytes,kind)}){s,input->Completion(imported=retainImport(s,connection((input as ImportInput).supplied())))}
 fun releaseImport(handle:ConnectionScreenHandle,imported:ConnectionImportHandle):Outcome<Unit> = synchronized(lock){
  val s=screens[handle]?:return@synchronized failed(FailureCode.NOT_FOUND,"Connection screen unavailable");val data=s.imports[imported]?:return@synchronized failed(FailureCode.NOT_FOUND,"Exact owned import unavailable")
  data.close();s.imports.remove(imported);update(s){it.copy(imports=java.util.Collections.unmodifiableList(s.imports.map{(key,value)->ConnectionImportSnapshot(key,value.report,value.size)}))};Outcome.Success(Unit)
 }
 fun releaseSelection(handle:ConnectionScreenHandle,selection:ConnectionSelectionHandle):Outcome<Unit> = synchronized(lock){
  val s=screens[handle]?:return@synchronized failed(FailureCode.NOT_FOUND,"Connection screen unavailable");if(s.state.selections.none{it.id==selection})return@synchronized failed(FailureCode.NOT_FOUND,"Exact selection unavailable");update(s){it.copy(selections=java.util.Collections.unmodifiableList(it.selections.filter{value->value.id!=selection}))};Outcome.Success(Unit)
 }
 /** Register cancellation synchronously before any Activity coroutine can be discarded. */
 fun requestCancelAction(handle:ConnectionScreenHandle,id:ConnectionActionHandle):Outcome<Unit> = synchronized(lock){
  val action=screens[handle]?.actions?.get(id)?:return@synchronized failed(FailureCode.NOT_FOUND,"Actual action unavailable")
  action.job.cancel();actionState(action){it.copy(cancellationRequested=true)};Outcome.Success(Unit)
 }
 suspend fun cancelAction(handle:ConnectionScreenHandle,id:ConnectionActionHandle):Outcome<Unit> = withContext(NonCancellable+Dispatchers.IO){
  val action=synchronized(lock){screens[handle]?.actions?.get(id)}?:return@withContext failed(FailureCode.NOT_FOUND,"Actual action unavailable");requestCancelAction(handle,id);action.job.join();Outcome.Success(Unit)
 }
 suspend fun close(handle:ConnectionScreenHandle):Outcome<Unit> = withContext(NonCancellable+Dispatchers.IO){
  val s=synchronized(lock){screens[handle]?.also{it.closing=true}}?:return@withContext failed(FailureCode.NOT_FOUND,"Connection screen unavailable")
  val jobs=synchronized(lock){s.actions.values.map{it.job}};jobs.forEach{it.cancel()};jobs.joinAll();s.observer.cancelAndJoin()
  synchronized(lock){s.imports.values.forEach{it.close()};s.imports.clear();screens.remove(handle);publish()};Outcome.Success(Unit)
 }
 suspend fun shutdown()=withContext(NonCancellable+Dispatchers.IO){synchronized(lock){closed=true};states.value.keys.toList().forEach{close(it)};scope.coroutineContext[Job]!!.cancelAndJoin()}
}
