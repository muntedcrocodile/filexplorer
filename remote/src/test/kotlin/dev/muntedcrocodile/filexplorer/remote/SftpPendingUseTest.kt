// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.nio.ByteBuffer
import java.util.Base64
import java.util.IdentityHashMap

/** Scripted actual issuer membership, no sockets/network/SSH authentication proof. */
class SftpPendingUseTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 private inner class Fixture {
  val route=object:SshRoutePermit{};val helper=object:HelperAdmission{}
  private val bytes=ByteArrayOutputStream().also{b->DataOutputStream(b).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}}.toByteArray()
  val profile=SftpProfile(RemoteEndpoint(EndpointId("pending-script-only"),RemoteProtocol.SFTP,"example.invalid",22),"fixture",
   listOf(SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(bytes))),SftpCredentials{error("No credentials")},1000)
  val useStates=IdentityHashMap<SshUsePermit,String>();var refs=0;var allocations=0;var completed=0;var resolves=0
  var reserveFault:Throwable?=null;var failedReserve=false;var failCheck=false;var failedComplete=false;var completeFault:Throwable?=null
  var afterUse:(()->Unit)?=null;var afterRequired:((SftpNamespaceOwner.Required)->Unit)?=null
  val request=SftpNamespaceWire.request(ByteArray(32){1},ByteArray(16){2},1)
  private val frame=byteArrayOf(201.toByte(),0,0,0,1)+ByteBuffer.allocate(208).putInt(1).putInt(0).putLong(255).putInt(1).putInt(0).put(request,4,64).put(ByteArray(32){3}).put(request,68,24).put(ByteArray(56){4}).putLong(1).array()
  private val observation=SftpNamespaceWire.decode(frame,request)
  val routes=object:SshRouteAuthority {
   override fun resolveRoute(permit:SshRoutePermit):Outcome<SshRouteFacts>{resolves++;return if(failCheck)Outcome.Failed(Failure(FailureCode.DENIED,"Scripted refusal"))else Outcome.Success(SshRouteFacts(profile.endpoint,SshRouteAdmissionPhase.ACTIVE))}
   override fun verifyProfile(permit:SshRoutePermit,profile:SftpProfile)=Outcome.Success(Unit)
   override fun reserveNewUse(route:SshRoutePermit):Outcome<SshUsePermit>{
    val actual=object:SshUsePermit{};useStates[actual]="RESERVED" // real effect in the actual scripted issuer ledger
    reserveFault?.let{throw it}
    return if(failedReserve)Outcome.Failed(Failure(FailureCode.IO,"Lost reserve acknowledgment"))else Outcome.Success(actual)
   }
   override fun bindRetirement(use:SshUsePermit,capability:SshLocalRetirement)=Outcome.Success(Unit)
   override fun checkStartup(use:SshUsePermit)=Outcome.Success(Unit)
   override fun completeUse(use:SshUsePermit,disposition:SshUseDisposition,retirement:SshLocalRetirement?):Outcome<Unit>{check(useStates.containsKey(use));completed++;useStates[use]=disposition.name;completeFault?.let{throw it};return if(failedComplete)Outcome.Failed(Failure(FailureCode.IO,"Lost cleanup acknowledgment"))else Outcome.Success(Unit)}
  }
  val helpers=object:HelperAdmissionAuthority {
   override fun resolveHelper(member:HelperAdmission,route:SshRoutePermit)=Outcome.Success(HelperNamespaceObservation(profile.endpoint,observation,ByteArray(32){1}))
   override fun retainHelper(member:HelperAdmission):Outcome<HelperReference>{refs++;return Outcome.Success(object:HelperReference{})}
   override fun releaseHelper(reference:HelperReference):Outcome<HelperReleaseDisposition>{refs--;return Outcome.Success(HelperReleaseDisposition.RELEASED_REFERENCE)}
  }
  val owner=SftpNamespaceOwner(routes,helpers,object:SshAdmissionJournal{override fun persist(record:NamespaceJournalRecord)=Outcome.Success(Unit)},{allocations++;error("No socket allocation")},object:SftpReservationHooks{
   override fun useCaptured(){afterUse?.invoke()}
   override fun requiredRegistered(actual:SftpNamespaceOwner.Required){afterRequired?.invoke(actual)}
  })
  suspend fun scope()=owner.issueScope(route,helper,profile).ok()
 }
 @Test fun effectThenThrowBeforeCapabilityDeliveryKeepsScopeAndActualPendingChild()=runBlocking<Unit>{
  for(primary in listOf(CancellationException("Original reserve cancellation"),IOException("Original reserve IO"))){
   val f=Fixture();val scope=f.scope();f.reserveFault=primary
   try{f.owner.reserveConnection(scope,f.profile);fail("Original")}catch(caught:Exception){assertSame(primary,caught)}
   assertEquals(1,f.useStates.size);assertEquals(0,f.completed);assertEquals(0,f.allocations)
   assertTrue("Actual lost capability must keep namespace child custody",f.owner.releaseScope(scope) is Outcome.Failed)
   assertEquals(1,f.refs)
   assertTrue(f.owner.custody().any{it.phase.startsWith("PENDING_USE_HELD")&&it.holdsReference})
  }
 }
 @Test fun effectThenFailedOutcomeBeforeCapabilityDeliveryIsAlsoHeld()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();f.failedReserve=true
  try{f.owner.reserveConnection(scope,f.profile);fail("Failed outcome")}catch(_:SftpIoException){}
  assertEquals(1,f.useStates.size);assertTrue(f.owner.releaseScope(scope) is Outcome.Failed);assertEquals(1,f.refs)
 }
 @Test fun capturedUseThenPayloadFailureKeepsOriginalAndUncertainCleanupWithoutRetry()=runBlocking<Unit>{
  for(throwCleanup in listOf(false,true)){
   val f=Fixture();val scope=f.scope();val original=CancellationException("Original after captured use")
   f.afterUse={
    // Callback must be outside owner monitor, with actual returned use already held.
    java.util.concurrent.CompletableFuture.supplyAsync{f.owner.custody()}.get(1,java.util.concurrent.TimeUnit.SECONDS)
    throw original
   }
   if(throwCleanup)f.completeFault=IOException("Cleanup after-effect fault")else f.failedComplete=true
   try{f.owner.reserveConnection(scope,f.profile);fail("Original") }catch(caught:CancellationException){assertSame(original,caught)}
   assertEquals(1,f.completed);assertEquals(0,f.allocations)
   repeat(2){assertTrue(f.owner.releaseScope(scope) is Outcome.Failed);f.owner.custody()}
   assertEquals(1,f.completed);assertEquals(1,f.refs)
   val held=f.owner.custody().filter{it.phase.startsWith("PENDING_USE_HELD")}
   assertEquals(1,held.size);assertTrue(held.single().phase.endsWith("CLEANUP_STARTED"))
  }
 }
 @Test fun positiveCapturedUseCleanupAndUntouchedCheckRefusalCanReleaseTheirOwnRows()=runBlocking<Unit>{
  for(checkOnly in listOf(false,true)){
   val f=Fixture();val scope=f.scope();val original=IOException("Known post-use payload fault")
   if(checkOnly)f.failCheck=true else f.afterUse={throw original}
   try{f.owner.reserveConnection(scope,f.profile);fail("Refusal")}catch(caught:Exception){if(!checkOnly)assertSame(original,caught)}
   assertFalse(f.owner.custody().any{it.phase.startsWith("PENDING_USE")})
   assertEquals(if(checkOnly)0 else 1,f.completed);assertEquals(0,f.allocations)
   f.owner.releaseScope(scope).ok();assertEquals(0,f.refs)
  }
 }
 @Test fun commonRegisteredRequiredCleanupFailedOutcomeCannotRemoveItsOnlyCustody()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope();val original=CancellationException("Original before client allocator")
  var actual:SftpNamespaceOwner.Required?=null
  f.afterRequired={actual=it;throw original};f.failedComplete=true
  try{f.owner.connection(scope,f.profile){};fail("Original")}catch(caught:CancellationException){assertSame(original,caught)}
  val captured=checkNotNull(actual)
  assertSame(original,captured.constructionPrimary);assertNotNull(captured.constructionSecondary)
  assertEquals(1,f.completed);assertEquals(0,f.allocations);assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
  assertTrue(f.owner.custody().any{it.id==captured.id&&it.phase=="UNKNOWN"&&it.holdsReference})
 }
 @Test fun heldAndTransferredOldNewRowsShare64QuotaBeforeAnyExtraIssuerOrSocketEffect()=runBlocking<Unit>{
  val f=Fixture();val scope=f.scope()
  val known=List(32){f.owner.reserveConnection(scope,f.profile)}
  f.failedReserve=true
  repeat(32){try{f.owner.reserveConnection(scope,f.profile);fail("Lost cap")}catch(_:SftpIoException){}}
  assertEquals(64,f.useStates.size);val checks=f.resolves
  repeat(2){try{f.owner.reserveConnection(scope,f.profile);fail("Quota")}catch(_:IOException){}}
  assertEquals(64,f.useStates.size);assertEquals(checks,f.resolves);assertEquals(0,f.allocations)
  assertEquals(32,f.owner.custody().count{it.phase.startsWith("PENDING_USE_HELD")})
  assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
  // Actual untouched returned Required rows are explicit known no-allocation, no cap guess.
  known.forEach{it.noAllocationOwned()}
  assertEquals(32,f.completed);assertEquals(32,f.owner.custody().count{it.phase.startsWith("PENDING_USE_HELD")})
  assertTrue(f.owner.releaseScope(scope) is Outcome.Failed)
 }

}
