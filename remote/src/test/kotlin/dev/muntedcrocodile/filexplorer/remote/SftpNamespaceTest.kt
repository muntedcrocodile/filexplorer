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
class SftpNamespaceTest {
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
  val records=mutableListOf<NamespaceJournalRecord>();var fail:NamespaceJournalPhase?=null
  override fun persist(record:NamespaceJournalRecord):Outcome<Unit>{
   if(record.phase==fail)return Outcome.Failed(Failure(FailureCode.IO,"Scripted journal failure"))
   synchronized(records){check(records.size<2048);records+=record};return Outcome.Success(Unit)
  }
 }
 private inner class Fixture(val socketFactory:()->OwnedSshSocket={OwnedSshSocket()}) {
  val profile=profile();val route=object:SshRoutePermit{};val helper=object:HelperAdmission{};var live=true;var references=0;var refuseBind=false
  val request=SftpNamespaceWire.request(ByteArray(32){1},ByteArray(16){2},1)
  val observation=SftpNamespaceWire.decode(frame(request),request)
  val journal=Journal();val useStates=IdentityHashMap<SshUsePermit,String>();val caps=IdentityHashMap<SshUsePermit,SshLocalRetirement>()
  val routes=object:SshRouteAuthority {
   override fun resolveRoute(permit:SshRoutePermit):Outcome<SshRouteFacts> = if(permit===route&&live)Outcome.Success(SshRouteFacts(profile.endpoint,SshRouteAdmissionPhase.ACTIVE))else Outcome.Failed(Failure(FailureCode.CHANGED,"Scripted revoked member"))
   override fun verifyProfile(permit:SshRoutePermit,profile:SftpProfile):Outcome<Unit> = if(permit===route&&profile===this@Fixture.profile&&live)Outcome.Success(Unit)else Outcome.Failed(Failure(FailureCode.DENIED,"Scripted foreign profile"))
   override fun reserveNewUse(route:SshRoutePermit):Outcome<SshUsePermit>{resolveRoute(route).ok();return Outcome.Success(object:SshUsePermit{}.also{useStates[it]="RESERVED"})}
   override fun bindRetirement(use:SshUsePermit,capability:SshLocalRetirement):Outcome<Unit>{check(useStates[use]=="RESERVED"&&caps[use]==null&&capability.canBindBeforeConnect());if(refuseBind)return Outcome.Failed(Failure(FailureCode.CHANGED,"Scripted binding refusal"));caps[use]=capability;return Outcome.Success(Unit)}
   override fun checkStartup(use:SshUsePermit):Outcome<Unit>{check(live&&useStates[use] in setOf("RESERVED","STARTING"));useStates[use]="STARTING";return Outcome.Success(Unit)}
   override fun completeUse(use:SshUsePermit,disposition:SshUseDisposition,retirement:SshLocalRetirement?):Outcome<Unit>{
    check(useStates.containsKey(use));if(disposition==SshUseDisposition.LOCAL_RETIRED)check(caps[use]===retirement&&retirement!!.confirmed()&&useStates[use]!="UNKNOWN")
    useStates[use]=disposition.name;return Outcome.Success(Unit)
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
 @Test fun startupBoundsPrecedeBodyAllocationAndFailureStaysSticky(){
  val request=SftpNamespaceWire.request(ByteArray(32),ByteArray(16),1)
  for(n in listOf(0,4097,0x40000000,Int.MAX_VALUE,-1)){
   var bodyRead=false;val raw=object:ByteArrayInputStream(ByteBuffer.allocate(4).putInt(n).array()){
    override fun read(b:ByteArray,o:Int,l:Int):Int{if(pos>=4)bodyRead=true;return super.read(b,o,l)}
   }
   val gate=SftpNamespaceStartupGate(raw,request,{_,_->error("No witness")})
   fails{gate.read()};fails{gate.read()};assertEquals(0,gate.maximumAllocated);assertFalse(bodyRead)
  }
 }
 @Test fun exactScriptedEngineWitnessThenLegacyAndHistoricalConsumeRetire()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();var released=0;val(c,r)=f.actual(scope){released++}
  Script().use{script->
   val client=withContext(Dispatchers.IO){r.start(script.ssh,c,1000)}
   assertEquals(listOf(1,200),script.types);val report=f.owner.reports(scope).ok().single();f.owner.resolve(report).ok()
   assertTrue(f.journal.records.indexOfFirst{it.phase==NamespaceJournalPhase.WITNESS_FINAL}<f.journal.records.indexOfFirst{it.phase==NamespaceJournalPhase.STREAM_RELEASED})
   try{client.stat("/scripted-only");fail("Scripted absent")}catch(_:SFTPException){}
   assertEquals(listOf(1,200,17),script.types);f.owner.resolve(report).ok()
   f.owner.invalidateNoNewUses(scope).ok();assertTrue(f.owner.resolve(report) is Outcome.Failed)
   fails{f.owner.connection(scope,f.profile){}}
   // Existing admitted stream stays its original client; invalidation adds no per-read gate.
   try{client.stat("/still-scripted");fail("Scripted absent")}catch(_:SFTPException){}
   assertEquals(listOf(1,200,17,17),script.types)
   assertTrue(withTimeout(2000){c.awaitLocalRetirement()}.retired);assertEquals(1,released)
   assertTrue(f.owner.resolve(report) is Outcome.Failed);f.owner.historical(report).ok()
   assertTrue(f.owner.retire(report) is Outcome.Failed);f.owner.consume(report).ok();f.owner.retire(report).ok()
   assertTrue(f.owner.historical(report) is Outcome.Failed);assertEquals(HelperReleaseDisposition.RELEASED_REFERENCE,f.owner.releaseScope(scope).ok());assertEquals(0,f.references)
   client.close()
  }
 }
 @Test fun wrongNonceRootMaskAndIdCannotMintReportOrReplayStartup()=runBlocking<Unit>{
  for(offset in listOf(1,13,29,61,149)){
   val f=Fixture();val scope=f.scope();val(c,r)=f.actual(scope)
   Script{original->original.copyOf().also{it[offset]=(it[offset].toInt() xor 1).toByte()}}.use{script->
    withContext(Dispatchers.IO){fails{r.start(script.ssh,c,1000)}}
    assertTrue(f.owner.reports(scope).ok().isEmpty());assertTrue(f.owner.custody().any{it.phase=="UNKNOWN"})
    assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
    withContext(Dispatchers.IO){fails{r.start(script.ssh,c,1000)}};withTimeout(2000){c.awaitLocalRetirement()}
    assertEquals(listOf(1,200),script.types)
   }
  }
 }
 @Test fun journalFailureBeforeConnectStopsAllNewAdmissionWithoutCredentialUse()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val(c,r)=f.actual(scope);f.journal.fail=NamespaceJournalPhase.ADMITTED_BEFORE_CONNECT
  withContext(Dispatchers.IO){fails{r.beforeConnect(c)}};withTimeout(2000){c.awaitLocalRetirement()}
  assertTrue(f.owner.issueScope(f.route,f.helper,f.profile) is Outcome.Failed);assertTrue(f.owner.custody().any{it.phase=="UNKNOWN"})
 }
 @Test fun journalFailureAfterReceivedWitnessKeepsKnowledgeWithoutStreamRelease()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val(c,r)=f.actual(scope);f.journal.fail=NamespaceJournalPhase.STREAM_RELEASED
  Script().use{script->
   withContext(Dispatchers.IO){fails{r.start(script.ssh,c,1000)}};withTimeout(2000){c.awaitLocalRetirement()}
   val report=f.owner.reports(scope).ok().single();f.owner.historical(report).ok();assertTrue(f.owner.resolve(report) is Outcome.Failed)
   assertTrue(f.owner.consume(report) is Outcome.Failed);assertTrue(f.owner.retire(report) is Outcome.Failed)
   assertEquals(listOf(1,200),script.types)
  }
 }
 @Test fun actualBeforeAfterRawCloseFaultsRemainHeldDespiteIsClosedAndNoOp()=runBlocking<Unit>{
  for(after in listOf(false,true)){
   val socket=object:OwnedSshSocket(){var attempts=0;override fun closeNativeSocket(){attempts++;if(after)super.closeNativeSocket();throw IOException("Scripted raw close fault")};fun fixtureTeardown()=super.closeNativeSocket()}
   try{
    val f=Fixture{socket};val scope=f.scope();var releases=0;val(c,_)=f.actual(scope){releases++}
    assertEquals(SftpLocalDisposition.Phase.HELD,withTimeout(2000){c.awaitLocalRetirement()}.phase);c.close();assertFalse(c.awaitLocalRetirement().retired)
    assertTrue(socket.outputRevoked());assertFalse(socket.rawCloseConfirmed());assertEquals(after,socket.isClosed);assertEquals(1,socket.attempts);assertEquals(0,releases)
    assertTrue(f.owner.custody().any{it.phase=="UNKNOWN"});assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
   }finally{socket.fixtureTeardown()}
  }
 }
 @Test fun foreignScopesProfilesReportsCapsAndPendingReferencesRefuse()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope()
  assertTrue(f.owner.issueScope(f.route,object:HelperAdmission{},f.profile) is Outcome.Failed)
  fails{f.owner.connection(scope,profile()){}}
  fails{Fixture().owner.connection(scope,f.profile){}}
  assertTrue(f.owner.resolve(object:SftpNamespaceReport{}) is Outcome.Failed)
  val actual=List(64){f.actual(scope).first}
  fails{f.owner.connection(scope,f.profile){}}
  assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
  withTimeout(4000){actual.forEach{assertTrue(it.awaitLocalRetirement().retired)}}
  f.owner.releaseScope(scope).ok()
 }
 @Test fun reportCannotRetireBeforeActualLocalCleanupAndReleaseCallbackSettle()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val releasing=CountDownLatch(1);val proceed=CountDownLatch(1)
  val(c,r)=f.actual(scope){releasing.countDown();check(proceed.await(4,TimeUnit.SECONDS))}
  Script().use{script->
   try{
    withContext(Dispatchers.IO){r.start(script.ssh,c,1000)}
    val report=f.owner.reports(scope).ok().single();f.owner.consume(report).ok()
    c.close();withContext(Dispatchers.IO){check(releasing.await(2,TimeUnit.SECONDS))}
    assertTrue(f.owner.retire(report) is Outcome.Failed)
    assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
    assertFalse(c.closeDisposition().retired)
    proceed.countDown();assertTrue(withTimeout(3000){c.awaitLocalRetirement()}.retired)
    f.owner.retire(report).ok();f.owner.releaseScope(scope).ok()
   }finally{proceed.countDown();withTimeout(3000){c.awaitLocalRetirement()}}
  }
 }
 @Test fun constructorRefusalKeepsRegisteredActualObjectUntilItsSingleCloseSettles()=runBlocking<Unit>{
  for(fault in listOf(false,true)){
   val socket=object:OwnedSshSocket(){var attempts=0;override fun closeNativeSocket(){attempts++;if(fault)throw IOException("Scripted raw close refusal");super.closeNativeSocket()};fun fixtureTeardown()=super.closeNativeSocket()}
   try{
    val f=Fixture{socket};val scope=f.scope();val r=f.owner.reserveConnection(scope,f.profile);f.refuseBind=true
    fails{SftpConnection.witnessed(f.profile,{error("Never returned to caller")},r)}
    val actual=checkNotNull(r.actual) // registered BEFORE the injected issuer refusal
    val final=withTimeout(3000){actual.awaitLocalRetirement()}
    assertEquals(!fault,final.retired);assertEquals(1,socket.attempts)
    if(fault){assertTrue(f.owner.custody().any{it.phase=="UNKNOWN"});assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)}
    else f.owner.releaseScope(scope).ok()
   }finally{socket.fixtureTeardown()}
  }
 }
}
