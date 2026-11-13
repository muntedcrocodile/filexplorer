// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionFactory
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPEngine
import net.schmizz.sshj.sftp.PacketType
import java.io.IOException
import java.io.InputStream
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Internal fixed-default fault boundary; never supplies use or witness authority. */
internal interface SftpReservationHooks {
 fun useCaptured() {}
 fun requiredRegistered(actual:SftpNamespaceOwner.Required) {}
 companion object { val NONE=object:SftpReservationHooks{} }
}

/** Required journal/actual issuers are injected ONCE. No helper owner/default factory is
 * installed here; no public facts-admit API, AvailableSsh or file identity upgrade.
 * All fsync/network/issuer work happens off the registry lock. Unknown records never evict.
 */
class SftpNamespaceOwner internal constructor(private val routes:SshRouteAuthority,private val helpers:HelperAdmissionAuthority,private val journal:SshAdmissionJournal,private val sockets:()->OwnedSshSocket,private val reservationHooks:SftpReservationHooks=SftpReservationHooks.NONE){
 constructor(routes:SshRouteAuthority,helpers:HelperAdmissionAuthority,journal:SshAdmissionJournal):this(routes,helpers,journal,::OwnedSshSocket)
 private class Scope(val id:String,val route:SshRoutePermit,val helper:HelperAdmission,val profile:SftpProfile):SftpWitnessScope{
  var reference:HelperReference?=null;var observation:HelperNamespaceObservation?=null;var phase="RESERVED";var pending=0
  override fun toString()="SftpWitnessScope([opaque])"
 }
 private enum class UseStage { UNTOUCHED, RESERVE_STARTED, USE_CAPTURED, CLEANUP_STARTED }
 private enum class UsePurpose { SFTP_CLIENT }
 /** Exists before issuer call. Absent capability after a started call is UNKNOWN, not
  * absence of a child. This actual row holds scope/helper/quota until positive transfer. */
 private class PendingUse(val scope:Scope,val id:String,val route:SshRoutePermit,
  val purpose:UsePurpose=UsePurpose.SFTP_CLIENT) {
  var stage=UseStage.UNTOUCHED;var use:SshUsePermit?=null;var candidate:Required?=null
  var primary:Throwable?=null;var secondary:Throwable?=null;var held=false
 }
 private class Report(val member:Required):SftpNamespaceReport {var consumed=false;var consuming=false;var consumeFailed=false;var retiring=false;var retireFailed=false;override fun toString()="SftpNamespaceReport([opaque])"}
 internal enum class Publication { PENDING, PUBLISHING, PUBLISHED, HELD }
 internal class Dual internal constructor(val opening:SftpClientOpening,val custody:SftpOwnedCustody.Reservation) {
  var state:SftpOwnedState?=null;var observer:Job?=null;var primary:Throwable?=null
  var publication=Publication.PENDING;val done=CompletableDeferred<Publication>()
  val constructed=CompletableDeferred<Unit>();var local:SftpLocalDisposition?=null;var returned=false;var startup=false;var checking=false;var startEntered=false;var finalizing=false;var finalFailed=false;var routeBound=false
 }
 internal class Required internal constructor(internal val owner:SftpNamespaceOwner,internal val id:String,internal val scopeToken:SftpWitnessScope,internal val use:SshUsePermit,internal val request:ByteArray){
  internal var actual:SftpConnection?=null;internal var socket:OwnedSshSocket?=null;internal var retirement:SshLocalRetirement?=null
  internal var constructionPrimary:Throwable?=null;internal var constructionSecondary:Throwable?=null
  internal var socketAllocated=false
  internal var dual:Dual?=null
  fun bindOwned(profile:SftpProfile,opening:SftpClientOpening,custody:SftpOwnedCustody.Reservation)=owner.bindOwned(this,profile,opening,custody)
  fun allocateOwnedSocket():OwnedSshSocket=owner.allocateOwnedSocket(this)
  fun bindOwnedState(state:SftpOwnedState)=owner.bindOwnedState(this,state)
  fun captureOwned(actual:SftpConnection)=owner.captureOwned(this,actual)
  fun requireCanonicalOwned(actual:SftpConnection,profile:SftpProfile)=owner.requireCanonicalOwned(this,actual,profile)
  fun returnedOwned(actual:SftpConnection)=owner.returnedOwned(this,actual)
  fun failedOwned(binding:Dual,primary:Throwable)=owner.failedOwned(this,binding,primary)
  fun noAllocationOwned()=owner.noAllocationOwned(this)
  suspend fun awaitOwned(actual:SftpConnection,state:SftpOwnedState,opening:SftpClientOpening)=owner.awaitOwned(this,actual,state,opening)
  fun startOwned(ssh:SSHClient,actual:SftpConnection,timeout:Int,resources:SftpOwnedResources):SFTPClient=owner.startOwned(this,ssh,actual,timeout,resources)
  internal var engine:SFTPEngine?=null;internal var subsystem:Session.Subsystem?=null;internal var gate:SftpNamespaceStartupGate?=null
  internal var witness:NamespaceObservation?=null;internal var phase="RESERVED";internal var admitted=false;internal var invalid=false;internal var closed=false;internal var closeFailed=false;internal var localSettled=false
  internal val closeLock=Any()
  fun attach(actual:SftpConnection,socket:OwnedSshSocket)=owner.attach(this,actual,socket)
  fun newSocket():OwnedSshSocket=owner.newSocket(this)
  fun beforeConnect(actual:SftpConnection)=if(dual==null)owner.beforeStartup(this,actual)else owner.beforeOwnedStartup(this,actual)
  fun start(ssh:SSHClient,actual:SftpConnection,timeout:Int):SFTPClient=owner.start(this,ssh,actual,timeout)
  fun lost()=if(dual==null)owner.lost(this)else owner.lostOwned(this)
  fun close(actual:SftpConnection):Boolean=owner.close(this,actual)
  fun localReleased(actual:SftpConnection)=owner.localReleased(this,actual)
  fun constructionRetired()=owner.constructionRetired(this)
 }
 private val lock=Any();private val persistence=Any()
 private class Factory(val actual:SftpWitnessFactory,val scope:Scope){var phase="OPENING"}
 private val factories=IdentityHashMap<SftpWitnessFactory,Factory>()
 private val pendingUses=IdentityHashMap<PendingUse,PendingUse>()
 private val scopes=IdentityHashMap<SftpWitnessScope,Scope>();private val members=IdentityHashMap<Required,Required>();private val reports=IdentityHashMap<SftpNamespaceReport,Report>()
 // Bounded delivered local-publication history, never current namespace authority.
 private val retiredOwned=IdentityHashMap<Required,Dual>()
 private var poisoned=false;private var next=0L;private val incarnation=UUID.randomUUID().toString()
 companion object {const val MAX_SCOPES=8;const val MAX_CLIENTS=64;const val MAX_REPORTS=128;const val MAX_JOURNAL_KEYS=128}
 private fun id():String {if(next>=MAX_JOURNAL_KEYS)throw IOException("Namespace journal ID capacity");return "$incarnation:${++next}"}
 private fun scope(token:SftpWitnessScope):Scope=synchronized(lock){scopes[token]?:throw IOException("Namespace foreign scope")}
 private fun member(r:Required):Required=synchronized(lock){if(members[r]!==r)throw IOException("Namespace foreign use");r}
 private fun <T> Outcome<T>.value():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw SftpIoException(failure)}
 private fun <T> result(block:()->T):Outcome<T> = try{Outcome.Success(block())}catch(e:java.util.concurrent.CancellationException){throw e}catch(e:SftpIoException){Outcome.Failed(e.failure)}catch(_:Exception){Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Namespace admission unavailable or held"))}
 private fun persist(s:Scope,r:Required?,phase:NamespaceJournalPhase){
  val record=synchronized(lock){
   if(poisoned)throw IOException("Namespace journal held")
   NamespaceJournalRecord(r?.id?:s.id,s.profile.endpoint.id.value,phase,r?.request?.let(SftpNamespaceWire::hex)?:"",r?.witness?.encoded()?.let(SftpNamespaceWire::hex)?:"")
  }
  // Every field is bounded BEFORE an injected encoder/store can allocate its aggregate.
  if(record.id.length>64||record.endpointId.length>256||record.requestHex.length>192||record.receiptHex.length>416)throw IOException("Namespace journal field bound")
  try{synchronized(persistence){journal.persist(record).value()}}catch(e:Exception){synchronized(lock){poisoned=true};throw e}
 }
 /** New dual path: external journal call never under a namespace/persistence monitor.
  * The injected actual journal owns its own store serialization. */
 private fun persistOwned(s:Scope,r:Required,phase:NamespaceJournalPhase){
  val record=synchronized(lock){
   if(poisoned)throw IOException("Namespace journal held")
   NamespaceJournalRecord(r.id,s.profile.endpoint.id.value,phase,SftpNamespaceWire.hex(r.request),r.witness?.encoded()?.let(SftpNamespaceWire::hex)?:"")
  }
  check(record.id.length<=64&&record.endpointId.length<=256&&record.requestHex.length==192&&record.receiptHex.length in setOf(0,416))
  try{journal.persist(record).value()}catch(primary:Throwable){synchronized(lock){poisoned=true};throw primary}
 }
 private fun beforeOwnedStartup(r:Required,actual:SftpConnection){
  member(r);val s=scope(r.scopeToken);val d=synchronized(lock){checkNotNull(r.dual)}
  actual.requireWitnessedOwned(r,checkNotNull(d.state),d.opening,d.custody)
  val previous=synchronized(lock){
   check(r.actual===actual&&!d.checking&&!r.closed&&!r.invalid&&r.socket?.outputRevoked()==false&&r.phase in setOf("RESERVED","STARTING"))
   d.checking=true;d.startup=true;r.phase
  }
  try{
   check(s)
   persistOwned(s,r,if(previous=="RESERVED")NamespaceJournalPhase.ADMITTED_BEFORE_CONNECT else NamespaceJournalPhase.STARTUP)
   routes.checkStartup(r.use).value()
   synchronized(lock){check(!r.invalid&&!r.closed&&r.socket?.outputRevoked()==false);r.phase="STARTING"}
  }finally{synchronized(lock){d.checking=false}}
 }
 /** Gate callback runs under its library read monitor: pure invalidation/revoke and
  * nonblocking actual-owner signal ONLY. No issuer/journal work in that monitor.
  * Existing durable STARTUP remains uncertain, never converted to no-send. */
 private fun signalOwnedLoss(r:Required){
  val state=synchronized(lock){
   if(members[r]!==r||r.closed)return
   if(!r.invalid){r.invalid=true;r.phase=if(r.admitted)"STREAM_LOST" else "UNKNOWN"}
   r.dual?.state
  }
  r.socket?.revokeOutput();state?.requestClose()
 }
 private fun lostOwned(r:Required){
  val notify=synchronized(lock){if(members[r]!==r||r.closed||r.invalid)false else{r.invalid=true;r.phase=if(r.admitted)"STREAM_LOST" else "UNKNOWN";true}}
  if(!notify)return
  var primary:Throwable?=null
  try{if(!r.admitted)routes.completeUse(r.use,SshUseDisposition.UNKNOWN).value()}catch(failure:Throwable){primary=failure}
  try{persistOwned(scope(r.scopeToken),r,NamespaceJournalPhase.UNKNOWN)}catch(failure:Throwable){if(primary==null)primary=failure}
  primary?.let{throw it}
 }
 private fun check(s:Scope){
  if(synchronized(lock){poisoned||scopes[s]!==s||s.phase!="READY"})throw IOException("Namespace scope unavailable")
  val route=routes.resolveRoute(s.route).value()
  if(route.endpoint!=s.profile.endpoint||route.phase !in setOf(SshRouteAdmissionPhase.PROBING,SshRouteAdmissionPhase.ACTIVE))throw IOException("Namespace route unavailable")
  routes.verifyProfile(s.route,s.profile).value()
  val current=helpers.resolveHelper(s.helper,s.route).value();val original=checkNotNull(s.observation)
  if(current.endpoint!=original.endpoint||!current.namespace.sameNamespace(original.namespace)||!current.nonce().contentEquals(original.nonce()))throw IOException("Namespace helper changed")
 }
 suspend fun issueScope(route:SshRoutePermit,helper:HelperAdmission,profile:SftpProfile):Outcome<SftpWitnessScope> = withContext(Dispatchers.IO){result{
  if(profile.endpoint.id.value.length>256)throw IOException("Namespace endpoint bound")
  val s=synchronized(lock){if(poisoned||scopes.size>=MAX_SCOPES)throw IOException("Namespace scope capacity");Scope(id(),route,helper,profile).also{scopes[it]=it}}
  try{
   routes.verifyProfile(route,profile).value();val fact=routes.resolveRoute(route).value()
   if(fact.endpoint!=profile.endpoint||fact.phase !in setOf(SshRouteAdmissionPhase.PROBING,SshRouteAdmissionPhase.ACTIVE))throw IOException("Namespace route refused")
   val observation=helpers.resolveHelper(helper,route).value();if(observation.endpoint!=profile.endpoint)throw IOException("Namespace helper endpoint")
   val reference=helpers.retainHelper(helper).value()
   synchronized(lock){s.reference=reference;s.observation=observation}
   persist(s,null,NamespaceJournalPhase.SCOPE_HELD)
   synchronized(lock){s.phase="READY"};s
  }catch(e:Exception){synchronized(lock){s.phase="HELD_FAILURE"};throw e}
 }}
 /** Concrete factory issue is not App mapping authority. Actual App registry must
  * resolve its own original helper/cohort; public issuer interfaces cannot mint that. */
 suspend fun issueFactory(token:SftpWitnessScope):Outcome<SftpWitnessFactory> = withContext(Dispatchers.IO){result{
  val s=scope(token)
  val slot=synchronized(lock){
   factories.values.firstOrNull{it.scope===s}?.also{check(it.phase=="READY")} ?: run{
    check(scopes[s]===s&&s.phase=="READY"&&!poisoned&&factories.size<MAX_SCOPES)
    Factory(SftpWitnessFactory.issued(this@SftpNamespaceOwner,s,s.profile),s).also{factories[it.actual]=it}
   }
  }
  try{check(s);synchronized(lock){check(factories[slot.actual]===slot);slot.phase="READY"};slot.actual}
  catch(primary:Throwable){synchronized(lock){slot.phase="HELD"};throw primary}
 }}
 internal fun requireFactory(factory:SftpWitnessFactory,token:SftpWitnessScope,profile:SftpProfile){
  val s=synchronized(lock){val slot=factories[factory]?:throw IOException("Foreign namespace factory");check(slot.phase=="READY"&&slot.scope===token&&slot.scope.profile===profile);slot.scope}
  factory.requireActive()
  check(s)
 }
 internal suspend fun retireFactory(actual:SftpWitnessFactory):Outcome<Unit> = withContext(Dispatchers.IO){result{
  val slot=synchronized(lock){factories[actual]?:throw IOException("Foreign namespace factory")}
  actual.stopIfEmpty() // fences new reservations before removing the actual issuer member
  synchronized(lock){check(factories[actual]===slot&&slot.phase=="READY");factories.remove(actual)};Unit
 }}
 /** Central backend allocator will call this only after its separately coordinated hook.
  * No IO/journal here. Actual admission is durably persisted inside beforeConnect. */
 internal fun connection(token:SftpWitnessScope,profile:SftpProfile,released:(SftpConnection)->Unit):SftpConnection {
  val r=reserveConnection(token,profile)
  try{reservationHooks.requiredRegistered(r);return SftpConnection.witnessed(profile,released,r)}
  catch(primary:Throwable){try{constructionFailed(r,primary)}catch(_:Throwable){};throw primary}
 }
 /** Allocates a registered use, not an SSH client; kept internal for the central allocator. */
 internal fun reserveConnection(token:SftpWitnessScope,profile:SftpProfile):Required {
  val s=scope(token);if(profile!==s.profile)throw IOException("Namespace copied profile")
  val row=synchronized(lock){
   if(poisoned||scopes[s]!==s||s.phase!="READY"||members.size+pendingUses.size>=MAX_CLIENTS)throw IOException("Namespace client capacity")
   PendingUse(s,id(),s.route).also{pendingUses[it]=it;s.pending++}
  }
  try{
   check(s) // untouched row already retains original scope BEFORE checks/issuer/nonce
   synchronized(lock){check(pendingUses[row]===row);row.stage=UseStage.RESERVE_STARTED}
   val use=routes.reserveNewUse(row.route).value()
   synchronized(lock){row.use=use;row.stage=UseStage.USE_CAPTURED}
   reservationHooks.useCaptured() // actual row owns returned cap before any test/entropy callback
   val observation=checkNotNull(s.observation)
   val request=SftpNamespaceWire.request(observation.nonce(),observation.namespace.policyBytes(),observation.namespace.policyGeneration)
   val actual=Required(this,row.id,s,use,request)
   synchronized(lock){
    row.candidate=actual // retain actual partial object before index publication
    check(pendingUses[row]===row&&row.use===use)
    members[actual]=actual // transfer lifetime atomically: no scope/quota gap
    check(pendingUses.remove(row)===row);s.pending--
   }
   return actual
  }catch(primary:Throwable){
   synchronized(lock){if(row.primary==null)row.primary=primary}
   // No finally drop: a started reserve without returned cap retains its actual row.
   val stage=synchronized(lock){row.stage}
   if(stage==UseStage.UNTOUCHED) {
    synchronized(lock){check(pendingUses.remove(row)===row);s.pending--}
   }else if(stage==UseStage.USE_CAPTURED) {
    synchronized(lock){row.stage=UseStage.CLEANUP_STARTED}
    try{
     routes.completeUse(checkNotNull(row.use),SshUseDisposition.LOCAL_NO_SEND).value()
     synchronized(lock){check(pendingUses.remove(row)===row);s.pending--}
    }catch(secondary:Throwable){synchronized(lock){row.secondary=secondary;row.held=true}}
   }else synchronized(lock){row.held=true}
   throw primary // original CE/primary, never cleanup's replacement
  }
 }
 private fun bindOwned(r:Required,profile:SftpProfile,opening:SftpClientOpening,custody:SftpOwnedCustody.Reservation):Dual{
  val s=scope(r.scopeToken);member(r)
  synchronized(lock){check(s.profile===profile&&r.actual==null&&!r.socketAllocated&&r.dual==null&&!r.closed&&!r.invalid)}
  check(s) // actual issuer resolution after Required child is held, never under monitor
  return synchronized(lock){check(scopes[s]===s&&s.phase=="READY"&&!poisoned&&s.profile===profile&&r.actual==null&&!r.socketAllocated&&r.dual==null&&!r.closed&&!r.invalid);Dual(opening,custody).also{r.dual=it}}
 }
 private fun requireCanonicalOwned(r:Required,actual:SftpConnection,profile:SftpProfile){
  member(r);val s=scope(r.scopeToken);check(s)
  val d=synchronized(lock){check(s.profile===profile&&r.actual===actual&&!r.closed&&!r.invalid&&r.socket?.outputRevoked()==false);checkNotNull(r.dual)}
  actual.requireWitnessedOwned(r,checkNotNull(d.state),d.opening,d.custody)
  check(d.returned&&d.primary==null&&!checkNotNull(d.state).closing())
 }
 private fun allocateOwnedSocket(r:Required):OwnedSshSocket{
  member(r);val d=synchronized(lock){check(!r.socketAllocated);checkNotNull(r.dual).also{r.socketAllocated=true}}
  val socket=sockets() // opaque throwing allocator remains held, never a no-send inference
  synchronized(lock){r.socket=socket;r.retirement=SshLocalRetirement(socket)}
  d.opening.captureSocket(socket) // BOTH records before any issuer callback
  routes.bindRetirement(r.use,checkNotNull(r.retirement)).value()
  synchronized(lock){d.routeBound=true};return socket
 }
 private fun bindOwnedState(r:Required,state:SftpOwnedState){
  member(r)
  val d=synchronized(lock){checkNotNull(r.dual).also{check(it.state==null&&state.socket===r.socket&&state.resources!=null);it.state=state}}
  val observer=CoroutineScope(Dispatchers.IO+SupervisorJob()).launch(start=CoroutineStart.LAZY){
   val local=state.observeLocalRetirement() // NEVER c.io / never requests close
   synchronized(lock){d.local=local}
   d.constructed.await() // independent constructor producer must seal before publication
   try{publishOwned(r,d,state,local)}catch(primary:Throwable){
    synchronized(lock){if(d.primary==null)d.primary=primary;d.publication=Publication.HELD;r.invalid=true;r.closeFailed=true}
    d.done.complete(Publication.HELD)
   }
  }
  synchronized(lock){check(d.observer==null);d.observer=observer} // retained BEFORE start
  observer.start()
 }
 private fun captureOwned(r:Required,actual:SftpConnection){
  member(r);val d=synchronized(lock){checkNotNull(r.dual)}
  actual.requireWitnessedOwned(r,checkNotNull(d.state),d.opening,d.custody)
  synchronized(lock){check(r.actual==null);r.actual=actual}
 }
 private fun returnedOwned(r:Required,actual:SftpConnection){
  member(r);val d=synchronized(lock){check(r.actual===actual);checkNotNull(r.dual).also{it.returned=true}}
  d.constructed.complete(Unit)
 }
 private fun failedOwned(r:Required,binding:Dual,primary:Throwable){
  member(r);val d=synchronized(lock){checkNotNull(r.dual).also{check(it===binding);if(it.primary==null)it.primary=primary;r.invalid=true;r.phase="UNKNOWN"}}
  d.constructed.complete(Unit)
  // May fail before a state/observer exists. No Required raw closer or member removal.
  if(d.state==null){synchronized(lock){d.publication=Publication.HELD};d.done.complete(Publication.HELD)}
 }
 private fun noAllocationOwned(r:Required){
  member(r);synchronized(lock){check(!r.socketAllocated&&r.actual==null&&r.dual==null&&r.phase=="RESERVED");r.closed=true;r.invalid=true}
  try{routes.completeUse(r.use,SshUseDisposition.LOCAL_NO_SEND).value();synchronized(lock){members.remove(r)}}
  catch(primary:Throwable){synchronized(lock){r.phase="UNKNOWN";r.closeFailed=true};throw primary}
 }
 private suspend fun awaitOwned(r:Required,actual:SftpConnection,state:SftpOwnedState,opening:SftpClientOpening){
  val d=synchronized(lock){if(members[r]===r)checkNotNull(r.dual)else retiredOwned[r]?:throw IOException("Namespace foreign publication")}
  actual.requireWitnessedOwned(r,state,opening,d.custody)
  check(d.state===state&&d.opening===opening&&r.actual===actual)
  val observer=synchronized(lock){checkNotNull(d.observer)}
  check(currentCoroutineContext()[Job]!==observer){"Namespace observer cannot join itself"}
  val publication=d.done.await()
  observer.join() // Result delivery alone is not actual callback-task settlement.
  if(publication!=Publication.PUBLISHED)throw IOException("Namespace joint retirement held")
 }
 private fun publishOwned(r:Required,d:Dual,state:SftpOwnedState,local:SftpLocalDisposition){
  member(r);val actual=synchronized(lock){r.actual}
  if(!local.retired||actual==null||d.primary!=null||!d.returned)throw IOException("Namespace partial/uncertain local retirement")
  actual.requireWitnessedOwned(r,state,d.opening,d.custody)
  check(state.disposition().retired&&r.socket===state.socket&&d.routeBound)
  val known=synchronized(lock){check(d.publication==Publication.PENDING);d.publication=Publication.PUBLISHING;r.closed=true;r.invalid=true;r.admitted&&r.witness!=null}
  val noSend=synchronized(lock){!d.startup&&r.phase=="RESERVED"}
  if(!known&&!noSend)throw IOException("Namespace unknown startup held")
  persistOwned(scope(r.scopeToken),r,NamespaceJournalPhase.LOCAL_RETIRED)
  routes.completeUse(r.use,if(noSend)SshUseDisposition.LOCAL_NO_SEND else SshUseDisposition.LOCAL_RETIRED,r.retirement).value()
  d.custody.retire() // never removed before positive issuer response
  synchronized(lock){r.localSettled=true;r.phase=if(noSend)"LOCAL_NO_SEND" else "LOCAL_IO_RETIRED_OUTCOME_HELD";d.publication=Publication.PUBLISHED}
  d.done.complete(Publication.PUBLISHED)
 }
 private fun newSocket(r:Required):OwnedSshSocket{
  member(r);synchronized(lock){check(r.dual==null)};synchronized(lock){if(r.socketAllocated)throw IOException("Namespace socket already allocated");r.socketAllocated=true}
  return sockets() // actual default is OwnedSshSocket; fixture injection never runs under lock
 }
 private fun attach(r:Required,actual:SftpConnection,socket:OwnedSshSocket){
  member(r);synchronized(lock){check(r.dual==null)};val cap=SshLocalRetirement(socket)
  synchronized(lock){if(r.actual!=null||r.socket!=null)throw IOException("Namespace duplicate connection");r.actual=actual;r.socket=socket;r.retirement=cap}
  routes.bindRetirement(r.use,cap).value()
 }
 private fun constructionFailed(r:Required,primary:Throwable?=null){
  synchronized(lock){if(r.constructionPrimary==null)r.constructionPrimary=primary}
  try{
   // Actual client/state owns the ONE raw attempt if registered; no early use release.
   r.actual?.let{it.close();return}
   r.socket?.let{it.revokeOutput();try{if(it.rawCloseState()==OwnedSshSocket.RawClose.UNATTEMPTED)it.close();if(!it.rawCloseConfirmed())throw IOException("Namespace raw retirement held")}catch(_:Throwable){synchronized(lock){r.closeFailed=true}}}
   // A throwing opaque socket factory with no captured object is NOT no allocation.
   synchronized(lock){if(r.socketAllocated&&r.socket==null)r.closeFailed=true;r.closed=true;r.invalid=true;r.phase=if(r.closeFailed)"UNKNOWN" else "LOCAL_NO_SEND"}
   routes.completeUse(r.use,if(r.closeFailed)SshUseDisposition.UNKNOWN else SshUseDisposition.LOCAL_NO_SEND).value()
   if(!r.closeFailed)synchronized(lock){check(members.remove(r)===r)}
  }catch(secondary:Throwable){synchronized(lock){if(r.constructionSecondary==null)r.constructionSecondary=secondary;r.closeFailed=true;r.closed=true;r.invalid=true;r.phase="UNKNOWN"};throw secondary}
 }
 private fun constructionRetired(r:Required){
  member(r);synchronized(lock){check(r.dual==null)};check(r.socket?.rawCloseConfirmed()==true)
  routes.completeUse(r.use,SshUseDisposition.LOCAL_NO_SEND).value()
  synchronized(lock){r.closed=true;r.invalid=true;r.phase="LOCAL_NO_SEND";members.remove(r)}
 }
 private fun beforeStartup(r:Required,actual:SftpConnection)=synchronized(r.closeLock){
  synchronized(lock){check(r.dual==null)}
  if(member(r).actual!==actual)throw IOException("Namespace connection identity")
  val s=scope(r.scopeToken);check(s)
  if(synchronized(lock){r.closed||r.invalid||r.phase !in setOf("RESERVED","STARTING")||r.socket?.outputRevoked()!=false})throw IOException("Namespace use closed")
  synchronized(lock){r.dual?.startup=true}
  persist(s,r,if(r.phase=="RESERVED")NamespaceJournalPhase.ADMITTED_BEFORE_CONNECT else NamespaceJournalPhase.STARTUP)
  routes.checkStartup(r.use).value();synchronized(lock){r.phase="STARTING"}
 }
 private fun ingress(r:Required,gate:SftpNamespaceStartupGate,observation:NamespaceObservation){
  member(r);val s=scope(r.scopeToken)
  synchronized(lock){
   if(r.gate!==gate||r.engine==null||r.subsystem==null||r.invalid||r.closed||r.witness!=null||r.phase!="STARTING")throw IOException("Namespace unregistered ingress")
   if(!observation.sameNamespace(checkNotNull(s.observation).namespace))throw IOException("Namespace root/policy mismatch")
   r.witness=observation // received only from the actual registered ingress, immutable
  }
 }
 private fun start(r:Required,ssh:SSHClient,actual:SftpConnection,timeout:Int):SFTPClient{
  beforeStartup(r,actual);val s=scope(r.scopeToken)
  val factory=object:SessionFactory by ssh{
   override fun startSession():Session{
    beforeStartup(r,actual);val session=ssh.startSession()
    return object:Session by session{
     override fun startSubsystem(name:String):Session.Subsystem{
      require(name=="sftp");beforeStartup(r,actual);val sub=session.startSubsystem(name)
      val gate=SftpNamespaceStartupGate(sub.inputStream,r.request,{source,facts->ingress(r,source,facts)},{lost(r)})
      synchronized(lock){if(r.gate!=null||r.subsystem!=null||r.invalid||r.closed)throw IOException("Namespace duplicate channel");r.subsystem=sub;r.gate=gate}
      val output=ownedSftpOutput(sub.outputStream,checkNotNull(r.socket))
      return object:Session.Subsystem by sub{override fun getInputStream():InputStream=gate;override fun getOutputStream()=output}
     }
    }
   }
  }
  try{
   val engine=SFTPEngine(factory);synchronized(lock){if(r.engine!=null)throw IOException("Namespace duplicate engine");r.engine=engine}
   engine.timeoutMs=timeout;engine.init()
   val request=engine.newExtendedRequest(SftpNamespaceWire.NAME).putRawBytes(r.request);if(request.requestID!=1L)throw IOException("Namespace first request raced")
   val response=engine.request(request).retrieve(timeout.toLong(),TimeUnit.MILLISECONDS)
   if(response.type!=PacketType.EXTENDED_REPLY||response.requestID!=1L||r.witness==null)throw IOException("Namespace missing actual witness")
   synchronized(r.closeLock){
    check(s);persist(s,r,NamespaceJournalPhase.WITNESS_FINAL)
    synchronized(lock){if(poisoned||r.invalid||r.closed||reports.size>=MAX_REPORTS||r.socket?.outputRevoked()!=false)throw IOException("Namespace final held");Report(r).also{reports[it]=it};r.phase="FINAL"}
    routes.completeUse(r.use,SshUseDisposition.HELD_AUTHENTICATED).value()
    persist(s,r,NamespaceJournalPhase.STREAM_RELEASED)
    synchronized(lock){if(r.invalid||r.closed||poisoned||r.socket?.outputRevoked()!=false)throw IOException("Namespace release lost");r.phase="STREAM_RELEASED";r.admitted=true;checkNotNull(r.gate).releaseToLegacy()}
   }
   return SFTPClient(engine)
  }catch(e:Exception){lost(r);throw e}
 }
 private fun startOwned(r:Required,ssh:SSHClient,actual:SftpConnection,timeout:Int,resources:SftpOwnedResources):SFTPClient{
  actual.requireOwnedChannel(r,resources,ssh)
  synchronized(lock){val d=checkNotNull(r.dual);check(!d.startEntered);d.startEntered=true}
  beforeOwnedStartup(r,actual);val s=scope(r.scopeToken)
  val captured=boundedSftpSessions(ownedSftpSessions(ssh,checkNotNull(r.socket),resources),checkNotNull(r.dual?.state))
  val factory=object:SessionFactory by captured{
   override fun startSession():Session{
    beforeOwnedStartup(r,actual);val session=captured.startSession()
    return object:Session by session{
     override fun startSubsystem(name:String):Session.Subsystem{
      require(name=="sftp");beforeOwnedStartup(r,actual);val sub=session.startSubsystem(name)
      val gate=SftpNamespaceStartupGate(sub.inputStream,r.request,{source,facts->ingress(r,source,facts)},{signalOwnedLoss(r)})
      synchronized(lock){if(r.gate!=null||r.subsystem!=null||r.invalid||r.closed)throw IOException("Namespace duplicate channel");r.subsystem=sub;r.gate=gate}
      val output=sub.outputStream // corrected B1 wrapper already owns original output monitor
      return object:Session.Subsystem by sub{override fun getInputStream():InputStream=gate;override fun getOutputStream()=output}
     }
    }
   }
  }
  try{
   val engine=resources.engine{OwnedSftpEngine(factory,resources)};synchronized(lock){if(r.engine!=null)throw IOException("Namespace duplicate engine");r.engine=engine}
   engine.timeoutMs=timeout;engine.init()
   val request=engine.newExtendedRequest(SftpNamespaceWire.NAME).putRawBytes(r.request);if(request.requestID!=1L)throw IOException("Namespace first request raced")
   val response=engine.request(request).retrieve(timeout.toLong(),TimeUnit.MILLISECONDS)
   if(response.type!=PacketType.EXTENDED_REPLY||response.requestID!=1L||r.witness==null)throw IOException("Namespace missing actual witness")
   check(s);persistOwned(s,r,NamespaceJournalPhase.WITNESS_FINAL)
    synchronized(lock){if(poisoned||r.invalid||r.closed||reports.size>=MAX_REPORTS||r.socket?.outputRevoked()!=false)throw IOException("Namespace final held");Report(r).also{reports[it]=it};r.phase="FINAL"}
    routes.completeUse(r.use,SshUseDisposition.HELD_AUTHENTICATED).value()
    persistOwned(s,r,NamespaceJournalPhase.STREAM_RELEASED)
    synchronized(lock){if(r.invalid||r.closed||poisoned||r.socket?.outputRevoked()!=false)throw IOException("Namespace release lost");r.phase="STREAM_RELEASED";r.admitted=true;checkNotNull(r.gate).releaseToLegacy()}
   return resources.client(engine){SFTPClient(engine)}
  }catch(primary:Throwable){try{lostOwned(r)}catch(_:Throwable){};throw primary}
 }
 private fun lost(r:Required)=synchronized(r.closeLock){
  if(synchronized(lock){if(members[r]!==r||r.closed||r.invalid)true else{r.invalid=true;r.phase=if(r.admitted)"STREAM_LOST" else "UNKNOWN";false}})return@synchronized
  if(!r.admitted)routes.completeUse(r.use,SshUseDisposition.UNKNOWN)
  try{persist(scope(r.scopeToken),r,NamespaceJournalPhase.UNKNOWN)}catch(_:Exception){} // poisoned/held; never reset
 }
 /** Atomic output revoke and actual raw close happen BEFORE journal/registry waits.
  * Returns local socket confirmation only; UNKNOWN startup still holds references/outcome. */
 private fun close(r:Required,actual:SftpConnection):Boolean{
  member(r);synchronized(lock){check(r.dual==null)};if(r.actual!==actual)throw IOException("Namespace close identity")
  val socket=checkNotNull(r.socket);socket.revokeOutput()
  // Raw close is outside journal/operation locks too; never wait behind blocked startup.
  try{if(socket.rawCloseState()==OwnedSshSocket.RawClose.UNATTEMPTED)socket.close();if(!socket.rawCloseConfirmed())throw IOException("Namespace raw retirement held")}catch(_:Exception){synchronized(lock){r.closed=true;r.closeFailed=true;r.invalid=true;r.phase="UNKNOWN"};routes.completeUse(r.use,SshUseDisposition.UNKNOWN);try{persist(scope(r.scopeToken),r,NamespaceJournalPhase.UNKNOWN)}catch(_:Exception){};throw IOException("Namespace close unconfirmed; no retry")}
  synchronized(r.closeLock){
   if(r.closed){if(r.closeFailed)throw IOException("Namespace close remains unconfirmed");return socket.rawCloseConfirmed()}
   synchronized(lock){r.closed=true;r.invalid=true}
   if(!socket.rawCloseConfirmed()){synchronized(lock){r.closeFailed=true};throw IOException("Namespace raw close unknown")}
   val noSend=synchronized(lock){r.phase=="RESERVED"&&r.witness==null}
   val known=synchronized(lock){r.witness!=null&&r.admitted}
   try{
    persist(scope(r.scopeToken),r,if(known||noSend)NamespaceJournalPhase.LOCAL_RETIRED else NamespaceJournalPhase.UNKNOWN)
    routes.completeUse(r.use,if(noSend)SshUseDisposition.LOCAL_NO_SEND else if(known)SshUseDisposition.LOCAL_RETIRED else SshUseDisposition.UNKNOWN,r.retirement).value()
    synchronized(lock){r.phase=if(noSend)"LOCAL_NO_SEND" else if(known)"LOCAL_IO_RETIRED_OUTCOME_HELD" else "UNKNOWN"}
   }catch(_:Exception){synchronized(lock){r.closeFailed=true;r.phase="UNKNOWN"};throw IOException("Namespace close outcome held")}
   return true
  }
 }
 /** Pure reference retirement after actual call settlement, SSHJ cleanup and successful
  * caller release. A failed callback must not erase the only preflight custody member. */
 private fun localReleased(r:Required,actual:SftpConnection)=synchronized(lock){
  check(r.dual==null&&members[r]===r&&r.actual===actual&&r.closed&&!r.closeFailed)
  r.localSettled=true
  if(r.phase=="LOCAL_NO_SEND")members.remove(r)
  Unit
 }
 internal suspend fun retireOwnedNoSend(r:Required):Outcome<Unit> = withContext(Dispatchers.IO){result{
  member(r);val d=synchronized(lock){checkNotNull(r.dual)}
  synchronized(lock){check(d.publication==Publication.PUBLISHED&&d.state?.disposition()?.retired==true&&r.phase=="LOCAL_NO_SEND"&&!d.finalizing&&!d.finalFailed);d.finalizing=true}
  try{
   persistOwned(scope(r.scopeToken),r,NamespaceJournalPhase.CONSUMED)
   persistOwned(scope(r.scopeToken),r,NamespaceJournalPhase.RETIRED)
   synchronized(lock){check(retiredOwned.size<MAX_JOURNAL_KEYS);retiredOwned[r]=d;check(members.remove(r)===r)}
  }catch(primary:Throwable){synchronized(lock){d.finalFailed=true};throw primary}
 }}
 fun custody():List<NamespaceCustodyFacts> = synchronized(lock){scopes.values.map{NamespaceCustodyFacts(it.id,it.phase,false,it.reference!=null)}+members.values.map{NamespaceCustodyFacts(it.id,it.phase,it.witness!=null,true)}+pendingUses.values.map{NamespaceCustodyFacts(it.id,"PENDING_USE_${if(it.held)"HELD_" else ""}${it.stage.name}",false,true)}}
 suspend fun invalidateNoNewUses(token:SftpWitnessScope):Outcome<Unit>{
  val s=try{scope(token)}catch(_:Exception){return Outcome.Failed(Failure(FailureCode.DENIED,"Namespace foreign scope"))}
  synchronized(lock){s.phase="NO_NEW_USES"}
  return withContext(kotlinx.coroutines.NonCancellable+Dispatchers.IO){result{persist(s,null,NamespaceJournalPhase.NO_NEW_USES)}}
 }
 /** Exact actual client/Required association, never a last-report/root-probe guess. */
 internal fun reportForClient(required:Required,actual:SftpConnection):SftpNamespaceReport {
  val report=synchronized(lock){
   check(members[required]===required&&required.actual===actual)
   reports.entries.singleOrNull{it.value.member===required}?.key?:throw IOException("Actual client has no namespace report")
  }
  resolve(report).value() // full current issuer/helper/native witness checks, no identity upgrade
  return report
 }
 fun reports(token:SftpWitnessScope):Outcome<List<SftpNamespaceReport>> = result{val s=scope(token);synchronized(lock){reports.entries.filter{it.value.member.scopeToken===s}.map{it.key}}}
 fun resolve(report:SftpNamespaceReport):Outcome<NamespaceObservation> = result{
  val r=synchronized(lock){reports[report]?.member?:throw IOException("Namespace foreign report")};check(scope(r.scopeToken))
  synchronized(lock){if(r.closed||r.invalid||r.socket?.outputRevoked()!=false||r.phase!="STREAM_RELEASED")throw IOException("Namespace report not current");checkNotNull(r.witness)}
 }
 fun historical(report:SftpNamespaceReport):Outcome<NamespaceObservation> = result{synchronized(lock){val r=reports[report]?.member?:throw IOException("Namespace foreign report");checkNotNull(r.witness)}}
 private fun consumeOwned(report:SftpNamespaceReport,entry:Report){
  synchronized(lock){check(reports[report]===entry&&!entry.consumeFailed);if(entry.consumed)return;check(!entry.consuming);entry.consuming=true}
  try{persistOwned(scope(entry.member.scopeToken),entry.member,NamespaceJournalPhase.CONSUMED);synchronized(lock){check(reports[report]===entry);entry.consumed=true}}
  catch(primary:Throwable){synchronized(lock){entry.consumeFailed=true};throw primary}
 }
 private fun retireOwnedReport(report:SftpNamespaceReport,entry:Report){
  val r=entry.member;val d=synchronized(lock){checkNotNull(r.dual)}
  synchronized(lock){check(reports[report]===entry&&entry.consumed&&!entry.consumeFailed&&!entry.retiring&&!entry.retireFailed&&r.closed&&r.localSettled&&!r.closeFailed&&r.phase=="LOCAL_IO_RETIRED_OUTCOME_HELD"&&d.publication==Publication.PUBLISHED&&d.state?.disposition()?.retired==true);entry.retiring=true}
  try{persistOwned(scope(r.scopeToken),r,NamespaceJournalPhase.RETIRED);synchronized(lock){check(retiredOwned.size<MAX_JOURNAL_KEYS);retiredOwned[r]=d;check(reports.remove(report)===entry);check(members.remove(r)===r)}}
  catch(primary:Throwable){synchronized(lock){entry.retireFailed=true};throw primary}
 }
 suspend fun consume(report:SftpNamespaceReport):Outcome<Unit> = withContext(Dispatchers.IO){result{
  val entry=synchronized(lock){reports[report]?:throw IOException("Namespace foreign report")};if(entry.member.dual!=null){consumeOwned(report,entry);return@result Unit};synchronized(entry.member.closeLock){persist(scope(entry.member.scopeToken),entry.member,NamespaceJournalPhase.CONSUMED)
  synchronized(lock){if(reports[report]!==entry)throw IOException("Namespace changed report");entry.consumed=true}
  }
 }}
 suspend fun retire(report:SftpNamespaceReport):Outcome<Unit> = withContext(Dispatchers.IO){result{
  val entry=synchronized(lock){reports[report]?:throw IOException("Namespace foreign report")};val r=entry.member
  if(r.dual!=null){retireOwnedReport(report,entry);return@result Unit}
  synchronized(r.closeLock){
  synchronized(lock){if(!entry.consumed||!r.closed||!r.localSettled||r.closeFailed||r.phase!="LOCAL_IO_RETIRED_OUTCOME_HELD"||r.dual?.let{it.publication!=Publication.PUBLISHED||it.state?.disposition()?.retired!=true}==true)throw IOException("Namespace pending/unknown report held")}
  persist(scope(r.scopeToken),r,NamespaceJournalPhase.RETIRED)
  synchronized(lock){reports.remove(report);members.remove(r)};Unit}
 }}
 suspend fun releaseScope(token:SftpWitnessScope):Outcome<HelperReleaseDisposition> = withContext(Dispatchers.IO){result{
  val s=scope(token);synchronized(lock){if(s.pending!=0||pendingUses.values.any{it.scope===s}||members.values.any{it.scopeToken===s}||factories.values.any{it.scope===s})throw IOException("Namespace clients/outcomes hold scope");s.phase="RELEASING"}
  persist(s,null,NamespaceJournalPhase.SCOPE_RELEASED)
  val disposition=helpers.releaseHelper(checkNotNull(s.reference)).value()
  if(disposition==HelperReleaseDisposition.RELEASED_REFERENCE)synchronized(lock){scopes.remove(s)}
  disposition
 }}
}
