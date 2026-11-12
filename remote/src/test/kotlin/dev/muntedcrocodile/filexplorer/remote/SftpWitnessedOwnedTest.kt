// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.sftp.SFTPException
import org.junit.Assert.*
import org.junit.Test
import org.slf4j.helpers.NOPLogger
import java.io.*
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Base64
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** SCRIPTED public SSHJ interface boundaries, not SSH/authentication/kernel-namespace proof.
 * Actual registry, SFTPEngine/PacketReader and unconnected native Socket close paths run.
 * No reflected private SSHJ state, replacement crypto, network listener or remote fixture.
 */
class SftpWitnessedOwnedTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 private fun fails(block:()->Unit){try{block();fail("Expected refusal")}catch(_:Exception){}}
 private fun packet(body:ByteArray)=ByteBuffer.allocate(4+body.size).putInt(body.size).put(body).array()
 private fun frame(request:ByteArray,root:Byte=4):ByteArray=byteArrayOf(201.toByte(),0,0,0,1)+ByteBuffer.allocate(208).putInt(1).putInt(0).putLong(255).putInt(1).putInt(0).put(request,4,64).put(ByteArray(32){3}).put(request,68,24).put(ByteArray(56){root}).putLong(1).array()
 private fun profile():SftpProfile {
  val wire=ByteArrayOutputStream();DataOutputStream(wire).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}
  val key=SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(wire.toByteArray()))
  return SftpProfile(RemoteEndpoint(EndpointId("namespace-script-only"),RemoteProtocol.SFTP,"example.invalid",22),"fixture",listOf(key),SftpCredentials{error("No credential/network acquisition in scripted tests")},1000)
 }
 private class Journal:SshAdmissionJournal {
  val records=mutableListOf<NamespaceJournalRecord>();var fail:NamespaceJournalPhase?=null;var onPersist:((NamespaceJournalRecord)->Unit)?=null
  override fun persist(record:NamespaceJournalRecord):Outcome<Unit>{
   if(record.phase==fail)return Outcome.Failed(Failure(FailureCode.IO,"Scripted journal failure"))
   synchronized(records){check(records.size<2048);records+=record};onPersist?.invoke(record);return Outcome.Success(Unit)
  }
 }
 private inner class Fixture(val socketFactory:()->OwnedSshSocket={OwnedSshSocket()}) {
  val profile=profile();val route=object:SshRoutePermit{};val helper=object:HelperAdmission{};var live=true;var references=0;var refuseBind=false;var afterBind:(()->Unit)?=null;var onResolve:(()->Unit)?=null;var onComplete:((SshUseDisposition)->Unit)?=null
  val request=SftpNamespaceWire.request(ByteArray(32){1},ByteArray(16){2},1)
  val observation=SftpNamespaceWire.decode(frame(request),request)
  val journal=Journal();val useStates=IdentityHashMap<SshUsePermit,String>();val caps=IdentityHashMap<SshUsePermit,SshLocalRetirement>()
  val routes=object:SshRouteAuthority {
   override fun resolveRoute(permit:SshRoutePermit):Outcome<SshRouteFacts> = if(permit===route&&live){onResolve?.invoke();Outcome.Success(SshRouteFacts(profile.endpoint,SshRouteAdmissionPhase.ACTIVE))}else Outcome.Failed(Failure(FailureCode.CHANGED,"Scripted revoked member"))
   override fun verifyProfile(permit:SshRoutePermit,profile:SftpProfile):Outcome<Unit> = if(permit===route&&profile===this@Fixture.profile&&live)Outcome.Success(Unit)else Outcome.Failed(Failure(FailureCode.DENIED,"Scripted foreign profile"))
   override fun reserveNewUse(route:SshRoutePermit):Outcome<SshUsePermit>{resolveRoute(route).ok();return Outcome.Success(object:SshUsePermit{}.also{useStates[it]="RESERVED"})}
   override fun bindRetirement(use:SshUsePermit,capability:SshLocalRetirement):Outcome<Unit>{check(useStates[use]=="RESERVED"&&caps[use]==null&&capability.canBindBeforeConnect());if(refuseBind)return Outcome.Failed(Failure(FailureCode.CHANGED,"Scripted binding refusal"));caps[use]=capability;afterBind?.invoke();return Outcome.Success(Unit)}
   override fun checkStartup(use:SshUsePermit):Outcome<Unit>{check(live&&useStates[use] in setOf("RESERVED","STARTING"));useStates[use]="STARTING";return Outcome.Success(Unit)}
   override fun completeUse(use:SshUsePermit,disposition:SshUseDisposition,retirement:SshLocalRetirement?):Outcome<Unit>{
    check(useStates.containsKey(use));if(disposition==SshUseDisposition.LOCAL_RETIRED)check(caps[use]===retirement&&retirement!!.confirmed()&&useStates[use]!="UNKNOWN")
    useStates[use]=disposition.name;onComplete?.invoke(disposition);return Outcome.Success(Unit)
   }
  }
  private val helperRefs=IdentityHashMap<HelperReference,Boolean>()
  val helpers=object:HelperAdmissionAuthority {
   override fun resolveHelper(member:HelperAdmission,route:SshRoutePermit):Outcome<HelperNamespaceObservation> = if(member===helper&&route===this@Fixture.route&&live)Outcome.Success(HelperNamespaceObservation(profile.endpoint,observation,ByteArray(32){1}))else Outcome.Failed(Failure(FailureCode.DENIED,"Scripted foreign helper"))
   override fun retainHelper(member:HelperAdmission):Outcome<HelperReference>{check(member===helper&&live);references++;return Outcome.Success(object:HelperReference{}.also{helperRefs[it]=true})}
   override fun releaseHelper(reference:HelperReference):Outcome<HelperReleaseDisposition>{check(helperRefs.remove(reference)==true);references--;return Outcome.Success(HelperReleaseDisposition.RELEASED_REFERENCE)}
  }
  val owner=SftpNamespaceOwner(routes,helpers,journal,socketFactory)
  suspend fun scope()=owner.issueScope(route,helper,profile).ok()
  fun actual(scope:SftpWitnessScope,released:(SftpConnection)->Unit={}):Pair<SftpConnection,SftpNamespaceOwner.Required>{
   val r=owner.reserveConnection(scope,profile);return SftpConnection.witnessed(profile,released,r) to r
  }
 }
 private inner class Script(val mutate:(ByteArray)->ByteArray={it}):AutoCloseable {
  private val input=PipedInputStream(8192);private val producer=PipedOutputStream(input)
  val types=mutableListOf<Int>();private val accumulated=ByteArrayOutputStream();private var open=true
  private val logger=object:LoggerFactory{override fun getLogger(name:String)=NOPLogger.NOP_LOGGER;override fun getLogger(clazz:Class<*>)=NOPLogger.NOP_LOGGER}
  private val output=object:OutputStream(){
   override fun write(b:Int)=write(byteArrayOf(b.toByte()),0,1)
   @Synchronized override fun write(b:ByteArray,o:Int,n:Int){
    check(accumulated.size()+n<=8192);accumulated.write(b,o,n)
    while(accumulated.size()>=4){val all=accumulated.toByteArray();val size=ByteBuffer.wrap(all,0,4).int;check(size in 1..4096);if(all.size<4+size)return
     val body=all.copyOfRange(4,4+size);accumulated.reset();accumulated.write(all,4+size,all.size-4-size)
     val type=body[0].toInt() and 255;types+=type
     val response=when(type){
      1->byteArrayOf(2,0,0,0,3)
      200->{check(ByteBuffer.wrap(body,1,4).int==1&&body.copyOfRange(9,41).toString(Charsets.US_ASCII)==SftpNamespaceWire.NAME);mutate(frame(body.copyOfRange(41,body.size)))}
      else->byteArrayOf(101)+body.copyOfRange(1,5)+ByteBuffer.allocate(12).putInt(2).putInt(0).putInt(0).array()
     }
     producer.write(packet(response));producer.flush()
    }
   }
  }
  @Suppress("UNCHECKED_CAST") private fun <T> proxy(type:Class<T>):T=Proxy.newProxyInstance(type.classLoader,arrayOf(type)){proxy,method,args->when(method.name){
   "startSubsystem"->{check(args!![0]=="sftp");sub}
   "getInputStream"->input;"getOutputStream"->output;"getErrorStream"->ByteArrayInputStream(ByteArray(0));"getLoggerFactory"->logger
   "getRemoteCharset"->Charsets.UTF_8;"getRemoteSocketAddress"->InetSocketAddress("127.0.0.1",1);"isOpen"->open
   "close"->{close();null};"toString"->"ScriptedPublicSession";"hashCode"->System.identityHashCode(proxy);"equals"->proxy===args!![0]
   else->when(method.returnType){java.lang.Boolean.TYPE->false;java.lang.Integer.TYPE->0;java.lang.Long.TYPE->0L;else->null}
  }} as T
  private val sub:Session.Subsystem=proxy(Session.Subsystem::class.java)
  private val session:Session=proxy(Session::class.java)
  val ssh=object:SSHClient(DefaultSecurityProviderConfig()){
   override fun startSession():Session=session
   override fun getRemoteSocketAddress()=InetSocketAddress("127.0.0.1",1)
  }
  override fun close(){if(open){open=false;producer.close();input.close()}}
 }

 private class Opened(val actual:SftpConnection,val required:SftpNamespaceOwner.Required,val opening:SftpClientOpening,
  val custody:SftpOwnedCustody,val state:SftpOwnedState)
 private fun Fixture.open(scope:SftpWitnessScope,script:Script?=null,released:(SftpConnection)->Unit={}):Opened {
  val r=owner.reserveConnection(scope,profile);val opening=SftpClientOpenings(1).reserve();val custody=SftpOwnedCustody()
  var capturedState:SftpOwnedState?=null
  val hook=object:SftpOpeningHook {
   override fun captured(actual:SftpConnection,state:SftpOwnedState,socket:OwnedSshSocket){capturedState=state;check(r.actual===actual&&r.dual?.state===state&&opening.snapshot().clientCaptured)}
   override fun ownedSsh(config:DefaultSecurityProviderConfig):SSHClient=script?.ssh?:super.ownedSsh(config)
  }
  val c=SftpConnection.witnessedOwned(profile,released,r,custody,opening,{},hook)
  return Opened(c,r,opening,custody,checkNotNull(capturedState))
 }
 private suspend fun until(predicate:()->Boolean)=withTimeout(3000){while(!predicate())delay(5)}
 @Test fun readOnlyObserverDoesNotCloseAndNoSendPublicationGatesJointRetirement()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val o=f.open(scope)
  delay(20);assertFalse(o.actual.isClosed);assertFalse(o.state.socket.outputRevoked())
  fails{o.required.close(o.actual)};fails{o.required.localReleased(o.actual)};fails{o.required.constructionRetired()}
  assertFalse(o.state.socket.outputRevoked()) // historical callbacks cannot bypass dual protocol
  assertEquals(SftpNamespaceOwner.Publication.PENDING,o.required.dual!!.publication)
  val observed=async{o.state.observeLocalRetirement()};yield();assertFalse(observed.isCompleted);observed.cancelAndJoin()
  assertFalse(o.actual.isClosed)
  assertEquals(SftpClientOpening.Phase.RETIRED,withTimeout(3000){o.opening.awaitRetirement()}.phase)
  assertTrue(o.required.dual!!.observer!!.isCompleted)
  assertTrue(o.state.disposition().retired);assertEquals(0,o.custody.reservedCount())
  assertEquals(SftpNamespaceOwner.Publication.PUBLISHED,o.required.dual!!.publication)
  assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
  f.owner.retireOwnedNoSend(o.required).ok();f.owner.releaseScope(scope).ok()
 }
 @Test fun actualWitnessFinalWaitsForLocalCallbackAndActualRetiredThenConsumeRetire()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val entered=CountDownLatch(1);val proceed=CountDownLatch(1)
  Script().use{script->
   val o=f.open(scope,script){entered.countDown();check(proceed.await(4,TimeUnit.SECONDS))}
   try{
    o.actual.io{o.required.startOwned(script.ssh,o.actual,1000,checkNotNull(o.state.resources))}
    val report=f.owner.reports(scope).ok().single();f.owner.consume(report).ok()
    o.actual.close();withContext(Dispatchers.IO){check(entered.await(2,TimeUnit.SECONDS))}
    assertFalse(o.state.disposition().retired);assertTrue(f.owner.retire(report) is Outcome.Failed)
    assertFalse(f.journal.records.any{it.phase==NamespaceJournalPhase.LOCAL_RETIRED})
    assertEquals(1,o.custody.reservedCount());proceed.countDown()
    assertEquals(SftpClientOpening.Phase.RETIRED,withTimeout(3000){o.opening.awaitRetirement()}.phase)
    assertEquals(0,o.custody.reservedCount());assertTrue(o.state.disposition().retired)
    f.owner.historical(report).ok();assertTrue(f.owner.resolve(report) is Outcome.Failed)
    f.owner.retire(report).ok();f.owner.releaseScope(scope).ok()
   }finally{proceed.countDown();withTimeout(3000){o.actual.awaitLocalRetirement()}}
  }
 }
 @Test fun lossAfterPublicationEffectStaysHeldWithoutRetryButLocalRetirementRemainsKnown()=runBlocking<Unit>{
  for(journalFault in listOf(true,false)){
   val f=Fixture();val scope=f.scope();val o=f.open(scope);var attempts=0
   if(journalFault)f.journal.onPersist={if(it.phase==NamespaceJournalPhase.LOCAL_RETIRED){attempts++;throw IOException("After store effect")}}
   else f.onComplete={if(it==SshUseDisposition.LOCAL_NO_SEND){attempts++;throw IOException("After issuer effect")}}
   repeat(2){assertEquals(SftpClientOpening.Phase.HELD,withTimeout(3000){o.opening.awaitRetirement()}.phase)}
   assertTrue(o.state.disposition().retired);assertEquals(1,attempts);assertEquals(1,o.custody.reservedCount())
   assertEquals(SftpNamespaceOwner.Publication.HELD,o.required.dual!!.publication)
   assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
  }
 }
 @Test fun routeCallbackFailureCapturesSocketBeforeEffectAndConsumerFailureCapturesAllParentsFirst()=runBlocking<Unit>{
  for(routeFault in listOf(true,false)){
   val f=Fixture();val scope=f.scope();val r=f.owner.reserveConnection(scope,f.profile)
   val opening=SftpClientOpenings(1).reserve();val custody=SftpOwnedCustody();val original=CancellationException("Actual original")
   if(routeFault)f.afterBind={assertTrue(opening.snapshot().socketCaptured);assertNotNull(r.socket);throw original}
   try{SftpConnection.witnessedOwned(f.profile,{},r,custody,opening,{c->
    assertSame(c,r.actual);assertSame(c,custody.connections().single());assertTrue(opening.snapshot().clientCaptured);throw original
   });fail("Original cancellation")}catch(caught:CancellationException){assertSame(original,caught)}
   assertSame(original,opening.primaryFailure());assertSame(original,r.dual!!.primary)
   assertEquals(SftpClientOpening.Phase.HELD,withTimeout(3000){opening.awaitRetirement()}.phase)
   assertEquals(1,custody.reservedCount());assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
  }
 }
 @Test fun pendingChildBeforeIssuerAndNonceWorkPreventsScopeRelease()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val entered=CountDownLatch(1);val proceed=CountDownLatch(1)
  f.onResolve={entered.countDown();check(proceed.await(4,TimeUnit.SECONDS))}
  val producer=async(Dispatchers.IO){f.owner.reserveConnection(scope,f.profile)}
  try{
   withContext(Dispatchers.IO){check(entered.await(2,TimeUnit.SECONDS))}
   assertTrue(f.owner.releaseScope(scope) is Outcome.Failed);assertEquals(1,f.references)
   proceed.countDown();val r=producer.await();f.onResolve=null
   // Untouched Required + actual typed full custody: no socket allocator was invoked.
   val held=SftpOwnedCustody(1,{error("No allocation")},{_,_->});held.reserve()
   val opening=SftpClientOpenings(1).reserve()
   fails{SftpConnection.witnessedOwned(f.profile,{},r,held,opening,{})}
   assertEquals(SftpClientOpening.Phase.RETIRED,opening.awaitRetirement().phase)
   f.owner.releaseScope(scope).ok()
  }finally{proceed.countDown();producer.cancelAndJoin()}
 }
 @Test fun wrongPrivateIdentityHistoricalModeAndForeignChannelCannotAuthorizeDualReceipt()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val a=f.open(scope);val b=f.open(scope)
  try{
   val wrongReservation=a.custody.reserve()
   try{fails{a.actual.requireWitnessedOwned(b.required,a.state,a.opening,wrongReservation)}}finally{wrongReservation.retire()}
   val refused=SftpClientOpenings(1).reserve();val extra=SftpOwnedCustody()
   fails{SftpConnection.witnessedOwned(profile(),{},a.required,extra,refused,{})}
   assertNull(a.required.dual!!.primary);assertFalse(a.state.socket.outputRevoked());assertEquals(0,extra.reservedCount())
   fails{a.actual.requireWitnessedOwned(a.required,SftpOwnedState(a.state.socket),a.opening,a.required.dual!!.custody)}
   fails{a.actual.requireCanonicalOwnedWitness()} // custom test hooks never canonical App eligible
   val legacy=SftpConnection(f.profile,{})
   try{fails{legacy.requireCanonicalOwnedWitness()}}finally{legacy.close()}
   Script().use{foreign->fails{a.required.startOwned(foreign.ssh,a.actual,1000,checkNotNull(a.state.resources))}}
  }finally{withTimeout(3000){a.opening.awaitRetirement();b.opening.awaitRetirement()}}
 }
 @Test fun startupUnknownNeverUpgradesFromActualRawAndLocalRetiredOrClosesForeignContext()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope()
  Script{frame->frame.copyOf().also{it[61]=(it[61].toInt() xor 1).toByte()}}.use{script->
   val o=f.open(scope,script)
   try{o.actual.io{o.required.startOwned(script.ssh,o.actual,1000,checkNotNull(o.state.resources))};fail("Wrong nonce")}catch(_:SftpIoException){}
   assertEquals(SftpClientOpening.Phase.HELD,withTimeout(3000){o.opening.awaitRetirement()}.phase)
   assertTrue(o.state.disposition().retired);assertEquals(1,o.custody.reservedCount())
   assertEquals(SftpNamespaceOwner.Publication.HELD,o.required.dual!!.publication)
   assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
  }
 }
 @Test fun publicationObserverRemainsIndependentWhenWaiterCancelsAndJournalIsPaused()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val o=f.open(scope)
  val entered=CountDownLatch(1);val proceed=CountDownLatch(1)
  f.journal.onPersist={record->
   assertFalse(Thread.holdsLock(o.required.closeLock))
   if(record.phase==NamespaceJournalPhase.LOCAL_RETIRED){
    assertTrue(o.state.disposition().retired)
    java.util.concurrent.CompletableFuture.supplyAsync{f.owner.custody()}.get(1,TimeUnit.SECONDS)
    entered.countDown();check(proceed.await(4,TimeUnit.SECONDS))
   }
  }
  val waiter=async{o.opening.awaitRetirement()}
  try{
   withContext(Dispatchers.IO){check(entered.await(2,TimeUnit.SECONDS))}
   waiter.cancelAndJoin();assertTrue(o.state.disposition().retired)
   assertEquals(1,o.custody.reservedCount());assertEquals(SftpNamespaceOwner.Publication.PUBLISHING,o.required.dual!!.publication)
   assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
   proceed.countDown();assertEquals(SftpClientOpening.Phase.RETIRED,withTimeout(3000){o.opening.awaitRetirement()}.phase)
   assertTrue(o.required.dual!!.observer!!.isCompleted)
   f.owner.retireOwnedNoSend(o.required).ok();f.owner.releaseScope(scope).ok()
  }finally{proceed.countDown();waiter.cancelAndJoin();withTimeout(3000){o.actual.awaitLocalRetirement()}}
 }
 @Test fun newStartupConsumeAndRetireCallbacksNeverHoldRequestMonitorAndKnownFinalSurvivesStoreFailure()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope()
  Script().use{script->
   val o=f.open(scope,script)
   f.journal.onPersist={assertFalse(Thread.holdsLock(o.required.closeLock));java.util.concurrent.CompletableFuture.supplyAsync{f.owner.custody()}.get(1,TimeUnit.SECONDS)}
   f.onComplete={assertFalse(Thread.holdsLock(o.required.closeLock))}
   o.actual.io{o.required.startOwned(script.ssh,o.actual,1000,checkNotNull(o.state.resources))}
   val report=f.owner.reports(scope).ok().single()
   f.owner.consume(report).ok()
   assertEquals(SftpClientOpening.Phase.RETIRED,withTimeout(3000){o.opening.awaitRetirement()}.phase)
   f.journal.fail=NamespaceJournalPhase.RETIRED
   assertTrue(f.owner.retire(report) is Outcome.Failed)
   f.owner.historical(report).ok();assertEquals(SftpNamespaceOwner.Publication.PUBLISHED,o.required.dual!!.publication)
   assertTrue(o.state.disposition().retired);assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
  }
 }
 @Test fun rawCloseBeforeAndAfterEffectCannotPublishOrRetireJointOpening()=runBlocking<Unit>{
  for(after in listOf(false,true)){
   val socket=object:OwnedSshSocket(){var attempts=0;override fun closeNativeSocket(){attempts++;if(after)super.closeNativeSocket();throw IOException("Actual raw fault")};fun teardown()=super.closeNativeSocket()}
   try{
    val f=Fixture{socket};val scope=f.scope();val o=f.open(scope)
    repeat(2){assertEquals(SftpClientOpening.Phase.HELD,withTimeout(3000){o.opening.awaitRetirement()}.phase)}
    assertEquals(1,socket.attempts);assertFalse(o.state.disposition().retired)
    assertEquals(1,o.custody.reservedCount());until{o.required.dual!!.publication==SftpNamespaceOwner.Publication.HELD}
    assertFalse(f.journal.records.any{it.phase==NamespaceJournalPhase.LOCAL_RETIRED})
   }finally{socket.teardown()}
  }
 }
 @Test fun sharedOldAndNewCapacityAndDefaultCanonicalModeHaveNoResetOrHistoricalEligibility()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val old=List(63){f.owner.reserveConnection(scope,f.profile)}
  val r=f.owner.reserveConnection(scope,f.profile);val opening=SftpClientOpenings(1).reserve();val custody=SftpOwnedCustody()
  val actual=SftpConnection.witnessedOwned(f.profile,{},r,custody,opening,{})
  try{
   actual.requireCanonicalOwnedWitness()
   fails{f.owner.reserveConnection(scope,f.profile)}
   assertTrue(withTimeout(3000){actual.awaitLocalRetirement()}.retired)
   until{r.dual!!.publication==SftpNamespaceOwner.Publication.PUBLISHED}
   f.owner.retireOwnedNoSend(r).ok() // delivered knowledge must survive alias/report retirement
   assertEquals(SftpClientOpening.Phase.RETIRED,withTimeout(3000){opening.awaitRetirement()}.phase)
   fails{actual.requireCanonicalOwnedWitness()} // historical local outcome is never current admission
   val next=f.owner.reserveConnection(scope,f.profile)
   assertNotEquals(r.id,next.id)
   next.noAllocationOwned();old.forEach{it.noAllocationOwned()};f.owner.releaseScope(scope).ok()
  }finally{withTimeout(3000){actual.awaitLocalRetirement()}}
 }

 @Test fun opaqueSocketConstructorFailureNeverTurnsIntoNoSendFromMissingObject()=runBlocking<Unit>{
  val original=CancellationException("Opaque socket producer")
  val f=Fixture{throw original};val scope=f.scope();val r=f.owner.reserveConnection(scope,f.profile)
  val custody=SftpOwnedCustody();val opening=SftpClientOpenings(1).reserve()
  try{SftpConnection.witnessedOwned(f.profile,{},r,custody,opening,{});fail("Original")}
  catch(caught:CancellationException){assertSame(original,caught)}
  assertNull(r.socket);assertTrue(r.socketAllocated)
  assertSame(original,r.dual!!.primary);assertSame(original,opening.primaryFailure())
  assertEquals(SftpClientOpening.Phase.HELD,opening.awaitRetirement().phase)
  assertEquals(SftpNamespaceOwner.Publication.HELD,r.dual!!.publication)
  assertEquals(1,custody.reservedCount());assertFalse(f.useStates.values.contains("LOCAL_NO_SEND"))
  assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
 }

}
