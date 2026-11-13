package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import java.io.IOException
import java.time.Instant
import java.util.IdentityHashMap
import java.util.UUID

@JvmInline value class RemoteRouteHandle(val value:String) { init { require(UUID.fromString(value).toString()==value) } }
enum class RemoteRoutePhase { PROBING, ACTIVE, NO_NEW_CALLS, CLOSING, CLOSED_HELD, CLOSE_FAILED }
enum class RemoteAttemptPhase { UNKNOWN_REMOTE_EFFECT, RETURNED_RESULT, RETAINED_PARTIAL }
data class RemoteMutationAttempt(val id:String,val verb:String,val requested:Location,val operationId:String?,val requestedParent:Location?=null,val rawName:String?=null,
 val phase:RemoteAttemptPhase=RemoteAttemptPhase.UNKNOWN_REMOTE_EFFECT,val actual:Location?=null)
data class RemoteRouteSnapshot(val handle:RemoteRouteHandle,val context:ConnectionAccountContext,val endpoint:RemoteEndpoint,
 val phase:RemoteRoutePhase,val root:DirectoryEntry?,val calls:Int,val streams:Int,val stages:Int,
 val attempts:List<RemoteMutationAttempt>,val failure:Failure?) {
 override fun toString()="RemoteRouteSnapshot(handle=$handle, context=$context, phase=$phase)"
}
/** Safe errors contain no library exception/cause, credentials or user/server response text. */
class RemoteRouteException(val code:FailureCode):IOException("Remote route: ${code.name}")
internal class OwnedRemoteBackend private constructor(val backend:StorageBackend,val close:()->Unit,
 private val joined:(suspend()->Outcome<Unit>)?) {
 constructor(backend:StorageBackend,close:()->Unit):this(backend,close,null)
 suspend fun closeAndJoin():Outcome<Unit> = joined?.invoke()?:run{close();Outcome.Success(Unit)}
 fun bindJobEffects(member:JobEffectBackendMember):Outcome<Unit> {
  if(joined==null)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Historical wrapper has no actual canonical retirement source"))
  return when(val actual=backend){
   is SftpStorageBackend->actual.bindJobEffects(member)
   is SmbStorageBackend->actual.bindJobEffects(member)
   is WebDavStorageBackend->actual.bindJobEffects(member)
   else->Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Actual canonical backend required"))
  }
 }
 companion object {
  fun canonical(actual:SftpStorageBackend)=OwnedRemoteBackend(actual,{throw IllegalStateException("Canonical backend requires joined close")},actual::closeCanonicalAndJoin)
  fun canonical(actual:SmbStorageBackend)=OwnedRemoteBackend(actual,{throw IllegalStateException("Canonical backend requires joined close")},actual::closeCanonicalAndJoin)
  fun canonical(actual:WebDavStorageBackend)=OwnedRemoteBackend(actual,{throw IllegalStateException("Canonical backend requires joined close")},actual::closeCanonicalAndJoin)
 }
}
internal fun interface RemoteBackendFactory { fun create(prepared:PreparedConnection):OwnedRemoteBackend }
internal fun interface WitnessedSftpBackendFactory { fun create(prepared:PreparedConnection, route:SshRoutePermit, authority:SshRouteAuthority):OwnedRemoteBackend }

/** Application runtime custody. Construction registers pure forwarding ports only: no disk,
 * secret/key acquisition, DNS, socket, trust discovery or reconnection. Endpoint IDs are stable
 * profile+revision contexts; the UUID of each holder is PRIVATE transport/resource lifetime. */
class RuntimeRemotes internal constructor(private val connections:Connections,
 private val factory:RemoteBackendFactory, private val witnessedSftpFactory:WitnessedSftpBackendFactory?,
 private val ownedMutationRouting:Boolean=false) {
 internal constructor(connections:Connections, factory:RemoteBackendFactory=RemoteBackendFactory { p ->
  val backend:StorageBackend=when {
   p.sftp!=null->SftpStorageBackend(listOf(p.sftp!!))
   p.smb!=null->SmbStorageBackend(listOf(p.smb!!))
   p.webDav!=null->WebDavStorageBackend(listOf(p.webDav!!))
   else->throw IllegalArgumentException("Unsupported profile")
  }
  OwnedRemoteBackend(backend){(backend as AutoCloseable).close()}
 }, ownedMutationRouting:Boolean=false) : this(connections,factory,null,ownedMutationRouting)
 companion object {
  /** Actual concrete configured constructors, no unscoped legacy allocator fallback.
   * File transport only: no namespace/witness or mapped terminal authority. */
  internal fun canonical(connections:Connections):RuntimeRemotes = RuntimeRemotes(connections,RemoteBackendFactory{p->
   when{
    p.sftp!=null->OwnedRemoteBackend.canonical(SftpStorageBackend.configuredCanonical(listOf(p.sftp!!)))
    p.smb!=null->OwnedRemoteBackend.canonical(SmbStorageBackend.configuredCanonical(listOf(p.smb!!)))
    p.webDav!=null->OwnedRemoteBackend.canonical(WebDavStorageBackend.configuredCanonical(listOf(p.webDav!!)))
    else->throw IllegalArgumentException("Unsupported profile")
   }
  })
  const val MAX_ROUTES=16;const val MAX_CALLS=64;const val MAX_STREAMS=64;const val MAX_ATTEMPTS=64;const val MAX_ATTEMPT_UNITS=1048576L }
 private class Reject(val code:FailureCode):Exception()
 private class RouteDisconnect:CancellationException("Explicit remote route disconnect")
 private class Holder(val handle:RemoteRouteHandle,val prepared:PreparedConnection,val claim:PreparedClaim,val rootLocation:Location.Remote) {
  @Volatile var ownedOrNull:OwnedRemoteBackend?=null
  val owned:OwnedRemoteBackend get()=checkNotNull(ownedOrNull)
  lateinit var factoryWork:Deferred<Unit>
  var factoryFailed=false;var factoryNoSend=false
  val permit=RoutePermit(this)
  val context=prepared.context;val endpoint=prepared.endpoint
  var phase=RemoteRoutePhase.PROBING;var root:DirectoryEntry?=null;var failure:Failure?=null
  val calls=linkedMapOf<String,Job>();val resources=linkedSetOf<Resource>();val asyncResources=linkedSetOf<AsyncResource>();val attempts=linkedMapOf<String,RemoteMutationAttempt>()
  val closeLock=Mutex();var backendClosed=false;var ioRetirementPending=false
 }
 private class RoutePermit(val holder:Holder):SshRoutePermit
 private class UsePermit:SshUsePermit
 private class Use(val holder:Holder,var phase:String="RESERVED",var retirement:SshLocalRetirement?=null)
 private class StageOwner(val holder:Holder,val attempt:String,var consumed:Boolean=false)
 private interface Resource:AutoCloseable { val holder:Holder;fun discardAfterClose() }
 private interface AsyncResource {val holder:Holder;fun abort();suspend fun settle():Outcome<Unit>}
 private val effects=RuntimeRemoteEffects(this)
 /** Original engine callback only, before any route/factory work. The issuer later
  * verifies SAME this Root before registering an actual canonical delegate. */
 internal fun installJobEffectIssuer(actual:JobEffectBackendIssuer)=synchronized(lock){
  check(!closed&&opening==0&&holders.isEmpty()&&pendingContexts.isEmpty());effects.install(actual)
 }
 private val lock=Any();private val holders=linkedMapOf<RemoteRouteHandle,Holder>()
 private val rootOpenings=IdentityHashMap<Holder,Int>()
 private val uses=IdentityHashMap<SshUsePermit,Use>()
 private val claimGate=Any();private var claimWatch:PreparedWatchStart?=null;private var claimCursor=0L;@Volatile private var claimWatchLost=false
 private val active=mutableMapOf<RemoteEndpoint,Holder>();private val stages=IdentityHashMap<StagedObject,StageOwner>()
 private var opening=0;private val pendingContexts=mutableSetOf<ConnectionAccountContext>();private var pendingStreams=0;private var closed=false
 private val mutable=MutableStateFlow<Map<RemoteRouteHandle,RemoteRouteSnapshot>>(emptyMap())
 val states:StateFlow<Map<RemoteRouteHandle,RemoteRouteSnapshot>> = mutable.asStateFlow()
 internal val backends:List<StorageBackend> = RemoteProtocol.entries.map { Port(it) }
 val availability:CapabilitySupport get()=synchronized(lock){if(holders.values.any{it.phase==RemoteRoutePhase.ACTIVE})CapabilitySupport.Supported else CapabilitySupport.Unavailable("Explicitly connect an exact saved profile revision; no active remote route")}
 private fun failure(code:FailureCode)=Failure(code,"Remote route unavailable, changed or retained for attention")
 private fun denied(code:FailureCode):Nothing=throw Reject(code)
 private fun id()=UUID.randomUUID().toString()
 private fun publish() {
  mutable.value=java.util.Collections.unmodifiableMap(holders.mapValues { (_,h)->RemoteRouteSnapshot(h.handle,h.context,h.endpoint,h.phase,h.root,h.calls.size,h.resources.size+h.asyncResources.size,
   stages.values.count{it.holder===h&&!it.consumed},java.util.Collections.unmodifiableList(h.attempts.values.toList()),h.failure) })
 }
 private fun contextFailure(context:ConnectionAccountContext):FailureCode?=when(val rows=connections.list()) {
  is ConnectionResult.Failed->code(rows.code)
  is ConnectionResult.Success->{val profile=rows.value.firstOrNull{it.id==context.profileId};when{profile==null->FailureCode.NOT_FOUND;profile.revision!=context.revision->FailureCode.CHANGED;else->null}}
 }
 private fun current(context:ConnectionAccountContext)=contextFailure(context)==null
 /** UI calls after a successful profile/credential/trust edit; new-call admission also always
  * performs this check. Existing leased IO keeps its exact original holder. */
 fun refreshContexts(){
  val snapshot=synchronized(lock){holders.values.filter{it.phase==RemoteRoutePhase.ACTIVE}}
  val invalid=snapshot.filter{!current(it.context)}
  synchronized(lock){for(h in invalid)if(holders[h.handle]===h&&h.phase==RemoteRoutePhase.ACTIVE){h.phase=RemoteRoutePhase.NO_NEW_CALLS;active.remove(h.endpoint,h)};publish()}
 }
 private fun choose(location:Location):Holder {
  val remote=location as? Location.Remote?:denied(FailureCode.INVALID_INPUT)
  if(remote.path.value.length>16384)denied(FailureCode.UNSUPPORTED)
  val context=ConnectionAccountContext.fromEndpointId(remote.endpoint.id)?:denied(FailureCode.UNSUPPORTED)
  val h=synchronized(lock){if(closed)denied(FailureCode.DISCONNECTED);active[remote.endpoint]?:denied(FailureCode.DISCONNECTED)}
  val invalid=contextFailure(context)
  return synchronized(lock){
   if(closed||active[remote.endpoint]!==h||h.context!=context||h.phase!=RemoteRoutePhase.ACTIVE)denied(FailureCode.DISCONNECTED)
   if(invalid!=null){h.phase=RemoteRoutePhase.NO_NEW_CALLS;active.remove(h.endpoint,h);h.failure=failure(invalid);publish();denied(invalid)}
   h
  }
 }
 private class Call(val h:Holder,val id:String)
 private suspend fun acquire(h:Holder,probing:Boolean=false,continuation:Boolean=false):Call {
  currentCoroutineContext().ensureActive();val job=currentCoroutineContext()[Job]?:denied(FailureCode.DISCONNECTED)
  val invalid=if(!probing&&!continuation)!current(h.context) else false
  return synchronized(lock){
   if(closed)denied(FailureCode.DISCONNECTED)
   if(!probing&&!continuation&&(h.phase!=RemoteRoutePhase.ACTIVE||invalid)){h.phase=RemoteRoutePhase.NO_NEW_CALLS;active.remove(h.endpoint,h);publish();denied(FailureCode.CHANGED)}
   if(h.phase !in (if(probing)setOf(RemoteRoutePhase.PROBING)else setOf(RemoteRoutePhase.ACTIVE,RemoteRoutePhase.NO_NEW_CALLS)))denied(FailureCode.DISCONNECTED)
   if(holders.values.sumOf{it.calls.size}>=MAX_CALLS)denied(FailureCode.UNSUPPORTED)
   val call=Call(h,id());h.calls[call.id]=job;publish();call
  }
 }
 private fun release(call:Call){synchronized(lock){call.h.calls.remove(call.id);publish()}}
 private suspend fun <T> held(h:Holder,probing:Boolean=false,continuation:Boolean=false,requireEffect:Boolean=false,
  onEffectReserved:(()->Unit)?=null,onEffectAcknowledged:(()->Unit)?=null,action:suspend()->T):T {
  val caller=currentCoroutineContext()
  val captured=when(val actual=effects.capture(h.owned,requireEffect)){is Outcome.Success->actual.value;is Outcome.Failed->denied(actual.failure.code)}
  try{return coroutineScope{val call=acquire(h,probing,continuation);try{
   if(captured==null)action()
   else if(onEffectReserved!=null)captured.call(h.owned.backend,onEffectReserved,checkNotNull(onEffectAcknowledged)){action()}
   else captured.call(h.owned.backend){action()}
  }finally{release(call)}}}
  catch(e:CancellationException){
   // Disconnect cancels this ONE scoped call, not a long-lived durable-job worker or its
   // caller. Genuine caller/runtime cancellation retains the original CancellationException.
   if(!caller.isActive)throw e
   var cause:Throwable?=e
   repeat(16){val item=cause;if(item is RouteDisconnect)denied(FailureCode.DISCONNECTED);cause=item?.cause?.takeUnless{it===item}}
   throw e
  }
 }
 private suspend fun <T> result(action:suspend()->Outcome<T>):Outcome<T> = try {
  when(val value=action()){is Outcome.Success->value;is Outcome.Failed->Outcome.Failed(failure(value.failure.code))}
 }catch(e:CancellationException){throw e}catch(e:Reject){Outcome.Failed(failure(e.code))}catch(_:Exception){Outcome.Failed(failure(FailureCode.IO))}
 private fun code(code:ConnectionCode)=when(code){ConnectionCode.CONFLICT->FailureCode.CHANGED;ConnectionCode.NOT_FOUND->FailureCode.NOT_FOUND;ConnectionCode.INVALID->FailureCode.INVALID_INPUT;ConnectionCode.CLOSED->FailureCode.DISCONNECTED;else->FailureCode.DENIED}
 private fun ensureClaimWatch()=synchronized(claimGate){
  if(claimWatch==null){when(val start=connections.watchPreparedClaims()){
   is ConnectionResult.Success->{claimWatch=start.value;claimCursor=start.value.throughSequence}
   is ConnectionResult.Failed->denied(code(start.code))
  }}
 }
 private fun drainClaims()=synchronized(claimGate){
  val watch=claimWatch?:return@synchronized
  // At most128 pending events,64 per batch. A third empty batch never skips a cursor.
  repeat(3){
   val batch=when(val value=connections.awaitPreparedClaims(watch.watch,claimCursor,0)){
    is ConnectionResult.Success->value.value
    is ConnectionResult.Failed->{claimWatchLost=true;return@synchronized}
   }
   if(batch.lost)claimWatchLost=true
   claimCursor=batch.throughSequence
   val revoked=batch.events.filter{it.phase!=PreparedClaimPhase.CURRENT}.map{it.claim}
   if(revoked.isNotEmpty())synchronized(lock){
    for(h in holders.values)if(revoked.any{it===h.claim}&&h.phase in setOf(RemoteRoutePhase.PROBING,RemoteRoutePhase.ACTIVE)){
     h.phase=RemoteRoutePhase.NO_NEW_CALLS;active.remove(h.endpoint,h)
    };publish()
   }
   if(batch.events.isEmpty())return@synchronized
  }
 }
 private fun routeMember(permit:SshRoutePermit):Holder=synchronized(lock){
  val h=(permit as? RoutePermit)?.holder?:denied(FailureCode.DENIED)
  if(holders[h.handle]!==h||permit!==h.permit)denied(FailureCode.DENIED)
  h
 }
 private fun routeFacts(permit:SshRoutePermit):SshRouteFacts {
  drainClaims();if(claimWatchLost)denied(FailureCode.CHANGED)
  val h=routeMember(permit)
  val facts=when(val c=connections.resolvePrepared(h.claim)){is ConnectionResult.Success->c.value;is ConnectionResult.Failed->denied(code(c.code))}
  return synchronized(lock){
   if(holders[h.handle]!==h||facts.context!=h.context||facts.endpoint!=h.endpoint)denied(FailureCode.CHANGED)
   if(facts.phase!=PreparedClaimPhase.CURRENT&&h.phase in setOf(RemoteRoutePhase.PROBING,RemoteRoutePhase.ACTIVE)){h.phase=RemoteRoutePhase.NO_NEW_CALLS;active.remove(h.endpoint,h);publish()}
   SshRouteFacts(h.endpoint,when(h.phase){RemoteRoutePhase.PROBING->SshRouteAdmissionPhase.PROBING;RemoteRoutePhase.ACTIVE->SshRouteAdmissionPhase.ACTIVE;RemoteRoutePhase.NO_NEW_CALLS->SshRouteAdmissionPhase.NO_NEW_CALLS;else->SshRouteAdmissionPhase.CLOSED_HELD})
  }
 }
 private fun <T> authorityResult(action:()->T):Outcome<T> = try{Outcome.Success(action())}catch(e:Reject){Outcome.Failed(failure(e.code))}catch(_:Exception){Outcome.Failed(failure(FailureCode.IO))}
 /** ONE actual injected adapter; not a UI factory or public facts-based mapping issuer. */
 internal val sshAuthority:SshRouteAuthority=object:SshRouteAuthority{
  override fun resolveRoute(permit:SshRoutePermit)=authorityResult{routeFacts(permit)}
  override fun verifyProfile(permit:SshRoutePermit,profile:SftpProfile)=authorityResult{
   routeFacts(permit);val h=routeMember(permit)
   if(h.prepared.sftp!==profile)denied(FailureCode.DENIED)
  }
  override fun reserveNewUse(route:SshRoutePermit)=authorityResult<SshUsePermit>{
   val facts=routeFacts(route);if(facts.phase !in setOf(SshRouteAdmissionPhase.PROBING,SshRouteAdmissionPhase.ACTIVE))denied(FailureCode.DISCONNECTED)
   val h=routeMember(route)
   synchronized(lock){
    if(closed||claimWatchLost||holders[h.handle]!==h||h.phase !in setOf(RemoteRoutePhase.PROBING,RemoteRoutePhase.ACTIVE))denied(FailureCode.DISCONNECTED)
    if(uses.size>=64)denied(FailureCode.UNSUPPORTED)
    UsePermit().also{uses[it]=Use(h)}
   }
  }
  override fun bindRetirement(use:SshUsePermit,capability:SshLocalRetirement)=authorityResult{
   synchronized(lock){val member=uses[use]?:denied(FailureCode.DENIED)
    if(member.phase!="RESERVED"||member.retirement!=null||!capability.canBindBeforeConnect())denied(FailureCode.CONFLICT)
    if(uses.values.any{it.retirement===capability})denied(FailureCode.CONFLICT)
    member.retirement=capability
   }
  }
  override fun checkStartup(use:SshUsePermit)=authorityResult{
   val member=synchronized(lock){uses[use]}?:denied(FailureCode.DENIED)
   val facts=routeFacts(member.holder.permit)
   if(facts.phase !in setOf(SshRouteAdmissionPhase.PROBING,SshRouteAdmissionPhase.ACTIVE))denied(FailureCode.CHANGED)
   synchronized(lock){
    if(uses[use]!==member||member.retirement==null||member.phase !in setOf("RESERVED","STARTING")||closed||member.holder.phase !in setOf(RemoteRoutePhase.PROBING,RemoteRoutePhase.ACTIVE))denied(FailureCode.DENIED)
    member.phase="STARTING"
   }
  }
  override fun completeUse(use:SshUsePermit,disposition:SshUseDisposition,retirement:SshLocalRetirement?)=authorityResult{
   synchronized(lock){val member=uses[use]?:denied(FailureCode.DENIED)
    when(disposition){
     SshUseDisposition.LOCAL_NO_SEND->{if(member.phase!="RESERVED")denied(FailureCode.AMBIGUOUS_OUTCOME);uses.remove(use)}
     SshUseDisposition.HELD_AUTHENTICATED->{if(member.phase!="STARTING")denied(FailureCode.CONFLICT);member.phase="HELD"}
     SshUseDisposition.UNKNOWN->member.phase="UNKNOWN"
     SshUseDisposition.LOCAL_RETIRED->{
      if(retirement==null||member.retirement!==retirement||!retirement.confirmed()||member.phase=="UNKNOWN")denied(FailureCode.AMBIGUOUS_OUTCOME)
      uses.remove(use)
     }
    };Unit
   }
  }
 }
 suspend fun connect(context:ConnectionAccountContext):Outcome<RemoteRouteHandle> {
  val selected=context.copy();currentCoroutineContext().ensureActive();var h:Holder?=null;var reserved=false;var activated=false
  try{return withContext(Dispatchers.IO){result{
   synchronized(lock){
    if(closed)denied(FailureCode.DISCONNECTED)
    if(holders.size+opening>=MAX_ROUTES)denied(FailureCode.UNSUPPORTED)
    if(rootOpenings.keys.any{it.context==selected}||selected in pendingContexts||holders.values.any{it.context==selected&&(it.ioRetirementPending||it.phase !in setOf(RemoteRoutePhase.CLOSED_HELD,RemoteRoutePhase.NO_NEW_CALLS))})denied(FailureCode.CONFLICT)
    opening++;pendingContexts+=selected;reserved=true
   }
   ensureClaimWatch()
   val prepared=when(val p=connections.prepare(selected)){is ConnectionResult.Success->p.value;is ConnectionResult.Failed->denied(code(p.code))}
   val claim=when(val c=connections.claimPrepared(prepared)){is ConnectionResult.Success->c.value;is ConnectionResult.Failed->{prepared.close();denied(code(c.code))}}
   val root=Location.Remote(prepared.endpoint,prepared.webDav?.rootPath?:AbsolutePath("/"))
   val acquired=Holder(RemoteRouteHandle(id()),prepared,claim,root)
   h=acquired
   // Independent, explicitly owned work is captured BEFORE scheduling any factory IO.
   // It never calls closeHolder; close executor can await it without joining itself.
   val factoryRoot=SupervisorJob()
   acquired.factoryWork=CoroutineScope(factoryRoot+Dispatchers.IO).async(start=CoroutineStart.LAZY){
    try{
     val send=synchronized(lock){!closed&&acquired.phase==RemoteRoutePhase.PROBING}
     if(!send){synchronized(lock){acquired.factoryNoSend=true};return@async}
     val owned=if(witnessedSftpFactory!=null&&prepared.sftp!=null)
       witnessedSftpFactory.create(prepared,acquired.permit,sshAuthority) else factory.create(prepared)
     synchronized(lock){check(acquired.ownedOrNull==null);acquired.ownedOrNull=owned;publish()}
     effects.bind(owned) // actual backend/row BEFORE any probe, client or credentials
    }catch(_:Exception){synchronized(lock){acquired.factoryFailed=true;acquired.failure=failure(FailureCode.AMBIGUOUS_OUTCOME);publish()}}
    finally{factoryRoot.complete()}
   }
   synchronized(lock){holders[acquired.handle]=acquired;publish();acquired.factoryWork.start()}
   acquired.factoryWork.await()
   if(acquired.factoryFailed)denied(FailureCode.AMBIGUOUS_OUTCOME)
   val owned=acquired.ownedOrNull?:denied(FailureCode.DISCONNECTED)
   if(owned.backend.id!=protocolId(root.endpoint.protocol)||!owned.backend.accepts(root))denied(FailureCode.INVALID_INPUT)
   // A private real facade probes ONLY this actual child backend. The global forwarding
   // ports do not expose PROBING to restored jobs or unrelated caller operations.
   val probe=held(acquired,true){BackendFileWorkspace(BackendRegistry(listOf(owned.backend))).inspect(root)}
   if(probe is Outcome.Failed)denied(probe.failure.code)
   val entry=(probe as Outcome.Success).value
   if(entry.location!=root||entry.metadata.type.valueOrNull()!=EntryType.DIRECTORY||entryCost(entry)>2L*1024*1024)denied(FailureCode.INVALID_INPUT)
   if(!current(selected))denied(FailureCode.CHANGED)
   synchronized(lock){
    if(closed||acquired.phase!=RemoteRoutePhase.PROBING)denied(FailureCode.DISCONNECTED)
    acquired.root=entry.copy(metadata=entry.metadata.copy(),evidence=entry.evidence.copy());acquired.phase=RemoteRoutePhase.ACTIVE
    active[root.endpoint]=acquired;activated=true;publish()
   }
   Outcome.Success(acquired.handle)
  }}}
  catch(e:CancellationException){throw e}
  finally{withContext(NonCancellable+Dispatchers.IO){
   // ACTIVE is already inspectable Application custody if prompt return delivery is lost.
   h?.let{if(!activated)closeHolder(it)}
   if(reserved)synchronized(lock){opening--;pendingContexts.remove(selected);publish()}
  }}
 }
 /** Pins a user-requested root opening to its original actual route. While the Application-
  * owned workspace scan settles, no same-context reconnect can supply another backend.
  * Cancellation waits for that existing scan; this is not an individual opening-cancel API. */
 internal suspend fun <T> withExactRoot(handle:RemoteRouteHandle, action:suspend(DirectoryEntry)->Outcome<T>):Outcome<T> = result {
  val originalHolder=synchronized(lock){holders[handle]}?:denied(FailureCode.NOT_FOUND)
  if(!current(originalHolder.context))denied(FailureCode.DISCONNECTED)
  val h=synchronized(lock){
   val value=holders[handle]?:denied(FailureCode.NOT_FOUND)
   if(value!==originalHolder||closed||value.phase!=RemoteRoutePhase.ACTIVE||active[value.endpoint]!==value)denied(FailureCode.DISCONNECTED)
   if(rootOpenings.values.sum()>=MAX_CALLS)denied(FailureCode.UNSUPPORTED)
   rootOpenings[value]=(rootOpenings[value]?:0)+1
   value
  }
  try {
   val original=checkNotNull(h.root)
   val inspected=held(h){BackendFileWorkspace(BackendRegistry(listOf(h.owned.backend))).inspect(original.location)}
   if(inspected is Outcome.Failed)return@result inspected
   val actual=(inspected as Outcome.Success).value
   if(actual.location!=original.location||actual.metadata.type.valueOrNull()!=EntryType.DIRECTORY||
    original.evidence.objectToken?.let{actual.evidence.objectToken!=it}==true)denied(FailureCode.CHANGED)
   if(entryCost(actual)>2L*1024*1024)denied(FailureCode.UNSUPPORTED)
   // openTab has its own Application scope. Keep this reservation until that actual result,
   // even if its awaiter is cancelled; otherwise a new route could feed the old scan.
   withContext(NonCancellable){action(actual.copy(metadata=actual.metadata.copy(),evidence=actual.evidence.copy()))}
  } finally {synchronized(lock){val count=checkNotNull(rootOpenings[h]);if(count==1)rootOpenings.remove(h)else rootOpenings[h]=count-1}}
 }
 private suspend fun retirementDependency():Boolean =
  currentCoroutineContext().negativeRetirementContext()!=kotlin.coroutines.EmptyCoroutineContext||hasRemoteRetirementDependencyOnCurrentThread()
 suspend fun disconnect(handle:RemoteRouteHandle):Outcome<Unit> {
  if(retirementDependency())return Outcome.Failed(failure(FailureCode.CONFLICT))
  return withContext(NonCancellable+Dispatchers.IO){
  val h=synchronized(lock){holders[handle]}?:return@withContext Outcome.Failed(failure(FailureCode.NOT_FOUND))
  closeHolder(h)
  }
 }
 private suspend fun closeHolder(h:Holder):Outcome<Unit> {
  h.closeLock.lock()
  try{
   val calls=synchronized(lock){
    if(h.phase==RemoteRoutePhase.CLOSE_FAILED)return Outcome.Failed(failure(FailureCode.IO))
    h.phase=RemoteRoutePhase.CLOSING;active.remove(h.endpoint,h);publish();h.calls.values.distinct()
   }
   var failed=false;var backendHeld=false
   // Abort actual asynchronous resources before waiting on calls that can be backpressured
   // by those same resources. Abort is a signal; settlement is verified below.
   synchronized(lock){h.asyncResources.toList()}.forEach{try{it.abort()}catch(_:Exception){failed=true}}
   calls.forEach{it.cancel(RouteDisconnect())}
   // A late backend attaches ONLY to this original closing Holder. No retry on failure.
   h.factoryWork.await()
   val owned=h.ownedOrNull
   if(owned!=null&&!h.backendClosed)try{
    when(val retired=effects.closeAndRetire(owned)){is Outcome.Success->h.backendClosed=true;is Outcome.Failed->if(retired.failure.code==FailureCode.CONFLICT)backendHeld=true else failed=true}
   }catch(_:Exception){failed=true}
   calls.forEach{it.join()}
   val resources=synchronized(lock){h.resources.toList()}
   for(resource in resources)try{resource.close()}catch(_:Exception){failed=true}
   for(resource in synchronized(lock){h.asyncResources.toList()})if(resource.settle() is Outcome.Failed)failed=true
   // A synchronous close return is not proof that newly owned backend tasks/late results
   // retired. Keep the ORIGINAL holder until its actual registry confirms no owned IO.
   var ioHeld=false
   (owned?.backend as? OwnedIoInspection)?.let { inspector ->
    when(val inspected=inspector.inspectOwnedIo(1)) {
     is Outcome.Failed->{failed=true;ioHeld=true}
     is Outcome.Success->{
      ioHeld=inspected.value.entries.isNotEmpty()||inspected.value.truncated
      if(inspected.value.entries.any{it.phase==ObservedReadState.CLOSE_FAILED||it.cleanupFailure!=null})failed=true
     }
    }
   }
   h.prepared.close()
   synchronized(lock){
    h.ioRetirementPending=ioHeld
    if(failed||h.failure?.code==FailureCode.IO){h.phase=RemoteRoutePhase.CLOSE_FAILED;h.failure=failure(FailureCode.IO)}
    else if(backendHeld||ioHeld||h.factoryFailed||h.attempts.isNotEmpty()||stages.values.any{it.holder===h}||uses.values.any{it.holder===h})h.phase=RemoteRoutePhase.CLOSED_HELD
    else holders.remove(h.handle)
    publish()
   }
   if(synchronized(lock){holders[h.handle]!==h})connections.releasePreparedClaim(h.claim)
   if(backendHeld&&!failed)return Outcome.Failed(failure(FailureCode.CONFLICT))
   if(h.factoryFailed)return Outcome.Failed(failure(FailureCode.AMBIGUOUS_OUTCOME))
   if(ioHeld&&!failed)return Outcome.Failed(failure(FailureCode.AMBIGUOUS_OUTCOME))
   return if(failed||h.phase==RemoteRoutePhase.CLOSE_FAILED)Outcome.Failed(failure(FailureCode.IO))else Outcome.Success(Unit)
  }finally{h.closeLock.unlock()}
 }
 /** Actual Application final-close phase, with original journal still OPEN. Retain
  * claims/attempts while original canonical owners settle; never infer no effect
  * from empty indices or treat this phase as metadata/namespace disposal. */
 internal suspend fun settleIoForEffectReconciliation():Outcome<Unit> {
  if(retirementDependency())return Outcome.Failed(failure(FailureCode.CONFLICT))
  return withContext(NonCancellable+Dispatchers.IO){
   val all=synchronized(lock){
    if(opening!=0||uses.isNotEmpty()||rootOpenings.isNotEmpty()||stages.isNotEmpty()||
       (!effects.selected()&&holders.values.any{it.attempts.isNotEmpty()}))
      return@withContext Outcome.Failed(failure(FailureCode.CONFLICT))
    closed=true;holders.values.toList()
   }
   var result:Outcome<Unit> = Outcome.Success(Unit)
   for(holder in all){
    val closed=closeHolder(holder)
    if(closed is Outcome.Failed&&(result is Outcome.Success||closed.failure.code!=FailureCode.CONFLICT))result=closed
   }
   result
  }
 }
 /** Application infrastructure final release only. Atomically fence new admissions
  * only when existing real helper/file/attempt references are absent. Refusal leaves
  * original routes and raw input live; policy reopen never calls this operation. */
 internal suspend fun shutdownIfUnreferenced(){
  if(retirementDependency())throw RemoteRouteException(FailureCode.CONFLICT)
  withContext(NonCancellable+Dispatchers.IO){
  synchronized(lock){
   if(opening!=0||uses.isNotEmpty()||rootOpenings.isNotEmpty()||stages.isNotEmpty()||
      holders.values.any{it.calls.isNotEmpty()||it.resources.isNotEmpty()||it.asyncResources.isNotEmpty()||it.attempts.isNotEmpty()})
    throw RemoteRouteException(FailureCode.CONFLICT)
   closed=true
  }
  shutdown()
  }
 }
 suspend fun shutdown(){
  if(retirementDependency())throw RemoteRouteException(FailureCode.CONFLICT)
  withContext(NonCancellable+Dispatchers.IO){
  val all=synchronized(lock){closed=true;holders.values.toList()}
  var failed=false
  for(h in all)if(closeHolder(h) is Outcome.Failed)failed=true
  // No durable adoption of these process-local unknown/partial records is supplied. Refuse
  // successful owner release rather than silently lose an unjournaled remote-effect record.
  if(failed||synchronized(lock){opening>0||holders.isNotEmpty()||rootOpenings.isNotEmpty()})throw RemoteRouteException(FailureCode.AMBIGUOUS_OUTCOME)
  val watch=synchronized(claimGate){claimWatch.also{claimWatch=null}}
  watch?.let{connections.releasePreparedWatch(it.watch)}
  }
 }
 private fun protocolId(protocol:RemoteProtocol)=when(protocol){RemoteProtocol.SFTP->"sftp-v3-v1";RemoteProtocol.SMB3->"smb3-v1";RemoteProtocol.HTTPS_WEBDAV->"https-webdav-v1"}
 private fun same(h:Holder,vararg locations:Location){if(locations.any{it !is Location.Remote||it.endpoint!=h.endpoint||it.path.value.length>16384})denied(FailureCode.INVALID_INPUT)}
 private fun entryCost(entry:DirectoryEntry):Long {
  fun cost(value:Metadata<*>):Long=64+(if(value is Metadata.Synthetic)value.explanation.length.toLong()else 0)+when(val raw=value.valueOrNull()){
   is String->raw.length.toLong();is Principal->(raw.name?.length?:0).toLong();is AbsolutePath->raw.value.length.toLong();is java.math.BigInteger->raw.bitLength().toLong()/3+16;else->32
  }
  val m=entry.metadata;val e=entry.evidence
  return 512L+entry.rawName.length+(e.objectToken?.length?:0)+(e.revisionToken?.length?:0)+listOf(m.type,m.mode,m.linkCount,m.owner,m.group,m.sizeBytes,m.modified,m.accessed,m.changed,m.created,m.symlinkTarget,m.resolvedLocalPath,m.inode,m.device,m.allocatedBlocks,e.sizeBytes,e.modified).sumOf(::cost)
 }
 // Reserve the maximum returned raw path BEFORE an effect; never refund on failure/EOF.
 private fun attemptCost(a:RemoteMutationAttempt)=512L+16384+(a.requested as Location.Remote).path.value.length+((a.requestedParent as? Location.Remote)?.path?.value?.length?:0)+(a.rawName?.length?:0)+(a.operationId?.length?:0)

 private fun begin(h:Holder,verb:String,location:Location,operationId:String?=null,parent:Location?=null,rawName:String?=null):String {
  if(effects.selected())denied(FailureCode.UNSUPPORTED) // Unmigrated bound paths remain refused.
  return recordAttempt(h,verb,location,operationId,parent,rawName)
 }
 private fun recordAttempt(h:Holder,verb:String,location:Location,operationId:String?,parent:Location?,rawName:String?):String=synchronized(lock){
  check(holders[h.handle]===h)
  if(h.attempts.size>=MAX_ATTEMPTS)denied(FailureCode.UNSUPPORTED)
  if((operationId?.length?:0)>256)denied(FailureCode.INVALID_INPUT)
  if((rawName?.length?:0)>16384)denied(FailureCode.INVALID_INPUT)
  val id=id();val attempt=RemoteMutationAttempt(id,verb,location,operationId,parent,rawName)
  if(holders.values.sumOf{it.attempts.values.sumOf(::attemptCost)}+attemptCost(attempt)>MAX_ATTEMPT_UNITS)denied(FailureCode.UNSUPPORTED)
  h.attempts[id]=attempt;publish();id
 }
 private fun returned(h:Holder,id:String,location:Location?,partial:Boolean=false){synchronized(lock){
  val old=h.attempts.getValue(id);h.attempts[id]=old.copy(phase=if(partial)RemoteAttemptPhase.RETAINED_PARTIAL else RemoteAttemptPhase.RETURNED_RESULT,actual=location);publish()
 }}
 /** These closures are private actual call references, not caller facts. The
  * native-bound Session invokes reserved only AFTER its exact effect Entry exists. */
 private inner class DeferredEffectAttempt(val holder:Holder,val verb:String,val location:Location,
  val operationId:String?=null,val parent:Location?=null,val rawName:String?=null){
  private var actual:String?=null;private var acknowledged=false
  fun reserved()=synchronized(lock){
   check(!acknowledged)
   if(actual==null)actual=recordAttempt(holder,verb,location,operationId,parent,rawName)
  }
  fun original():String=synchronized(lock){actual?:denied(FailureCode.AMBIGUOUS_OUTCOME)}
  fun acknowledge()=synchronized(lock){
   if(acknowledged)return@synchronized
   check(holders[holder.handle]===holder)
   actual?.let{id->
    check(holder.asyncResources.none{it is OwnedWriter&&it.belongsToAttempt(id)}){"Actual original writer still held"}
    check(holder.attempts.remove(id)!=null)
   }
   acknowledged=true;publish() // actual Session full-image+typed closure ACK only; no data/stage disposal
  }
 }
 private suspend fun <T> mutation(location:Location,verb:String,other:List<Location> = emptyList(),operationId:String?=null,rawName:String?=null,actual:(T)->Location?,action:suspend(Holder)->Outcome<T>):Outcome<T> = result{
  val h=choose(location);same(h,*other.toTypedArray());val bound=effects.selected()
  val attempt=DeferredEffectAttempt(h,verb,location,operationId,other.firstOrNull(),rawName)
  held(h,requireEffect=bound,onEffectReserved=attempt::reserved,onEffectAcknowledged=attempt::acknowledge){
   if(!bound)attempt.reserved()
   when(val value=action(h)){
    is Outcome.Failed->value // Pre-entry refusal never created an attempt; indexed effects stay held.
    is Outcome.Success->{val address=actual(value.value);returned(h,attempt.original(),address,true);address?.let{same(h,it)};returned(h,attempt.original(),address);value}
   }
  }
 }
 private fun closeFailure(h:Holder){synchronized(lock){h.failure=failure(FailureCode.IO);h.phase=RemoteRoutePhase.CLOSE_FAILED;active.remove(h.endpoint,h);publish()}}
 private inner class Reader(override val holder:Holder,private val delegate:ContentReader,private val observed:Boolean=false):ContentReader,Resource {
  private var done=false
  override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int {
   if(synchronized(lock){done})throw RemoteRouteException(FailureCode.DISCONNECTED)
   return if(observed)observedStream(holder){delegate.read(buffer,offset,length)}else stream(holder){delegate.read(buffer,offset,length)}
  }
  @Synchronized override fun close(){if(done)return;try{delegate.close();discardAfterClose()}catch(error:Exception){closeFailure(holder);throw RemoteRouteException(if(observed)observedFailureCode(error)else FailureCode.IO)}}
  override fun discardAfterClose(){synchronized(lock){done=true;holder.resources.remove(this);publish()}}
 }
 /** Preserve the marker only for the SAME actual async delegate. A legacy
  * synchronous reader never becomes an owned-success source by wrapping. */
 private inner class AsyncReader(override val holder:Holder,private val actual:ContentReader,
  private val lifecycle:AsyncContentClose,private val observed:Boolean):ContentReader,AsyncContentClose,AsyncResource {
  private val closing=Mutex();private var done=false;private var attempted=false;private var failed=false
  override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int {
   if(synchronized(lock){done||failed})throw RemoteRouteException(FailureCode.DISCONNECTED)
   return if(observed)observedStream(holder){actual.read(buffer,offset,length)}else stream(holder){actual.read(buffer,offset,length)}
  }
  override fun close(){throw IllegalStateException("Actual canonical reader requires typed closeAndJoin")}
  override fun abort(){if(synchronized(lock){!done&&!failed})try{lifecycle.abort()}catch(_:Exception){synchronized(lock){failed=true};closeFailure(holder)}}
  override suspend fun settle()=closeAndJoin()
  // IO only: the issuer must see original caller ancestry/self-denial BEFORE NC.
  override suspend fun closeAndJoin():Outcome<Unit> = withContext(Dispatchers.IO){
   closing.lock()
   try{
    if(synchronized(lock){done})return@withContext Outcome.Success(Unit)
    if(attempted||synchronized(lock){failed})return@withContext Outcome.Failed(failure(FailureCode.IO))
    attempted=true
    val result=try{lifecycle.closeAndJoin()}catch(cancel:CancellationException){
     synchronized(lock){failed=true};closeFailure(holder);throw cancel
    }catch(_:Exception){Outcome.Failed(failure(FailureCode.IO))}
    if(result is Outcome.Success){synchronized(lock){done=true;holder.asyncResources.remove(this@AsyncReader);publish()};result}
    else{synchronized(lock){failed=true};closeFailure(holder);Outcome.Failed(failure((result as Outcome.Failed).failure.code))}
   }finally{closing.unlock()}
  }
 }
 private suspend fun returnedReader(h:Holder,actual:ContentReader,observed:Boolean):ContentReader {
  if(actual !is AsyncContentClose){
   val wrapped=Reader(h,actual,observed)
   try{register(wrapped);return wrapped}catch(primary:Throwable){
    try{withContext(NonCancellable+Dispatchers.IO){wrapped.close()}}catch(close:Throwable){if(close!==primary)primary.addSuppressed(close)}
    throw primary
   }
  }
  val wrapped=AsyncReader(h,actual,actual,observed)
  // Original holder captures BEFORE validation/cancellable return/foreign callback.
  synchronized(lock){check(holders[h.handle]===h);h.asyncResources+=wrapped;publish()}
  try{
   if(synchronized(lock){h.phase !in setOf(RemoteRoutePhase.ACTIVE,RemoteRoutePhase.NO_NEW_CALLS)})denied(FailureCode.DISCONNECTED)
   return wrapped
  }catch(primary:Throwable){
   val result=try{withContext(NonCancellable+Dispatchers.IO){wrapped.closeAndJoin()}}catch(_:Throwable){Outcome.Failed(failure(FailureCode.IO))}
   if(result is Outcome.Failed)primary.addSuppressed(ContentCloseException(result.failure))
   throw primary
  }
 }
 private inner class Writer(override val holder:Holder,private val delegate:ContentWriter):ContentWriter,Resource {
  private var done=false
  override suspend fun write(buffer:ByteArray,offset:Int,length:Int){if(synchronized(lock){done})throw RemoteRouteException(FailureCode.DISCONNECTED);stream(holder){delegate.write(buffer,offset,length)}}
  override suspend fun checkpoint():ObjectEvidence {if(synchronized(lock){done})throw RemoteRouteException(FailureCode.DISCONNECTED);return stream(holder){delegate.checkpoint()}}
  @Synchronized override fun close(){if(done)return;try{delegate.close();discardAfterClose()}catch(_:Exception){closeFailure(holder);throw RemoteRouteException(FailureCode.IO)}}
  override fun discardAfterClose(){synchronized(lock){done=true;holder.resources.remove(this);publish()}}
 }
 private suspend fun <T> stream(h:Holder,action:suspend()->T):T=try{held(h,continuation=true,action=action)}catch(e:CancellationException){throw e}catch(e:Reject){throw RemoteRouteException(e.code)}catch(_:Exception){throw RemoteRouteException(FailureCode.IO)}
 /** Only declared observed ports use these typed, sanitized module failures. Preserve
  * pre-effect refusal versus post-effect ambiguity without exporting library text/cause. */
 private fun observedFailureCode(error:Exception):FailureCode=when(error){
  is SftpIoException->error.failure.code
  is SmbIoException->error.failure.code
  is WebDavIoException->error.failure.code
  is RemoteRouteException->error.code
  else->FailureCode.IO
 }
 private suspend fun <T> observedStream(h:Holder,action:suspend()->T):T=try{held(h,continuation=true,action=action)}
  catch(cancel:CancellationException){throw cancel}
  catch(rejected:Reject){throw RemoteRouteException(rejected.code)}
  catch(error:Exception){throw RemoteRouteException(observedFailureCode(error))}
 private fun reserveStream(){synchronized(lock){if(holders.values.sumOf{it.resources.size+it.asyncResources.size}+pendingStreams>=MAX_STREAMS)denied(FailureCode.UNSUPPORTED);pendingStreams++}}
 private fun releaseStreamReservation(){synchronized(lock){pendingStreams--}}
 private fun register(resource:Resource){synchronized(lock){
  if(resource.holder.phase !in setOf(RemoteRoutePhase.ACTIVE,RemoteRoutePhase.NO_NEW_CALLS))denied(FailureCode.DISCONNECTED)
  if(holders.values.sumOf{it.resources.size+it.asyncResources.size}>=MAX_STREAMS)denied(FailureCode.UNSUPPORTED)
  resource.holder.resources+=resource;publish()
 }}
 private inner class OwnedReader(override val holder:Holder,private val actual:OwnedObservedRead,
  private val request:ObservedReadRequest):OwnedObservedRead,AsyncResource {
  override val id=actual.id
  private val closeLock=Mutex();private var done=false;private var failed=false
  override fun snapshot()=actual.snapshot()
  override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int {
   if(synchronized(lock){done||failed})throw RemoteRouteException(FailureCode.DISCONNECTED)
   return observedStream(holder){actual.read(buffer,offset,length)}
  }
  override suspend fun finish():Outcome<ObservedReadReceipt> {
   if(synchronized(lock){done||failed})return Outcome.Failed(failure(FailureCode.DISCONNECTED))
   return try{observedStream(holder){actual.finish()}}catch(e:CancellationException){throw e}catch(error:RemoteRouteException){Outcome.Failed(failure(error.code))}catch(_:Exception){Outcome.Failed(failure(FailureCode.IO))}
  }
  override fun abort(){
   if(synchronized(lock){done||failed})return
   try{actual.abort()}catch(_:Exception){synchronized(lock){failed=true};closeFailure(holder)}
  }
  override suspend fun settle()=closeAndJoin()
  override suspend fun closeAndJoin():Outcome<Unit> = withContext(NonCancellable+Dispatchers.IO){
   closeLock.lock()
   try{
    if(synchronized(lock){failed})return@withContext Outcome.Failed(failure(FailureCode.IO))
    if(synchronized(lock){done})return@withContext Outcome.Success(Unit)
    abort()
    if(synchronized(lock){failed})return@withContext Outcome.Failed(failure(FailureCode.IO))
    val result=try{actual.closeAndJoin()}catch(_:Exception){Outcome.Failed(failure(FailureCode.IO))}
    val state=try{actual.snapshot()}catch(_:Exception){null}
    if(result is Outcome.Success&&state?.id==id&&state.request==request&&state.state==ObservedReadState.CLOSED){
     synchronized(lock){done=true;holder.asyncResources.remove(this@OwnedReader);publish()};Outcome.Success(Unit)
    }else{
     synchronized(lock){failed=true};closeFailure(holder);Outcome.Failed(failure(FailureCode.IO))
    }
   }finally{closeLock.unlock()}
  }
 }
 /** Registered on the ORIGINAL holder before any scalar return. Abort is only a signal;
  * a failed actual join remains sticky even if the delegate later returns a no-op. */
 private inner class OwnedWriter(override val holder:Holder,private val actual:ObservedPathStreamWriter,
  private val attempt:String):ObservedPathStreamWriter,AsyncResource {
  private val closeLock=Mutex();private var done=false;private var failed=false;private var joinAttempted=false
  fun belongsToAttempt(original:String)=attempt==original
  override suspend fun write(buffer:ByteArray,offset:Int,length:Int){
   require(offset>=0&&length>=0&&offset<=buffer.size-length&&length<=65536)
   val owned=buffer.copyOfRange(offset,offset+length)
   try{
    if(synchronized(lock){done||failed})throw RemoteRouteException(FailureCode.DISCONNECTED)
    observedStream(holder){actual.write(owned,0,owned.size)}
   }finally{owned.fill(0)}
  }
  override suspend fun finish():ObservedPathMutationReceipt {
   if(synchronized(lock){done||failed})throw RemoteRouteException(FailureCode.DISCONNECTED)
   return observedStream(holder){actual.finish().also{receipt->
    receipt.result.actual?.location?.let{location->
     if(synchronized(lock){holder.attempts.getValue(attempt).actual==null})returned(holder,attempt,location,true)
     same(holder,location)
    }
   }}
  }
  override fun abort(){
   if(synchronized(lock){done||failed})return
   try{actual.abort()}catch(_:Exception){synchronized(lock){failed=true};closeFailure(holder)}
  }
  override suspend fun closeAndJoin(){if(settle() is Outcome.Failed)throw RemoteRouteException(FailureCode.IO)}
  override suspend fun settle():Outcome<Unit> = withContext(NonCancellable+Dispatchers.IO){
   closeLock.lock()
   try{
    if(synchronized(lock){done})return@withContext Outcome.Success(Unit)
    if(joinAttempted)return@withContext Outcome.Failed(failure(FailureCode.IO))
    joinAttempted=true
    abort()
    try{actual.closeAndJoin()}catch(_:Exception){synchronized(lock){failed=true}}
    if(synchronized(lock){failed}){closeFailure(holder);Outcome.Failed(failure(FailureCode.IO))}
    else{synchronized(lock){done=true;holder.asyncResources.remove(this@OwnedWriter);publish()};Outcome.Success(Unit)}
   }finally{closeLock.unlock()}
  }
 }
 private fun frozen(source:ObservedPathSource)=ObservedReadRequest(source,Instant.EPOCH,1).owned().source
 private fun frozen(parent:ObservedPathDirectory)=frozen(ObservedPathSource(parent.location,parent.expected)).let{ObservedPathDirectory(it.location,it.expected)}
 private fun observedBackend(h:Holder,verb:ObservedPathVerb,kind:ObservedPathInterpretation):StorageBackend {
  val backend=h.owned.backend
  if(!ownedMutationRouting||backend !is OwnedIoInspection||verb !in backend.observedPathCapabilities()||kind !in backend.observedPathInterpretations())denied(FailureCode.UNSUPPORTED)
  return backend
 }
 private suspend fun openObservedWriter(location:Location,others:List<Location>,kind:ObservedPathInterpretation,
  verb:ObservedPathVerb,operationId:String,rawName:String,
  retain:suspend(ObservedPathOutput)->Unit,
  open:suspend(StorageBackend,suspend(ObservedPathOutput)->Unit)->Outcome<ObservedPathStreamWriter>):Outcome<ObservedPathStreamWriter> {
  if(!ownedMutationRouting)return Outcome.Failed(failure(FailureCode.UNSUPPORTED))
  var captured:OwnedWriter?=null;var delivered=false;var reserved=false
  try{
   val answer:Outcome<ObservedPathStreamWriter> = result{
    val h=choose(location);same(h,*others.toTypedArray());val backend=observedBackend(h,verb,kind)
    reserveStream();reserved=true
    val bound=effects.selected();val deferred=DeferredEffectAttempt(h,verb.name,location,operationId,others.firstOrNull(),rawName)
    held(h,requireEffect=bound,onEffectReserved=deferred::reserved,onEffectAcknowledged=deferred::acknowledge){
     if(!bound)deferred.reserved()
     when(val opened=open(backend){output->
      // Actual known address is custody BEFORE callback/context validation, not permission
      // to follow it. The engine callback must see the original port's returned facts.
      returned(h,deferred.original(),output.location,true)
      retain(output)
      if(output.backendId!=backend.id||output.operationId!=operationId||output.interpretation!=kind)denied(FailureCode.AMBIGUOUS_OUTCOME)
      same(h,output.location)
     }){
      is Outcome.Failed->opened
      is Outcome.Success->{
       val writer=OwnedWriter(h,opened.value,deferred.original());captured=writer
       synchronized(lock){check(holders[h.handle]===h);h.asyncResources+=writer;publish()}
       if(synchronized(lock){h.phase !in setOf(RemoteRoutePhase.ACTIVE,RemoteRoutePhase.NO_NEW_CALLS)})denied(FailureCode.DISCONNECTED)
       Outcome.Success(writer)
      }
     }
    }
   }
   currentCoroutineContext().ensureActive();delivered=true;return answer
  }finally{
   if(reserved)releaseStreamReservation()
   if(!delivered)captured?.settle() // Failed cleanup remains held by original route.
  }
 }
 /** Facts from exact retained holders, including retired endpoints. Never choose(location),
  * open a client, refresh a context or re-resolve an old resource into a new activation. */
 private fun inspectOwnedIo(protocol:RemoteProtocol,limit:Int):Outcome<OwnedIoCustodySnapshot> {
  if(limit !in 1..1000)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Owned remote inspection limit must be 1–1000"))
  val original=synchronized(lock){holders.values.filter{it.endpoint.protocol==protocol}.toList()}
  val facts=ArrayList<OwnedIoCustodyFact>();var truncated=false
  for(h in original) {
   val inspector=h.ownedOrNull?.backend as? OwnedIoInspection?:continue
   when(val inspected=inspector.inspectOwnedIo(maxOf(1,limit-facts.size))) {
    is Outcome.Failed->return Outcome.Failed(failure(inspected.failure.code))
    is Outcome.Success->{
     val iterator=inspected.value.entries.iterator()
     while(iterator.hasNext()) {
      if(facts.size==limit){truncated=true;break}
      val fact=iterator.next()
      if(fact.backendId!=protocolId(protocol))return Outcome.Failed(failure(FailureCode.CHANGED))
      facts+=fact
     }
     truncated=truncated||inspected.value.truncated
    }
   }
  }
  return Outcome.Success(OwnedIoCustodySnapshot(facts,truncated))
 }
 private inner class Port(private val protocol:RemoteProtocol):StorageBackend,OwnedIoInspection {
  override val id=protocolId(protocol)
  override fun accepts(location:Location)=location is Location.Remote&&location.endpoint.protocol==protocol
  override fun inspectOwnedIo(limit:Int)=this@RuntimeRemotes.inspectOwnedIo(protocol,limit)
  // Production composition keeps mutation routing closed. The explicitly selected internal
  // route integration is exercised independently before enabling any app mutation choices.
  private fun ownedReadBackends()=synchronized(lock){holders.values.filter{it.endpoint.protocol==protocol&&it.phase==RemoteRoutePhase.ACTIVE}.mapNotNull{it.ownedOrNull?.backend}}
   .filter{it is OwnedIoInspection&&ObservedPathVerb.READ_OWNED in it.observedPathCapabilities()}
  private fun mutationBackends()=if(!ownedMutationRouting)emptyList()else synchronized(lock){holders.values.filter{it.endpoint.protocol==protocol&&it.phase==RemoteRoutePhase.ACTIVE}.mapNotNull{it.ownedOrNull?.backend}.filterIsInstance<OwnedIoInspection>().filterIsInstance<StorageBackend>()}
  override fun observedPathCapabilities():Set<ObservedPathVerb> {
   val allowed=setOf(ObservedPathVerb.READ,ObservedPathVerb.CREATE_FILE_STREAM,ObservedPathVerb.CREATE_FILE_OWNED,ObservedPathVerb.REPLACE_FILE_OWNED)
   return (if(ownedReadBackends().isEmpty())emptySet()else setOf(ObservedPathVerb.READ_OWNED))+mutationBackends().flatMap{it.observedPathCapabilities().filter{verb->verb in allowed}}
  }
  override fun observedPathInterpretations()=(ownedReadBackends()+mutationBackends()).flatMap{it.observedPathInterpretations()}.toSet()
  override suspend fun inspectObservedFile(source:ObservedPathSource,afterOwnRead:Boolean):Outcome<DirectoryEntry> {
   val owned=try{frozen(source)}catch(_:Exception){return Outcome.Failed(failure(FailureCode.INVALID_INPUT))}
   return result{val h=choose(owned.location);val backend=observedBackend(h,ObservedPathVerb.READ,owned.interpretation)
    held(h){when(val actual=backend.inspectObservedFile(owned,afterOwnRead)){is Outcome.Failed->actual;is Outcome.Success->{same(h,actual.value.location);if(actual.value.location!=owned.location)denied(FailureCode.CHANGED);actual}}}}
  }
  override suspend fun openReadObserved(source:ObservedPathSource,offset:Long):Outcome<ContentReader> {
   val owned=try{frozen(source)}catch(_:Exception){return Outcome.Failed(failure(FailureCode.INVALID_INPUT))}
   return result{val h=choose(owned.location);val backend=observedBackend(h,ObservedPathVerb.READ,owned.interpretation)
    reserveStream();try{held(h){when(val opened=backend.openReadObserved(owned,offset)){
     is Outcome.Failed->opened
     is Outcome.Success->{Outcome.Success(returnedReader(h,opened.value,true))}
    }}}finally{releaseStreamReservation()}}
  }
  override suspend fun openCreateObserved(request:ObservedPathCreateRequest,retain:suspend(ObservedPathOutput)->Unit):Outcome<ObservedPathStreamWriter> {
   val owned=try{request.copy(parent=frozen(request.parent))}catch(_:Exception){return Outcome.Failed(failure(FailureCode.INVALID_INPUT))}
   val verb=if(owned.interpretation==ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)ObservedPathVerb.CREATE_FILE_STREAM else ObservedPathVerb.CREATE_FILE_OWNED
   return openObservedWriter(owned.parent.location,listOf(owned.parent.location),owned.interpretation,verb,owned.operationId,owned.rawName,retain){backend,callback->backend.openCreateObserved(owned,callback)}
  }
  override suspend fun openReplaceOwnedObserved(request:ObservedPathReplaceRequest,retain:suspend(ObservedPathOutput)->Unit):Outcome<ObservedPathStreamWriter> {
   val owned=try{request.copy(source=frozen(request.source),parent=frozen(request.parent))}catch(_:Exception){return Outcome.Failed(failure(FailureCode.INVALID_INPUT))}
   return openObservedWriter(owned.source.location,listOf(owned.parent.location),owned.source.interpretation,ObservedPathVerb.REPLACE_FILE_OWNED,owned.operationId,owned.source.expected.rawName,retain){backend,callback->backend.openReplaceOwnedObserved(owned,callback)}
  }
  override suspend fun openReadOwnedObserved(request:ObservedReadRequest,retain:(OwnedObservedRead)->Unit):Outcome<Unit> {
   val owned=try{request.owned()}catch(_:Exception){return Outcome.Failed(failure(FailureCode.INVALID_INPUT))}
   if(owned.maxObservedBytes==0L||owned.offsetBytes!=0L||!accepts(owned.source.location)||!owned.source.interpretation.accepts(owned.source.location))
    return Outcome.Failed(failure(FailureCode.UNSUPPORTED))
   return result{
    val h=choose(owned.source.location);val backend=h.owned.backend
    if(backend !is OwnedIoInspection||ObservedPathVerb.READ_OWNED !in backend.observedPathCapabilities()||owned.source.interpretation !in backend.observedPathInterpretations())
     return@result Outcome.Failed(failure(FailureCode.UNSUPPORTED))
    reserveStream();var captured:OwnedReader?=null;var opened=false
    try{held(h){
     val result=backend.openReadOwnedObserved(owned){actual->
      val state=actual.snapshot()
      check(captured==null&&state.id==actual.id&&state.request==owned&&state.state==ObservedReadState.OPENING&&state.observedBytes==0L&&state.readCalls==0L&&!state.eofObserved&&state.receipt==null)
      val reader=OwnedReader(h,actual,owned);captured=reader
      synchronized(lock){
       // A late callback still belongs to THIS closing holder. Calls are joined before its
       // final resource scan; never resolve it through an equal endpoint/new activation.
       check(holders[h.handle]===h);h.asyncResources+=reader;publish()
      }
      if(synchronized(lock){h.phase !in setOf(RemoteRoutePhase.ACTIVE,RemoteRoutePhase.NO_NEW_CALLS)})denied(FailureCode.DISCONNECTED)
      retain(reader)
     }
     opened=result is Outcome.Success;result
    }}finally{
     releaseStreamReservation()
     if(!opened)captured?.closeAndJoin() // Sticky failure remains in both actual registries.
    }
   }
  }
  override suspend fun inspect(location:Location)=result{val h=choose(location);held(h){when(val value=h.owned.backend.inspect(location)){is Outcome.Failed->value;is Outcome.Success->{same(h,value.value.location);value}}}}
  override suspend fun capabilities(location:Location)=result{val h=choose(location);held(h){h.owned.backend.capabilities(location)}}
  override suspend fun parent(location:Location)=result{val h=choose(location);held(h){when(val value=h.owned.backend.parent(location)){is Outcome.Failed->value;is Outcome.Success->{(value.value as? ParentNavigation.Available)?.let{same(h,it.location)};value}}}}
  override suspend fun list(location:Location,emit:suspend(ListingEvent)->Unit)=result{val h=choose(location);held(h){h.owned.backend.list(location){event->if(event is ListingEvent.Entries)event.entries.forEach{same(h,it.location)};emit(if(event is ListingEvent.Incomplete)ListingEvent.Incomplete(failure(event.failure.code))else event)}}}
  override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader> = result{
   val h=choose(location);reserveStream();try{held(h){when(val opened=h.owned.backend.openRead(location,expected,offset)){
    is Outcome.Failed->opened
    is Outcome.Success->{Outcome.Success(returnedReader(h,opened.value,false))}
   }}}finally{releaseStreamReservation()}
  }
  override suspend fun create(parent:Location,rawName:String,kind:CreationKind)=mutation(parent,"CREATE",rawName=rawName,actual={it.location}){h->h.owned.backend.create(parent,rawName,kind)}
  override suspend fun stage(parent:Location,operationId:String):Outcome<StagedObject> = result{
   val h=choose(parent);held(h){
    val attempt=begin(h,"STAGE",parent,operationId)
    when(val value=h.owned.backend.stage(parent,operationId)){
     is Outcome.Failed->value
     is Outcome.Success->{val stage=value.value;same(h,stage.location);if(stage.backendId!=id||stage.operationId!=operationId)denied(FailureCode.AMBIGUOUS_OUTCOME)
      synchronized(lock){if(h.phase !in setOf(RemoteRoutePhase.ACTIVE,RemoteRoutePhase.NO_NEW_CALLS))denied(FailureCode.AMBIGUOUS_OUTCOME);stages[stage]=StageOwner(h,attempt);returned(h,attempt,stage.location,true)};value}
    }
   }
  }
  override suspend fun openWrite(stage:StagedObject,resume:ResumePoint?):Outcome<ContentWriter> = result{
   val owner=synchronized(lock){stages[stage]}?:denied(FailureCode.UNSUPPORTED)
   val h=owner.holder
   if(stage.backendId!=id)denied(FailureCode.INVALID_INPUT)
   reserveStream();try{held(h,continuation=true){
    synchronized(lock){if(owner.consumed)denied(FailureCode.UNSUPPORTED);owner.consumed=true}
    when(val value=h.owned.backend.openWrite(stage,resume)){
     is Outcome.Failed->value
     is Outcome.Success->{val writer=Writer(h,value.value);try{register(writer);Outcome.Success(writer)}catch(e:Exception){try{writer.close()}catch(close:Exception){e.addSuppressed(close)};throw e}}
    }
   }}finally{releaseStreamReservation()}
  }
  override suspend fun publish(stage:StagedObject,expected:ObjectEvidence,parent:Location,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee):Outcome<MutationReceipt> = result{
   val owner=synchronized(lock){stages[stage]}?:denied(FailureCode.UNSUPPORTED);val h=owner.holder;if(stage.backendId!=id)denied(FailureCode.INVALID_INPUT);same(h,parent)
   held(h,continuation=true){val attempt=begin(h,"PUBLISH",parent,stage.operationId,rawName=rawName);when(val value=h.owned.backend.publish(stage,expected,parent,rawName,destination,guarantee)){
    is Outcome.Failed->value;is Outcome.Success->{returned(h,attempt,value.value.observed?.location);value}
   }}
  }
  override suspend fun rename(source:SourceObject,parent:Location,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee)=mutation(source.location,"RENAME",listOf(parent),rawName=rawName,actual={it.observed?.location}){it.owned.backend.rename(source,parent,rawName,destination,guarantee)}
  override suspend fun delete(source:SourceObject,guarantee:MutationGuarantee)=mutation(source.location,"DELETE",actual={it.observed?.location}){it.owned.backend.delete(source,guarantee)}
  override suspend fun setMode(source:SourceObject,mode:PosixMode)=mutation(source.location,"MODE",actual={it.location}){it.owned.backend.setMode(source,mode)}
  override suspend fun setOwner(source:SourceObject,uid:Int?,gid:Int?)=mutation(source.location,"OWNER",actual={it.location}){it.owned.backend.setOwner(source,uid,gid)}
  override suspend fun setModified(source:SourceObject,time:Instant)=mutation(source.location,"MTIME",actual={it.location}){it.owned.backend.setModified(source,time)}
  override suspend fun createLink(parent:Location,rawName:String,target:LinkTarget,guarantee:MutationGuarantee)=mutation(parent,"LINK",other=if(target is LinkTarget.Hard)listOf(target.source.location)else emptyList(),rawName=rawName,actual={it.location}){it.owned.backend.createLink(parent,rawName,target,guarantee)}
  // Bound and ADR0008 methods inherit explicit UNSUPPORTED. Never inspect then fall back to
  // these unbound ports, derive stronger evidence, or select CHECKED/OBSERVED implicitly.
 }
}
