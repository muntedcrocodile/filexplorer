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
class SftpWitnessFactoryTest {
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

 @Test fun onlyActualIssuedFactoryAndOneBackendCanBindAndReserve()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val factory=f.owner.issueFactory(scope).ok()
  val backend=SftpStorageBackend(listOf(f.profile));val foreign=SftpStorageBackend(listOf(f.profile))
  factory.bindBackend(backend);factory.bindBackend(backend)
  assertTrue(factory.anchorReport(backend,SftpCanonicalAnchor.issue()) is Outcome.Failed)
  assertTrue(factory.anchorReport(foreign,SftpCanonicalAnchor.issue()) is Outcome.Failed)
  fails{factory.bindBackend(foreign)}
  fails{SftpWitnessFactory.issued(f.owner,scope,f.profile).bindBackend(backend)}
  assertSame(factory,f.owner.issueFactory(scope).ok())
  assertTrue(Fixture().owner.issueFactory(scope) is Outcome.Failed)
  fails{factory.reserveOpening(foreign)}
  val untouched=factory.reserveOpening(backend)
  assertEquals(1,factory.inspectOpenings(backend).size)
  factory.retireOpening(backend,untouched).ok()
  f.owner.retireFactory(factory).ok();f.owner.releaseScope(scope).ok()
  fails{factory.reserveOpening(backend)}
 }
 @Test fun exactFactoryOpeningAndActualClientAreCapturedBeforeBackendCallback()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val factory=f.owner.issueFactory(scope).ok();val backend=SftpStorageBackend(listOf(f.profile))
  factory.bindBackend(backend);val held=SftpOwnedCustody();val opening=factory.reserveOpening(backend)
  var captured:SftpConnection?=null
  val c=factory.open(f.profile,{},held,opening){actual->
   captured=actual;factory.verifyClient(backend,actual).ok()
   assertTrue(opening.snapshot().clientCaptured)
   java.util.concurrent.CompletableFuture.supplyAsync{factory.inspectOpenings(backend)}.get(1,TimeUnit.SECONDS)
  }
  assertSame(c,captured);factory.verifyClient(backend,c).ok()
  assertTrue(factory.resolveClientReport(backend,c) is Outcome.Failed) // constructor is not witness startup
  assertTrue(factory.verifyClient(SftpStorageBackend(listOf(f.profile)),c) is Outcome.Failed)
  val alien=SftpConnection(f.profile,{})
  try{assertTrue(factory.verifyClient(backend,alien) is Outcome.Failed)}finally{alien.close()}
  factory.retireClient(backend,c).ok();assertTrue(factory.inspectOpenings(backend).isEmpty())
  assertTrue(factory.verifyClient(backend,c) is Outcome.Failed)
  // Actual Required/report cleanup is separate, never inferred from factory-local retirement.
  assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
 }
 @Test fun lookalikeOpeningAndCopiedProfileCannotStartIssuerOrBecomeAttributed()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val factory=f.owner.issueFactory(scope).ok();val backend=SftpStorageBackend(listOf(f.profile))
  factory.bindBackend(backend);val held=SftpOwnedCustody()
  fails{factory.open(f.profile,{},held,SftpClientOpenings(1).reserve(),{})}
  assertTrue(factory.inspectOpenings(backend).isEmpty())
  val opening=factory.reserveOpening(backend)
  fails{factory.open(profile(),{},held,opening,{})}
  assertEquals(0,held.reservedCount())
  factory.retireOpening(backend,opening).ok() // exact stage: no reserveNewUse was invoked
  assertTrue(factory.inspectOpenings(backend).isEmpty())
 }
 @Test fun consumerCancellationRetainsOriginalActualClientAndJointUnknownOpening()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val factory=f.owner.issueFactory(scope).ok();val backend=SftpStorageBackend(listOf(f.profile))
  factory.bindBackend(backend);val opening=factory.reserveOpening(backend);val held=SftpOwnedCustody();val original=CancellationException("Backend capture cancellation")
  var actual:SftpConnection?=null
  try{factory.open(f.profile,{},held,opening){c->actual=c;factory.verifyClient(backend,c).ok();throw original};fail("Original")}
  catch(caught:CancellationException){assertSame(original,caught)}
  assertNotNull(actual);factory.verifyClient(backend,checkNotNull(actual)).ok()
  assertTrue(withTimeout(3000){factory.retireOpening(backend,opening)} is Outcome.Failed)
  assertEquals(1,factory.inspectOpenings(backend).size);assertEquals(1,held.reservedCount())
  assertSame(original,opening.primaryFailure())
  assertTrue(f.owner.retireFactory(factory) is Outcome.Failed)
 }
 @Test fun issuerFailureWithoutReturnedRequiredCannotBeRetiredAsUnusedOpening()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val factory=f.owner.issueFactory(scope).ok();val backend=SftpStorageBackend(listOf(f.profile))
  factory.bindBackend(backend);val opening=factory.reserveOpening(backend)
  // Required creation fails on scope check AFTER factory reserve call starts. Conservative
  // stage remains held; no absent reference is promoted to no-effect.
  var checks=0;f.onResolve={if(++checks>=2)throw IOException("Issuer loss")}
  fails{factory.open(f.profile,{},SftpOwnedCustody(),opening,{})}
  assertTrue(withTimeout(3000){factory.retireOpening(backend,opening)} is Outcome.Failed)
  assertEquals(1,factory.inspectOpenings(backend).size)
 }
}
